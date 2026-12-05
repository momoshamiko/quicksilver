// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.terrain;

import java.util.Arrays;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionFlags;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.CoordinateSectionVisitor;
import net.caffeinemc.mods.sodium.client.render.chunk.occlusion.GraphDirection;
import net.caffeinemc.mods.sodium.client.render.chunk.occlusion.VisibilityEncoding;
import net.caffeinemc.mods.sodium.client.render.chunk.storage.SectionStorage;
import net.minecraft.core.SectionPos;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.mcms.shaders.pack.ShaderProperties;
import dev.mcms.shaders.runtime.shadow.ShadowCamera;

/**
 * The shadow occlusion grid (ADR 0011): the sections Sodium's directional visibility graph shows the light can reach,
 * computed once per build of the light's terrain list ({@link ShadowTerrain}) and read back by {@link #isLit} for every
 * section the traversal visits.
 *
 * <p>The light's travel vector {@code L} has at most one direction per axis, because every axis transition window is gated
 * off (see {@link #gate}); so the inter-section light graph is a monotone DAG. A single ordered sweep, column-major with
 * {@code y} innermost, reaches every lit section once with no queue ({@link #sweep}), and walks each loaded chunk column
 * through Sodium's own {@code RenderSection.adjacentDown}/{@code adjacentUp} links instead of hashing every section.
 *
 * <p>Revision 2 keeps the grid across frames when nothing that changes the answer has changed ({@link #cacheHit}): the same
 * section storage and graph version, the same pack and camera switches, and a near plane and light-space
 * {@code (u, v)} frame bounded over the grid's world-space corners. A hit costs no sweep at all. {@code
 * -Dmcms.shaders.shadowOcclusionCache=verify} runs a fresh uncached sweep on every hit and reports any cell the cache
 * falsely culled.
 *
 * <p>Visibility comes from Sodium's own per-section encoding ({@link #selectVisibility}): a length-1 array is the whole
 * answer, a length-4 array holds one {@code VisibilitySet} per opposite octant and the entries whose direction set holds the
 * light's exit mask are intersected. A missing, disposed or unbuilt section passes everything.
 *
 * <p>The near-plane band ({@link #band}): shadow terrain culls back faces (it draws light-facing faces only), so a solid run
 * that starts in the clipped band behind the shadow camera's near plane has no light-facing faces to write depth with, and
 * the sections behind it would be culled from the GPU's point of view even though the light does reach them. The sweep
 * therefore remembers the light-space {@code (u, v)} footprint of every non-clean band section in a {@code long[64]} mask,
 * and every strictly inside section whose footprint overlaps a remembered one keeps all of its connections.
 *
 * <p>Allocations: the state array grows only when the grid grows, the mask is cleared only when it was used, and a hit
 * allocates nothing. The verify arrays are made only when {@code verify} is asked for.
 *
 * <p>Diagnostics: {@code -Dmcms.shaders.shadowOcclusion} {@code "false"} turns the cull off; {@code
 * -Dmcms.shaders.shadowOcclusionLog} {@code "true"} logs the build's median/p95 time, its cache hits and rebuilds, and the
 * rebuild-only time once per second.
 */
public final class ShadowOcclusion {

	/** Every {@code (from, to)} pair of six faces connected: Sodium's encoding for a section under 256 opaque blocks. */
	public static final long ALL_CONNECTED = 0x00003F3F3F3F3F3FL;

	/** Below this {@code |L.y|} the sun/moon flip can change the light's octant within the list's one-frame lag. */
	public static final float HORIZON_EPS = 0.02f;

	/** Below this {@code |L.x| or |L.z|} an axis' own sign can flip within the same lag. */
	public static final float AXIS_FLIP_EPS = 0.01f;

	/** Rows of sections the vertical grid may hold (64 sections is 1024 blocks). */
	static final int MAX_GRID_Y = 64;

	/** Sections per horizontal axis the grid may hold; larger grids turn the cull off rather than clamping (see the grid). */
	static final int MAX_GRID_XZ = 65;

	/** Bits per side of the light-space mask (a {@code long[64]} covers 64 x 64 of them). */
	static final int MASK_SIZE = 64;

	/** Blocks the grid is widened by past the light's frustum: {@link ShadowTerrain#LIST_MARGIN} plus Sodium's margin. */
	static final float GRID_PAD = ShadowTerrain.LIST_MARGIN + 18f;

	/** Revision 2: blocks the near plane may drift between frames while the cached grid stays valid. */
	static final float CACHE_SLACK = 2.0f;

	/** Revision 2: blocks the light-space frame may drift, when nothing is clipped, while the cached grid stays valid. */
	static final float UNCLIPPED_UV_DRIFT_MAX = 16.0f;

	/**
	 * Revision 3: bits a kept build's mask query widens by: one bit plus a shrink of up to two when both footprint ends
	 * cross a bit boundary in opposite directions (a rotation), which is three.
	 */
	static final int MASK_QUERY_MARGIN = 3;

	/** Untilted {@code |L.z|} window (see {@link #gate}). */
	private static final float NO_TILT_Z_EPS = 1e-6f;

	/** The octants Sodium resolves one {@code VisibilitySet} for (DOWN|NORTH|WEST and its three rotations). */
	private static final int[] DIRECTION_SETS = {21, 22, 25, 37};

	private static final int FACES = 0x3F;
	private static final Logger LOG = LoggerFactory.getLogger("Quicksilver");

	/** The light's projection inverse times its view inverse: clip space back to camera-relative player space. */
	private final Matrix4f viewProjectionInverse = new Matrix4f();
	private final Vector4f corner = new Vector4f();
	/** One cell's entered-face mask per grid cell (column-major, {@code y} innermost); grown when the grid grows. */
	private byte[] state = new byte[0];
	/** The light-space footprint of every non-clean near-plane band section of this build (64 x 64 bits). */
	private long[] clippedMask = new long[MASK_SIZE];
	private final Filter filter = new Filter();

	private boolean active;
	private int minX, maxX, minY, maxY, minZ, maxZ;
	private int sizeX, sizeY, sizeZ;
	/** The light's exit directions: one bit per active axis, never an opposite pair (see the class comment). */
	private int exitMask;
	private boolean xDown, yDown, zDown, zActive;
	private boolean hasClipped;
	/** Bits the mask query widens by (Revision 3): 3 for a build the cache may reuse, 1 for the uncached sweep. */
	private int queryMargin = 1;
	/** Blocks past {@code ±halfSpan} at which a non-clean band section still stamps (0 for the uncached sweep). */
	private float stampWindow;
	/** Test seam: force Revision 2's margin and window (1 bit, plain window) so a test can show the old values fail. */
	private boolean revision2Mask;
	/** Test seam: a forced query margin (0 = the build's own). */
	private int forcedMargin;
	/** Test seam: a forced stamp window (negative = the build's own). */
	private float forcedStampWindow = -1f;
	/** The section graph of the current build, or null on the tests' path (no manager). */
	private @Nullable ShadowSectionGraphVersion graph;
	/** Whether {@link #clippedMask} holds bits from any past build (cleared lazily, before the bits are reused). */
	private boolean maskDirty;

	// The near-plane band of this build.
	private float nearNx, nearNy, nearNz, nearD, nearMargin;
	private float ux, uy, uz, vx, vy, vz;
	private float halfSpan;
	private double cameraX, cameraY, cameraZ;

	// Revision 2's cross-frame cache: the key of the grid in state[], and the world-space affine forms the drift is read from.
	private boolean cachedValid;
	private @Nullable SectionStorage cachedSections;
	private int cachedGraphVersion;
	private boolean cachedAllowOcclusion;
	private ShaderProperties.ShadowCulling cachedCulling = ShaderProperties.ShadowCulling.TRUE;
	private float cachedFov, cachedDistance, cachedInterval, cachedPathRotation;
	private int cachedExitMask;
	private int cachedMinX, cachedMaxX, cachedMinY, cachedMaxY, cachedMinZ, cachedMaxZ;
	/** The cached near plane as the world-space affine form {@code n . p + dW}. */
	private double cachedNearNx, cachedNearNy, cachedNearNz, cachedNearDw;
	/** The cached light axes as world-space affine forms {@code axis . p + const}. */
	private double cachedUx, cachedUy, cachedUz, cachedUw;
	private double cachedVx, cachedVy, cachedVz, cachedVw;
	private boolean cachedHasClipped;
	/** Whether the last build was answered from the cache (a hit); the grid it answered is {@link #cachedValid}. */
	private boolean lastHit;
	/** Hits and rebuilds since the last log line (ADR 0011 rule 6: per interval). */
	private long intervalHits, intervalRebuilds;
	/** The graph's counters at the last log line, so the line reports the interval's increments. */
	private int lastInBox, lastOutOfBox;
	/** When true the sweep reads every section through the storage, never through the pointer walk (the test reference). */
	private boolean pureLookups;
	/** The version the no-argument-style {@link #build} overload uses: it never repeats, so that build never caches. */
	private int uncachedVersion;

	// Verify mode's scratch sweep (made only when -Dmcms.shaders.shadowOcclusionCache=verify asks for it).
	private byte @Nullable [] verifyState;
	private long @Nullable [] verifyMask;
	private int verifyMismatches;

	// The timing diagnostic.
	private final long[] buildSamples = new long[120];
	private final long[] missSamples = new long[120];
	private int buildCount, buildIndex, missCount, missIndex;
	private long lastLogNanos;
	private int litCells, culledCells, gridX, gridY, gridZ;
	private long hits, rebuilds;

	/** Whether the cull runs at all this build: {@code -Dmcms.shaders.shadowOcclusion} is not {@code "false"}. */
	static boolean enabled() {
		return !"false".equals(System.getProperty("mcms.shaders.shadowOcclusion"));
	}

	/** Whether the timing diagnostic logs ({@code -Dmcms.shaders.shadowOcclusionLog}, default off). */
	static boolean logEnabled() {
		return "true".equals(System.getProperty("mcms.shaders.shadowOcclusionLog"));
	}

	/** Whether the cross-frame cache runs ({@code -Dmcms.shaders.shadowOcclusionCache} is not {@code "false"}). */
	static boolean cacheEnabled() {
		return !"false".equals(System.getProperty("mcms.shaders.shadowOcclusionCache"));
	}

	/** Whether a cache hit also runs a fresh sweep and compares ({@code -Dmcms.shaders.shadowOcclusionCache=verify}). */
	static boolean cacheVerify() {
		return "verify".equals(System.getProperty("mcms.shaders.shadowOcclusionCache"));
	}

	/** Whether the cull is active for the current build: {@link #isLit} conservatively answers {@code true} when it is not. */
	public boolean active() {
		return this.active;
	}

	/** Test seam: build with Revision 2's mask (one-bit query margin, the plain stamp window) to show the old values fail. */
	void useRevision2Mask() {
		this.revision2Mask = true;
	}

	/** Test seam: build with a chosen query margin (1, 2 or 3) and Revision 3's stamp window, to prove how many bits are needed. */
	void useQueryMargin(int bits) {
		this.forcedMargin = bits;
	}

	/** Test seam: build with a chosen stamp window (blocks past {@code halfSpan}), to prove the window's size matters. */
	void useStampWindow(float window) {
		this.forcedStampWindow = window;
	}

	/** Test seam: the query margin of the last build (bits). */
	int queryMarginForTest() {
		return this.queryMargin;
	}

	/** Test seam: the stamp window of the last build (blocks past {@code halfSpan}). */
	float stampWindowForTest() {
		return this.stampWindow;
	}

	/** Test seam: the graph handle the current build holds, or null (a leak check). */
	@Nullable ShadowSectionGraphVersion graphForTest() {
		return this.graph;
	}

	/** Test seam: the mask's half span of the last build (blocks). */
	float halfSpanForTest() {
		return this.halfSpan;
	}

	/** Makes every sweep read each section through the storage, never through the pointer walk (tests: the reference). */
	void usePureLookups() {
		this.pureLookups = true;
	}

	/** Turns the cull (and the cache) off for the next builds, keeping the backing arrays. */
	public void deactivate() {
		this.active = false;
		this.cachedValid = false;
		// A detached world must not be kept alive by the cache key.
		this.cachedSections = null;
		this.lastHit = false;
	}

	/** The number of grid cells along X of the last build (tests and the timing log). */
	int gridX() {
		return this.gridX;
	}

	int gridY() {
		return this.gridY;
	}

	int gridZ() {
		return this.gridZ;
	}

	/** Whether the last build stamped any near-plane band footprint (tests). */
	boolean clipped() {
		return this.hasClipped;
	}

	/** Rule 4's guard margin in blocks of the last build (tests). */
	float nearMargin() {
		return this.nearMargin;
	}

	/**
	 * The corner-closest signed distance of a section to the near plane, camera-relative (rule 4; tests).
	 *
	 * @param sx the section X
	 * @param sy the section Y
	 * @param sz the section Z
	 */
	float bandDistance(int sx, int sy, int sz) {
		float cx = (float) (sx * 16 + 8 - this.cameraX);
		float cy = (float) (sy * 16 + 8 - this.cameraY);
		float cz = (float) (sz * 16 + 8 - this.cameraZ);
		return this.nearNx * cx + this.nearNy * cy + this.nearNz * cz + this.nearD
			- 8f * (Math.abs(this.nearNx) + Math.abs(this.nearNy) + Math.abs(this.nearNz));
	}

	/** The number of lit cells of the last build (tests and the timing log). */
	int litCells() {
		return this.litCells;
	}

	/** The number of unlit cells of the last build (tests and the timing log). */
	int culledCells() {
		return this.culledCells;
	}

	/** The section count the sweep reached, lit or not, in the last active build (tests: a build must not pass vacuously). */
	int sweptCells() {
		return this.litCells + this.culledCells;
	}

	/** The grid bounds of the last build as {@code minX..maxX, minY..maxY, minZ..maxZ} (tests). */
	String boundsForTest() {
		return this.minX + ".." + this.maxX + ", " + this.minY + ".." + this.maxY + ", " + this.minZ + ".." + this.maxZ;
	}

	/** The lit-cell grid of the last build, for tests that compare two sweeps cell by cell. */
	byte[] stateForTest() {
		return this.state;
	}

	/** The lit cells of the last build, one byte per grid cell in the sweep's own order (tests: a cell-by-cell compare). */
	byte[] litMask() {
		int total = this.sizeX * this.sizeY * this.sizeZ;
		byte[] mask = new byte[total];
		for (int i = 0; i < total; i++) {
			mask[i] = (byte) (this.state[i] & FACES);
		}
		return mask;
	}

	/** The light-space mask of the last build, cleared only when it was used (tests). */
	long[] clippedMask() {
		return this.clippedMask;
	}

	/** The light's exit mask of the last build (tests). */
	public int exitMask() {
		return this.exitMask;
	}

	/** The storage the cached grid was built from, or null (tests: detach must drop it). */
	@Nullable SectionStorage cachedSectionsForTest() {
		return this.cachedSections;
	}

	/** Cache hits since construction (tests and the timing log). */
	long cacheHits() {
		return this.hits;
	}

	/** Cache rebuilds since construction (tests and the timing log). */
	long cacheRebuilds() {
		return this.rebuilds;
	}

	/** Whether the last build was answered from the cache (tests). */
	boolean cached() {
		return this.lastHit;
	}

	/** How many cells verify mode found lit fresh but unlit in the cached grid (tests and diagnostics). */
	int verifyMismatches() {
		return this.verifyMismatches;
	}

	/**
	 * Whether a section's update changes what the light's graph sees (ADR 0011 Revision 2): a null info, an unbuilt
	 * section, or a change in its invisibility or its visibility encoding. A mesh rebuild that leaves both alone does not.
	 *
	 * @param section the section Sodium is about to update
	 * @param info    the build result it is about to store, or null
	 */
	public static boolean sectionVisibilityChanged(RenderSection section, @Nullable BuiltSectionInfo info) {
		return info == null || !section.isBuilt()
			|| section.isInvisible() != RenderSectionFlags.isInvisible(info.flags)
			|| !Arrays.equals(section.getVisibilityData(), info.visibilityData);
	}

	/**
	 * Whether the section is lit by the last build: {@code true} when the cull is inactive, the section is outside the
	 * grid (a clamped boundary seed would sit inside the frustum; see ADR 0011 rule 5), or the light entered it.
	 *
	 * @param sx the section X (block coordinates divided by 16)
	 * @param sy the section Y
	 * @param sz the section Z
	 */
	public boolean isLit(int sx, int sy, int sz) {
		if (!this.active) {
			return true;
		}
		if (sx < this.minX || sx > this.maxX || sy < this.minY || sy > this.maxY || sz < this.minZ || sz > this.maxZ) {
			return true;
		}
		return (this.state[index(sx, sy, sz)] & FACES) != 0;
	}

	/** The reused traversal filter: forwards a visit only when the section is lit. */
	public CoordinateSectionVisitor filter(CoordinateSectionVisitor next) {
		return this.filter.begin(next);
	}

	/**
	 * Builds the grid for one light list build, without any graph version: the cache never hits (the tests' path, which has
	 * no section manager at hand).
	 */
	void build(ShadowCamera cam, boolean allowOcclusion, SectionStorage sections, int minSectionY, int maxSectionY,
			double camX, double camY, double camZ) {
		build(cam, allowOcclusion, sections, ++this.uncachedVersion, minSectionY, maxSectionY, camX, camY, camZ);
	}

	/**
	 * Builds the grid for one light list build with the section graph's handle (ADR 0011 Revision 3): a kept build registers
	 * its grid as the handle's box and keys the cache on the in-box count the registration returns; a hit compares against
	 * the handle's current in-box count.
	 *
	 * @param graph the section graph's handle ({@link ShadowSectionGraphVersion}); its in-box count keys the cache, and
	 *           {@code null} on a path without a section manager (the tests)
	 */
	public void build(ShadowCamera cam, boolean allowOcclusion, SectionStorage sections,
			@Nullable ShadowSectionGraphVersion graph, int minSectionY, int maxSectionY, double camX, double camY,
			double camZ) {
		if (graph == null) {
			// The tests' path (and any caller without a section manager): no handle, so no cache key from it.
			build(cam, allowOcclusion, sections, minSectionY, maxSectionY, camX, camY, camZ);
			return;
		}
		this.graph = graph;
		try {
			build(cam, allowOcclusion, sections, graph.mcmsMetal$graphVersion(), minSectionY, maxSectionY, camX, camY,
				camZ);
		} finally {
			this.graph = null;
		}
	}

	/**
	 * Builds the grid for one light list build, reusing the cached grid when nothing that changes its answer has changed.
	 *
	 * @param cam         the light's camera (its matrices are the ones the shadow pass draws with)
	 * @param allowOcclusion the set's own gate: {@code shadow.culling == TRUE}, no {@code voxelizeLightBlocks}, and no
	 *                    shadow-stage image or storage buffer write
	 * @param sections    {@code RenderSectionManager.renderSections}
	 * @param graphVersion a number that changes whenever the section graph's visibility or emptiness may have changed
	 *                    ({@link ShadowSectionGraphVersion})
	 * @param minSectionY the level's first section Y ({@code ClientLevel.getMinSectionY})
	 * @param maxSectionY the level's last section Y
	 * @param camX        the camera's world X (raw position)
	 * @param camY        the camera's world Y
	 * @param camZ        the camera's world Z
	 */
	public void build(ShadowCamera cam, boolean allowOcclusion, SectionStorage sections, int graphVersion,
			int minSectionY, int maxSectionY, double camX, double camY, double camZ) {
		long start = logEnabled() ? System.nanoTime() : 0L;
		this.active = false;
		// The last build's answer starts as "not a hit", so a gate or grid failure cannot leave a stale hit behind.
		this.lastHit = false;
		this.hasClipped = false;
		ShadowCamera.Settings settings = cam.settings();
		Matrix4fc light = cam.modelView();
		// L = -(row 2): the light's travel direction (row 2 points toward the light).
		float lx = -light.m02();
		float ly = -light.m12();
		float lz = -light.m22();
		if (!gate(settings, allowOcclusion, lx, ly, lz, minSectionY, maxSectionY)) {
			this.cachedValid = false;
			return;
		}
		this.exitMask = (ly < 0f ? 1 << GraphDirection.DOWN : 1 << GraphDirection.UP)
			| (lx < 0f ? 1 << GraphDirection.WEST : 1 << GraphDirection.EAST)
			| (this.zActive ? (lz < 0f ? 1 << GraphDirection.NORTH : 1 << GraphDirection.SOUTH) : 0);
		this.xDown = lx < 0f;
		this.yDown = ly < 0f;
		this.zDown = this.zActive && lz < 0f;
		if (!grid(cam, camX, camY, camZ, minSectionY, maxSectionY)) {
			this.cachedValid = false;
			return;
		}
		// Read once, so a property flip mid-build cannot split the build between cached and uncached.
		boolean caching = cacheEnabled();
		band(cam, settings, light, camX, camY, camZ, caching);
		this.queryMargin = caching && !this.revision2Mask
			? (this.forcedMargin > 0 ? this.forcedMargin : MASK_QUERY_MARGIN) : 1;
		this.stampWindow = this.forcedStampWindow >= 0f ? this.forcedStampWindow
			: caching && !this.revision2Mask ? UNCLIPPED_UV_DRIFT_MAX + 1f : 0f;
		int key = this.graph != null ? this.graph.mcmsMetal$graphVersion() : graphVersion;
		if (caching && cacheHit(allowOcclusion, settings, sections, key, camX, camY, camZ)) {
			// The grid in state[] is still the answer: no sweep, no lookup, and the mask keeps its bits.
			this.active = true;
			this.hasClipped = this.cachedHasClipped;
			this.maskDirty = this.cachedHasClipped;
			this.hits++;
			this.intervalHits++;
			this.lastHit = true;
			if (cacheVerify()) {
				verify(sections, caching);
			}
			if (start != 0L) {
				record(System.nanoTime() - start, false);
			}
			return;
		}
		this.rebuilds++;
		this.intervalRebuilds++;
		this.lastHit = false;
		// A throw inside fill must not leave a usable key behind: the next frame may not match a grid it never built.
		this.cachedValid = false;
		this.cachedSections = null;
		int total = this.sizeX * this.sizeY * this.sizeZ;
		if (this.state.length < total) {
			this.state = new byte[total];
		}
		fill(sections, this.nearMargin);
		if (caching) {
			// Revision 3: the kept build registers its grid as the graph version's box, without incrementing, and keys the
			// cache on the count that registration returns.
			ShadowSectionGraphVersion graph = this.graph;
			if (graph != null) {
				key = graph.mcmsMetal$registerBox(this.minX, this.minY, this.minZ, this.maxX, this.maxY, this.maxZ);
			}
			snapshot(allowOcclusion, settings, sections, key, camX, camY, camZ);
		} else {
			this.cachedValid = false;
		}
		if (start != 0L) {
			record(System.nanoTime() - start, true);
		}
	}

	/** Clears the grid, seeds its upstream boundary and sweeps it: one rebuild, into {@link #state}. */
	private void fill(SectionStorage sections, float margin) {
		this.nearMargin = margin;
		int total = this.sizeX * this.sizeY * this.sizeZ;
		Arrays.fill(this.state, 0, total, (byte) 0);
		// The mask is part of the cached grid's answer (rule 4's band is swept once and kept); a fresh sweep starts empty.
		if (this.maskDirty || this.hasClipped) {
			Arrays.fill(this.clippedMask, 0L);
		}
		this.maskDirty = false;
		this.hasClipped = false;
		this.active = true;
		seed();
		this.litCells = 0;
		this.culledCells = 0;
		sweep(sections);
	}

	// --- Revision 2's cross-frame cache ---

	/**
	 * Whether the cached grid answers this frame: same switches, section graph and storage, the same grid, and a near
	 * plane and light-space frame that moved less than their bounds allow over the grid's world-space corners.
	 */
	private boolean cacheHit(boolean allowOcclusion, ShadowCamera.Settings settings, SectionStorage sections,
			int graphVersion, double camX, double camY, double camZ) {
		if (!this.cachedValid || sections != this.cachedSections || graphVersion != this.cachedGraphVersion
			|| allowOcclusion != this.cachedAllowOcclusion || settings.culling() != this.cachedCulling
			|| settings.fovDegrees() != this.cachedFov || settings.distance() != this.cachedDistance
			|| settings.intervalSize() != this.cachedInterval
			|| settings.pathRotationDegrees() != this.cachedPathRotation || this.exitMask != this.cachedExitMask
			|| this.minX != this.cachedMinX || this.maxX != this.cachedMaxX || this.minY != this.cachedMinY
			|| this.maxY != this.cachedMaxY || this.minZ != this.cachedMinZ || this.maxZ != this.cachedMaxZ) {
			return false;
		}
		// The grid box in world space: its centre and half extents, for the exact 8-corner drift bounds.
		double gx = (this.minX + this.maxX + 1) * 8.0;
		double gy = (this.minY + this.maxY + 1) * 8.0;
		double gz = (this.minZ + this.maxZ + 1) * 8.0;
		double hx = (this.maxX - this.minX + 1) * 8.0;
		double hy = (this.maxY - this.minY + 1) * 8.0;
		double hz = (this.maxZ - this.minZ + 1) * 8.0;

		// The near plane, as the world-space affine form n . p + dW.
		double nearNx = this.nearNx, nearNy = this.nearNy, nearNz = this.nearNz;
		double nearDw = this.nearD - (nearNx * camX + nearNy * camY + nearNz * camZ);
		if (cornerDrift(nearNx - this.cachedNearNx, nearNy - this.cachedNearNy, nearNz - this.cachedNearNz,
			nearDw - this.cachedNearDw, gx, gy, gz, hx, hy, hz) > CACHE_SLACK) {
			return false;
		}
		// The light-space frame: u(p) = uAxis . p - uAxis . cam, and likewise v.
		double uw = -(this.ux * camX + this.uy * camY + this.uz * camZ);
		double vw = -(this.vx * camX + this.vy * camY + this.vz * camZ);
		double du = cornerDrift(this.ux - this.cachedUx, this.uy - this.cachedUy, this.uz - this.cachedUz,
			uw - this.cachedUw, gx, gy, gz, hx, hy, hz);
		double dv = cornerDrift(this.vx - this.cachedVx, this.vy - this.cachedVy, this.vz - this.cachedVz,
			vw - this.cachedVw, gx, gy, gz, hx, hy, hz);
		float limit = this.cachedHasClipped ? 0.5f * (2f * this.halfSpan / MASK_SIZE) : UNCLIPPED_UV_DRIFT_MAX;
		return Math.max(du, dv) <= limit;
	}

	/**
	 * The exact maximum of the affine function {@code (a, b, c, d)} over the 8 world-space corners of a box: the value at
	 * the centre plus each half extent times its axis coefficient (a double, so a far-from-origin grid stays exact).
	 */
	static double cornerDrift(double a, double b, double c, double d, double gx, double gy, double gz,
			double hx, double hy, double hz) {
		return Math.abs(a * gx + b * gy + c * gz + d) + Math.abs(a) * hx + Math.abs(b) * hy + Math.abs(c) * hz;
	}

	/** Stores the build's key and its world-space affine forms, so the next frame can compare against it. */
	private void snapshot(boolean allowOcclusion, ShadowCamera.Settings settings, SectionStorage sections,
			int graphVersion, double camX, double camY, double camZ) {
		this.cachedSections = sections;
		this.cachedGraphVersion = graphVersion;
		this.cachedAllowOcclusion = allowOcclusion;
		this.cachedCulling = settings.culling();
		this.cachedFov = settings.fovDegrees();
		this.cachedDistance = settings.distance();
		this.cachedInterval = settings.intervalSize();
		this.cachedPathRotation = settings.pathRotationDegrees();
		this.cachedExitMask = this.exitMask;
		this.cachedMinX = this.minX;
		this.cachedMaxX = this.maxX;
		this.cachedMinY = this.minY;
		this.cachedMaxY = this.maxY;
		this.cachedMinZ = this.minZ;
		this.cachedMaxZ = this.maxZ;
		this.cachedNearNx = this.nearNx;
		this.cachedNearNy = this.nearNy;
		this.cachedNearNz = this.nearNz;
		this.cachedNearDw = this.nearD - (this.nearNx * camX + this.nearNy * camY + this.nearNz * camZ);
		this.cachedUx = this.ux;
		this.cachedUy = this.uy;
		this.cachedUz = this.uz;
		this.cachedUw = -(this.ux * camX + this.uy * camY + this.uz * camZ);
		this.cachedVx = this.vx;
		this.cachedVy = this.vy;
		this.cachedVz = this.vz;
		this.cachedVw = -(this.vx * camX + this.vy * camY + this.vz * camZ);
		this.cachedHasClipped = this.hasClipped;
		this.cachedValid = true;
	}

	/**
	 * Verify mode: runs a fresh uncached sweep into the scratch arrays and reports any cell that is lit fresh but unlit in
	 * the cached grid (a false cull). The cached grid and mask are left untouched.
	 *
	 * <p>The scratch sweep must be the <em>uncached</em> one the ADR defines: its band is the true near plane with no
	 * {@link #CACHE_SLACK} widening, so {@code nearMargin} drops by the slack for the scratch fill and is restored after.
	 * With the widened margin a section just inside the cached band would be treated as inside in the scratch sweep too,
	 * could pass light through it, and light cells behind it that the (sound) cache correctly culled would look like false
	 * culls. {@code halfSpan} is unchanged, because it is the mask's geometry, and the scratch sweep uses the uncached
	 * definition exactly: one bit of query margin and the plain {@code ±halfSpan} stamp window (Revision 3). Verify has no
	 * tolerance, so any difference it reports is a real shortfall of the cached grid.
	 */
	private void verify(SectionStorage sections, boolean caching) {
		int total = this.sizeX * this.sizeY * this.sizeZ;
		byte[] scratch = this.verifyState;
		if (scratch == null || scratch.length < total) {
			scratch = new byte[total];
			this.verifyState = scratch;
		}
		long[] mask = this.verifyMask;
		if (mask == null) {
			mask = new long[MASK_SIZE];
			this.verifyMask = mask;
		}
		byte[] cachedState = this.state;
		long[] cachedMask = this.clippedMask;
		boolean cachedClipped = this.hasClipped;
		int cachedLit = this.litCells, cachedCulled = this.culledCells;
		boolean cachedDirty = this.maskDirty;
		float cachedMargin = this.nearMargin;
		int cachedQueryMargin = this.queryMargin;
		float cachedStampWindow = this.stampWindow;
		try {
			this.queryMargin = 1;
			this.stampWindow = 0f;
			this.state = scratch;
			this.clippedMask = mask;
			this.hasClipped = false;
			this.maskDirty = true;  // the scratch mask may hold an older run's bits: start clean
			// The scratch fill is the uncached sweep: no CACHE_SLACK in the band's margin (the cached grid's band has it).
			fill(sections, cachedMargin - (caching ? CACHE_SLACK : 0f));
			int mismatches = 0;
			for (int i = 0; i < total; i++) {
				if ((scratch[i] & FACES) != 0 && (cachedState[i] & FACES) == 0) {
					mismatches++;
				}
			}
			if (mismatches > 0) {
				this.verifyMismatches += mismatches;
				LOG.error("[mcms-shaders] the shadow occlusion cache culled {} cells a fresh sweep lights; the cache is not"
					+ " a superset (grid {}x{}x{})", mismatches, this.gridX, this.gridY, this.gridZ);
			}
		} finally {
			this.state = cachedState;
			this.clippedMask = cachedMask;
			this.hasClipped = cachedClipped;
			this.litCells = cachedLit;
			this.culledCells = cachedCulled;
			this.maskDirty = cachedDirty;
			this.nearMargin = cachedMargin;
			this.queryMargin = cachedQueryMargin;
			this.stampWindow = cachedStampWindow;
		}
	}

	/** Gates 1 to 4 of ADR 0011: the switches, the direction windows, and the level's vertical bounds. */
	private boolean gate(ShadowCamera.Settings settings, boolean allowOcclusion, float lx, float ly, float lz,
			int minSectionY, int maxSectionY) {
		if (!allowOcclusion || !enabled() || settings.culling() != ShaderProperties.ShadowCulling.TRUE
			|| settings.fovDegrees() > 0f) {
			return false;
		}
		if (!Float.isFinite(lx) || !Float.isFinite(ly) || !Float.isFinite(lz)) {
			return false;
		}
		if (Math.abs(ly) < HORIZON_EPS || Math.abs(lx) < AXIS_FLIP_EPS) {
			return false;
		}
		// Z (ADR 0011 rule 1): an untilted path sets L.z == 0 on every frame, so Z is inactive; a tilted path needs
		// |L.z| outside the flip window; anything else (an untilted path with a real L.z, or a tilted path inside the
		// window) turns the cull off for that build.
		float pathRotation = settings.pathRotationDegrees();
		if (pathRotation == 0f && Math.abs(lz) <= NO_TILT_Z_EPS) {
			this.zActive = false;
		} else if (Math.abs(lz) >= AXIS_FLIP_EPS) {
			this.zActive = true;
		} else {
			return false;
		}
		return minSectionY <= maxSectionY && (long) maxSectionY - minSectionY + 1L <= MAX_GRID_Y;
	}

	/**
	 * Rule 5: the grid's horizontal bounds from the widened light frustum's eight clip-space corners, and the vertical
	 * bounds from the level. A grid past {@link #MAX_GRID_XZ} or {@link #MAX_GRID_Y} turns the cull off rather than clamping.
	 */
	private boolean grid(ShadowCamera cam, double camX, double camY, double camZ, int minSectionY, int maxSectionY) {
		// (projection * modelView)^-1 = modelView^-1 * projection^-1 (column-vector convention, as JOML's mul composes).
		this.viewProjectionInverse.set(cam.modelViewInverse()).mul(cam.projectionInverse());
		Matrix4fc inverse = this.viewProjectionInverse;
		float relMinX = Float.POSITIVE_INFINITY, relMaxX = Float.NEGATIVE_INFINITY;
		float relMinZ = Float.POSITIVE_INFINITY, relMaxZ = Float.NEGATIVE_INFINITY;
		for (int i = 0; i < 8; i++) {
			transformCorner(inverse, (i & 1) == 0 ? -1f : 1f, (i & 2) == 0 ? -1f : 1f, (i & 4) == 0 ? -1f : 1f,
				this.corner);
			relMinX = Math.min(relMinX, this.corner.x);
			relMaxX = Math.max(relMaxX, this.corner.x);
			relMinZ = Math.min(relMinZ, this.corner.z);
			relMaxZ = Math.max(relMaxZ, this.corner.z);
		}
		if (!Float.isFinite(relMinX) || !Float.isFinite(relMaxX) || !Float.isFinite(relMinZ)
			|| !Float.isFinite(relMaxZ)) {
			return false;
		}
		float pad = GRID_PAD;
		this.minX = (int) Math.floor(camX + relMinX - pad) >> 4;
		this.maxX = (int) Math.floor(camX + relMaxX + pad) >> 4;
		this.minZ = (int) Math.floor(camZ + relMinZ - pad) >> 4;
		this.maxZ = (int) Math.floor(camZ + relMaxZ + pad) >> 4;
		this.minY = minSectionY;
		this.maxY = maxSectionY;
		this.sizeX = this.maxX - this.minX + 1;
		this.sizeZ = this.maxZ - this.minZ + 1;
		this.sizeY = this.maxY - this.minY + 1;
		this.gridX = this.sizeX;
		this.gridY = this.sizeY;
		this.gridZ = this.sizeZ;
		return this.sizeX <= MAX_GRID_XZ && this.sizeZ <= MAX_GRID_XZ && this.sizeY <= MAX_GRID_Y;
	}

	/** Rule 4's plane, margin and light-space axes, from the shadow camera's matrices. */
	private void band(ShadowCamera cam, ShadowCamera.Settings settings, Matrix4fc light, double camX, double camY,
			double camZ, boolean caching) {
		Matrix4fc vp = cam.viewProjection();
		// The near clip plane (clip z + w) of the light's projection, in camera-relative player space.
		float nx = vp.m02() + vp.m03();
		float ny = vp.m12() + vp.m13();
		float nz = vp.m22() + vp.m23();
		float d = vp.m32() + vp.m33();
		float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
		// Revision 2's slack: the cached grid's band was widened by it, so a small near-plane drift cannot move a section
		// that was strictly inside into the true band.
		float slack = caching ? CACHE_SLACK : 0f;
		if (!(len > 1e-9f)) {
			this.nearNx = this.nearNy = this.nearNz = 0f;
			this.nearD = -Float.MAX_VALUE;
			this.nearMargin = 0f;
		} else {
			this.nearNx = nx / len;
			this.nearNy = ny / len;
			this.nearNz = nz / len;
			this.nearD = d / len;
			this.nearMargin = ShadowTerrain.LIST_MARGIN
				+ (float) (Math.sqrt(3.0) * Math.max(0f, settings.intervalSize())) + slack;
		}
		// Rows 0 and 1 of the light's model view: its world-space X and Y axes, which the mask's bits span.
		this.ux = light.m00();
		this.uy = light.m10();
		this.uz = light.m20();
		this.vx = light.m01();
		this.vy = light.m11();
		this.vz = light.m21();
		this.halfSpan = settings.distance() + this.nearMargin + 16f;
		this.cameraX = camX;
		this.cameraY = camY;
		this.cameraZ = camZ;
	}

	/** Seeds each active direction's upstream boundary row: the light entered those cells through the opposite face. */
	private void seed() {
		seedPlane(this.yDown ? this.maxY : this.minY, this.yDown ? GraphDirection.DOWN : GraphDirection.UP, true);
		seedPlane(this.xDown ? this.maxX : this.minX, this.xDown ? GraphDirection.WEST : GraphDirection.EAST, false);
		if (this.zActive) {
			seedPlane(this.zDown ? this.maxZ : this.minZ, this.zDown ? GraphDirection.NORTH : GraphDirection.SOUTH,
				false);
		}
	}

	private void seedPlane(int plane, int dir, boolean horizontal) {
		int bit = 1 << GraphDirection.opposite(dir);
		if (horizontal) {
			for (int x = this.minX; x <= this.maxX; x++) {
				for (int z = this.minZ; z <= this.maxZ; z++) {
					this.state[index(x, plane, z)] |= (byte) bit;
				}
			}
			return;
		}
		if (dir == GraphDirection.WEST || dir == GraphDirection.EAST) {
			for (int z = this.minZ; z <= this.maxZ; z++) {
				int base = index(plane, this.minY, z);
				for (int y = 0; y < this.sizeY; y++) {
					this.state[base + y] |= (byte) bit;
				}
			}
			return;
		}
		for (int x = this.minX; x <= this.maxX; x++) {
			for (int y = this.minY; y <= this.maxY; y++) {
				this.state[index(x, y, plane)] |= (byte) bit;
			}
		}
	}

	/**
	 * Rule 5's single pass, column-major (Revision 2): {@code x} outer, {@code z} middle, {@code y} innermost, each upstream
	 * to downstream, so a cell is reached before any cell it lights and a cell with no entered face is skipped with no
	 * lookup. Each {@code (x, z)} column walks Sodium's {@code adjacentDown}/{@code adjacentUp} links, so a loaded column
	 * costs one {@link SectionStorage} lookup.
	 */
	private void sweep(SectionStorage sections) {
		for (int i = 0; i < this.sizeX; i++) {
			int x = this.minX + (this.xDown ? this.sizeX - 1 - i : i);
			for (int j = 0; j < this.sizeZ; j++) {
				int z = this.minZ + (this.zDown ? this.sizeZ - 1 - j : j);
				RenderSection colSec = null;
				for (int k = 0; k < this.sizeY; k++) {
					int y = this.minY + (this.yDown ? this.sizeY - 1 - k : k);
					// Both branches advance first: colSec is the previous y's section (or a fallback found for this y).
					if (colSec != null) {
						colSec = this.yDown ? colSec.adjacentDown : colSec.adjacentUp;
					}
					int idx = index(x, y, z);
					int cell = this.state[idx] & FACES;
					if (cell == 0) {
						this.culledCells++;
						continue;
					}
					this.litCells++;
					if (this.pureLookups || colSec == null || colSec.isDisposed()) {
						colSec = sections.getConsistent(SectionPos.asLong(x, y, z));
					}
					long vis = visibility(colSec, x, y, z);
					int out = VisibilityEncoding.getConnections(vis, cell) & this.exitMask;
					for (int dir = 0; dir < GraphDirection.COUNT; dir++) {
						if ((out & (1 << dir)) == 0) {
							continue;
						}
						int nx = x + GraphDirection.x(dir);
						int ny = y + GraphDirection.y(dir);
						int nz = z + GraphDirection.z(dir);
						if (nx < this.minX || nx > this.maxX || ny < this.minY || ny > this.maxY || nz < this.minZ
							|| nz > this.maxZ) {
							continue;
						}
						this.state[index(nx, ny, nz)] |= (byte) (1 << GraphDirection.opposite(dir));
					}
				}
			}
		}
	}

	/**
	 * The connections the light may pass through in this section: rule 4's near-plane band, then rule 3's selection from
	 * Sodium's encoding.
	 */
	private long visibility(@Nullable RenderSection section, int sx, int sy, int sz) {
		float cx = (float) (sx * 16 + 8 - this.cameraX);
		float cy = (float) (sy * 16 + 8 - this.cameraY);
		float cz = (float) (sz * 16 + 8 - this.cameraZ);
		long[] data = section == null || section.isDisposed() ? null : section.getVisibilityData();
		long vis = selectVisibility(data, this.exitMask);
		float minDist = this.nearNx * cx + this.nearNy * cy + this.nearNz * cz + this.nearD
			- 8f * (Math.abs(this.nearNx) + Math.abs(this.nearNy) + Math.abs(this.nearNz));
		if (minDist >= this.nearMargin && !this.hasClipped) {
			return vis;  // the common case: nothing clipped, nothing to look up in the mask
		}
		float uCenter = this.ux * cx + this.uy * cy + this.uz * cz;
		float vCenter = this.vx * cx + this.vy * cy + this.vz * cz;
		float uHalf = (float) (8.0 * (Math.abs(this.ux) + Math.abs(this.uy) + Math.abs(this.uz)));
		float vHalf = (float) (8.0 * (Math.abs(this.vx) + Math.abs(this.vy) + Math.abs(this.vz)));
		if (minDist < this.nearMargin) {
			// The band: a built, invisible, all-connected section is clean; anything else may be clipped by the GPU.
			boolean clean = section == null || section.isDisposed()
				|| (data != null && section.isInvisible() && vis == ALL_CONNECTED);
			if (!clean && reachesStampWindow(uCenter, uHalf, vCenter, vHalf, this.halfSpan, this.stampWindow)) {
				stampBits(this.clippedMask, this.halfSpan, uCenter, uHalf, vCenter, vHalf);
				this.hasClipped = true;
				this.maskDirty = true;
			}
			return ALL_CONNECTED;
		}
		if (overlapsBits(this.clippedMask, this.halfSpan, uCenter, uHalf, vCenter, vHalf, this.queryMargin)) {
			return ALL_CONNECTED;
		}
		return vis;
	}

	/**
	 * Whether a footprint reaches the stamp window: {@code ±(halfSpan + window)} in u and in v together, tested with
	 * {@code <=} (ADR 0011 Revision 3). {@code window} is 0 for the uncached sweep (the plain window) and
	 * {@link #UNCLIPPED_UV_DRIFT_MAX} plus one block for a kept build, so a band section that a drift inside the bound could
	 * bring inside it stamps now.
	 */
	static boolean reachesStampWindow(float uCenter, float uHalf, float vCenter, float vHalf, float halfSpan,
			float window) {
		float edge = halfSpan + window;
		return uCenter + uHalf >= -edge && uCenter - uHalf <= edge && vCenter + vHalf >= -edge
			&& vCenter - vHalf <= edge;
	}

	/** Rule 3: the visibility bits of one section; missing, disposed and unbuilt sections pass everything. */
	static long selectVisibility(long @Nullable [] data, int exitMask) {
		if (data == null || data.length == 0) {
			return ALL_CONNECTED;
		}
		if (data.length == 1) {
			return data[0];
		}
		if (data.length == 4) {
			long vis = ALL_CONNECTED;
			boolean matched = false;
			for (int i = 0; i < DIRECTION_SETS.length; i++) {
				int set = DIRECTION_SETS[i];
				if ((exitMask & set) == exitMask || (exitMask & (~set & 0x3F)) == exitMask) {
					vis &= data[i];
					matched = true;
				}
			}
			return matched ? vis : ALL_CONNECTED;
		}
		long vis = 0L;
		for (long entry : data) {
			vis |= entry;
		}
		return vis;
	}

	/** The column-major index (Revision 2): {@code y} innermost, so a column is contiguous in {@link #state}. */
	private int index(int x, int y, int z) {
		return (y - this.minY) + this.sizeY * ((z - this.minZ) + this.sizeZ * (x - this.minX));
	}

	private static void transformCorner(Matrix4fc m, float x, float y, float z, Vector4f out) {
		float w = m.m03() * x + m.m13() * y + m.m23() * z + m.m33();
		float inv = 1f / w;
		out.set((m.m00() * x + m.m10() * y + m.m20() * z + m.m30()) * inv,
			(m.m01() * x + m.m11() * y + m.m21() * z + m.m31()) * inv,
			(m.m02() * x + m.m12() * y + m.m22() * z + m.m32()) * inv);
	}

	// --- The near-plane band's 2D light-space mask (rule 4). ---

	/** The bit a light-space coordinate maps to, unclamped ({@code floor((c + halfSpan) / span * 64)}). */
	static int bit(float coordinate, float halfSpan) {
		double span = 2.0 * halfSpan;
		return (int) Math.floor((coordinate + halfSpan) / span * MASK_SIZE);
	}

	/**
	 * Sets every bit of the footprint. Both ends clamp to bits {@code [0, 63]} in u and in v (Revision 3 condition 1), so a
	 * footprint wholly outside the plain window still sets the edge bits it stands next to; without the clamp it set none.
	 */
	static void stampBits(long[] mask, float halfSpan, float uCenter, float uHalf, float vCenter, float vHalf) {
		int u0 = clampBit(bit(uCenter - uHalf, halfSpan));
		int u1 = clampBit(bit(uCenter + uHalf, halfSpan));
		int v0 = clampBit(bit(vCenter - vHalf, halfSpan));
		int v1 = clampBit(bit(vCenter + vHalf, halfSpan));
		long row = (u1 == MASK_SIZE - 1 ? -1L : (1L << (u1 + 1)) - 1) & (-1L << u0);
		for (int v = v0; v <= v1; v++) {
			mask[v] |= row;
		}
	}

	/** A bit index clamped to the mask's range. */
	private static int clampBit(int index) {
		return index < 0 ? 0 : Math.min(index, MASK_SIZE - 1);
	}

	/**
	 * Whether the footprint, widened by {@code widen} bits on every side and clamped to the mask, overlaps a set bit.
	 */
	static boolean overlapsBits(long[] mask, float halfSpan, float uCenter, float uHalf, float vCenter, float vHalf,
			int widen) {
		int u0 = Math.max(0, bit(uCenter - uHalf, halfSpan) - widen);
		int u1 = Math.min(MASK_SIZE - 1, bit(uCenter + uHalf, halfSpan) + widen);
		int v0 = Math.max(0, bit(vCenter - vHalf, halfSpan) - widen);
		int v1 = Math.min(MASK_SIZE - 1, bit(vCenter + vHalf, halfSpan) + widen);
		long row = (u1 >= u0 ? (u1 == 63 ? -1L : (1L << (u1 + 1)) - 1) : 0L) & (-1L << u0);
		for (int v = v0; v <= v1; v++) {
			if ((mask[v] & row) != 0L) {
				return true;
			}
		}
		return false;
	}

	/** Records one build's time; every second, logs the build and rebuild-only medians with the hit and rebuild counts. */
	private void record(long nanos, boolean rebuild) {
		this.buildSamples[this.buildIndex] = nanos;
		this.buildIndex = (this.buildIndex + 1) % this.buildSamples.length;
		if (this.buildCount < this.buildSamples.length) {
			this.buildCount++;
		}
		if (rebuild) {
			this.missSamples[this.missIndex] = nanos;
			this.missIndex = (this.missIndex + 1) % this.missSamples.length;
			if (this.missCount < this.missSamples.length) {
				this.missCount++;
			}
		}
		long now = System.nanoTime();
		if (now - this.lastLogNanos < 1_000_000_000L) {
			return;
		}
		this.lastLogNanos = now;
		String miss = this.missCount == 0 ? "no rebuilds this interval"
			: "rebuild median " + medianMicros(this.missSamples, this.missCount) + " us, p95 "
				+ p95Micros(this.missSamples, this.missCount) + " us";
		// The interval's in-box and out-of-box increments: the build's graph handle differenced against the last log line.
		// The handle lives only inside the handle overload's try, so nothing keeps a section manager (and its level) alive.
		ShadowSectionGraphVersion graph = this.graph;
		String inBox = "n/a";
		String outOfBox = "n/a";
		if (graph != null) {
			int in = graph.mcmsMetal$graphVersion();
			int out = graph.mcmsMetal$outOfBoxIncrements();
			// A new handle starts its counters at zero: its reading then moves the baseline, and the interval reads zero.
			inBox = Integer.toString(intervalDelta(in, this.lastInBox));
			outOfBox = Integer.toString(intervalDelta(out, this.lastOutOfBox));
			this.lastInBox = in;
			this.lastOutOfBox = out;
		}
		LOG.info("[mcms-shaders] shadow occlusion build: median {} us, p95 {} us, hits {} / rebuilds {} this interval ({}),"
			+ " clipped {}, graph version +{} in box / +{} out of box this interval, grid {}x{}x{}, lit {}, culled {}",
			medianMicros(this.buildSamples, this.buildCount), p95Micros(this.buildSamples, this.buildCount),
			this.intervalHits, this.intervalRebuilds, miss, this.hasClipped ? "yes" : "no", inBox, outOfBox, this.gridX,
			this.gridY, this.gridZ, this.litCells, this.culledCells);
		// The next interval starts its own counts and its own samples.
		this.intervalHits = 0;
		this.intervalRebuilds = 0;
		this.buildCount = 0;
		this.buildIndex = 0;
		this.missCount = 0;
		this.missIndex = 0;
	}

	/**
	 * The increments between two readings of a counter: zero when the counter went backwards, which a new graph handle's
	 * restarted counters do (the baseline then moves to the new reading and no negative increment is logged).
	 */
	static int intervalDelta(int now, int baseline) {
		return now < baseline ? 0 : now - baseline;
	}

	private static long medianMicros(long[] samples, int count) {
		return sortedMicros(samples, count)[count / 2] / 1000L;
	}

	private static long p95Micros(long[] samples, int count) {
		long[] sorted = sortedMicros(samples, count);
		return sorted[Math.min(count - 1, (int) (count * 0.95))] / 1000L;
	}

	private static long[] sortedMicros(long[] samples, int count) {
		long[] sorted = Arrays.copyOf(samples, count);
		Arrays.sort(sorted);
		return sorted;
	}

	/** The traversal filter: a visit reaches the light's collector and its first builds only when the section is lit. */
	final class Filter implements CoordinateSectionVisitor {
		private @Nullable CoordinateSectionVisitor next;

		Filter begin(CoordinateSectionVisitor next) {
			this.next = next;
			return this;
		}

		@Override
		public void visit(int x, int y, int z) {
			CoordinateSectionVisitor target = this.next;
			if (target == null) {
				throw new IllegalStateException("the light's traversal visits a section before its build begins");
			}
			if (isLit(x, y, z)) {
				target.visit(x, y, z);
			}
		}
	}
}
