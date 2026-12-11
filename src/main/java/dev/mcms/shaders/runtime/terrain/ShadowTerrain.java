// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.terrain;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceOpenHashMap;
import java.util.Collection;
import java.util.function.Consumer;
import net.caffeinemc.mods.sodium.client.SodiumClientMod;
import net.caffeinemc.mods.sodium.client.gui.SodiumOptions;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.CoordinateSectionVisitor;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.SortedRenderLists;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.VisibleChunkCollector;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.storage.SectionStorage;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.chunk.tree.RemovableMultiForest;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.caffeinemc.mods.sodium.client.render.viewport.frustum.Frustum;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.caffeinemc.mods.sodium.client.util.iterator.ByteIterator;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.joml.Matrix4fc;
import org.joml.Vector3d;

import dev.mcms.shaders.pack.ShaderProperties;
import dev.mcms.shaders.runtime.shadow.CasterCull;
import dev.mcms.shaders.runtime.shadow.ShadowCamera;

/**
 * The light's terrain list (E5-B2; plan.md E5; engine-sodium-hooks.md section 4). The engine owns a second render list
 * per region, built at the tail of {@code SodiumWorldRenderer.setupTerrain} from the shadow camera's frustum. While the
 * list is built, {@code RenderRegion.getRenderList} answers the engine's list ({@link #answerRenderList}), so the camera's
 * own lists and their batches are never written by the light's build, except the shared face-culled batches, which
 * {@link #clearCachedBatches} resets before and after the shadow draws.
 *
 * <p>The traversal also finds the sections that still wait for their first build (the camera's occlusion walk never reaches
 * some of them, so Sodium never builds them on its own). They are submitted after the traversal through Sodium's own path
 * ({@link LightInitialBuilds}, javap 2026-11-14), within the camera's idle time and a budget: E6-B2.
 *
 * <p>The build is the light's frustum and render distance, the caster cull, and (ADR 0011) a directional shadow occlusion
 * grid: {@link ShadowOcclusion} sweeps Sodium's per-section visibility graph along the light's travel direction and leaves
 * out the sections the light cannot reach, so their draws, their first builds and their block entities are all skipped. The
 * grid is built only when the pack's own culls allow it (see {@link #attach(ShadowCamera, boolean)}) and never turns a failed
 * fill into a failed shadow step. The frustum is the light's, and with
 * {@code shadow.culling} on it also leaves out the casters that cannot shade the camera's view ({@link CasterFrustum}). It
 * uses Sodium's ordinary
 * {@link VisibleChunkCollector} (the camera's own build path, javap 26.3 beta.1 and beta.5: the collector's
 * {@code createRenderLists} is the {@code RenderListProvider} default). Sodium's {@code FallbackVisibleChunkCollector}
 * would add the pending-task tree of the out-of-graph path, which the light never reads, and allocates two section trees
 * per build. The traversal goes through {@link TerrainEngine#adapter()}, because beta.5 adds a boolean to
 * {@code RemovableMultiForest.traverse}; the light's list passes {@code false} (cylindrical search): beta.5's own boolean
 * is the {@code useSphericalRenderFog} option, which the light has no counterpart for [inference: the shadow list does not
 * depend on the fog option].
 *
 * <p>The light's matrices are one frame old when the list is built: {@code FrameUniforms} updates the shadow camera in the
 * frame-start hook at the head of {@code GameRenderer.render}. That render runs after the extraction, which holds
 * {@code setupTerrain} (called from {@code LevelExtractorMixin.cullTerrain}; javap 2026-11-14). {@code Minecraft.renderFrame}
 * calls {@code GameRenderer.extract} (bytecode 426) before {@code GameRenderer.render} (500).
 * {@link #LIST_MARGIN} widens the light's frustum by one section, so a camera move of up to that many blocks in one frame
 * stays inside the list.
 *
 * <p>Single owner: the render thread. {@link #get()} is the one instance. Allocations per build: the viewport and its
 * frustum (the caster frustum on top), Sodium's {@code VisibleChunkCollector}, and a region's list when a region is first
 * answered. A build with first
 * builds adds their job collector and budget ({@link LightInitialBuilds}; Sodium's deferred path makes the same two); no
 * per-section allocation.
 */
public final class ShadowTerrain {

	/**
	 * The light's frustum widening in blocks: one section. The light's matrices are one frame old at the build (see the class
	 * comment), so the list must cover one frame's camera move.
	 */
	public static final float LIST_MARGIN = 16f;

	/**
	 * Safety margin in blocks added around an entity's bounding box for {@link #mayShadeEntity} and
	 * {@link #isEntityAreaLit}: covers one-tick motion, renderer bounding-box inflation, and degenerate zero-size boxes.
	 */
	public static final float ENTITY_CASTER_MARGIN = 2.0f;

	/** Maximum overlapped section count tested by {@link #isEntityAreaLit} before falling back to conservative {@code true}. */
	private static final long MAX_ENTITY_OCCLUSION_SECTIONS = 64L;

	private static final Logger LOG = LoggerFactory.getLogger("Quicksilver");

	private static final ShadowTerrain INSTANCE = new ShadowTerrain();

	/** The light's list of each region, keyed by the region object. */
	private Reference2ReferenceOpenHashMap<RenderRegion, ChunkRenderList> lists = new Reference2ReferenceOpenHashMap<>();
	/** The region set the lists belong to (an identity key: a new render section manager makes new regions). */
	private @Nullable Object listOwner;

	private @Nullable ShadowCamera camera;
	/** Whether the set's own gate allows the occlusion cull (see {@link #attach(ShadowCamera, boolean)}). */
	private boolean occlusionAllowed;
	private boolean building;

	private @Nullable SortedRenderLists sorted;
	private @Nullable CameraTransform transform;
	private @Nullable RenderRegionManager regions;

	private @Nullable ChunkRenderer renderer;
	private @Nullable ChunkRenderMatrices matrices;
	private @Nullable FogParameters fog;
	private @Nullable GpuSampler sampler;
	private @Nullable GpuBufferSlice uniforms;
	private @Nullable GpuBuffer sectionTime;
	private boolean translucentSorted;
	/** Whether {@code prepare} has filled the batches of every pass since the last {@link #clearCachedBatches}. */
	private boolean prepared;
	/** The light's first builds: the set's candidates and failure state (see {@link LightInitialBuilds}). */
	private final LightInitialBuilds initialBuilds = new LightInitialBuilds();
	/** The cull of casters that cannot shade the view, set before each traversal that uses it (see {@link #build}). */
	private final CasterCull casters = new CasterCull();
	/** Whether {@link #casters} was built and is active for the current frame (reset on attach, detach, and each build). */
	private boolean castersActive;
	/** The light's shadow occlusion grid and its filter visitor (ADR 0011); inactive until a build turns it on. */
	private final ShadowOcclusion occlusion = new ShadowOcclusion();
	/** Set when the occlusion fill threw: the cull stays off for the rest of the set (reset by {@link #attach} and {@link #detach}). */
	private boolean occlusionFailed;

	private ShadowTerrain() {
	}

	/** The engine's one instance. */
	public static ShadowTerrain get() {
		return INSTANCE;
	}

	/**
	 * Answers {@code RenderRegion.getRenderList}: while the light's list is being built, the region's engine list; the
	 * region's own list otherwise. Called from {@code SodiumEngineRenderRegionMixin} on the render thread.
	 *
	 * @param region the region asked
	 * @param main   the region's own list (the camera's)
	 */
	public static ChunkRenderList answerRenderList(RenderRegion region, ChunkRenderList main) {
		ShadowTerrain shadow = INSTANCE;
		return shadow.building ? shadow.listFor(region) : main;
	}

	/**
	 * The light's viewport with no widening: the light's frustum ({@link LightFrustum}, Sodium's frustum test with unit-normal
	 * planes) and the camera position for the camera-relative section boxes ({@code Viewport.isBoxVisible}).
	 *
	 * @param viewProjection the light's matrix ({@code ShadowCamera.viewProjection()})
	 * @param cameraX        the camera's world X (raw position)
	 * @param cameraY        the camera's world Y
	 * @param cameraZ        the camera's world Z
	 */
	public static Viewport lightViewport(Matrix4fc viewProjection, double cameraX, double cameraY, double cameraZ) {
		return lightViewport(viewProjection, 0f, cameraX, cameraY, cameraZ);
	}

	/**
	 * As {@link #lightViewport(Matrix4fc, double, double, double)}, with the frustum widened by {@code expansion} blocks on
	 * every side (the build uses {@link #LIST_MARGIN}).
	 */
	public static Viewport lightViewport(Matrix4fc viewProjection, float expansion, double cameraX, double cameraY, double cameraZ) {
		return new Viewport(new LightFrustum(viewProjection, expansion), new Vector3d(cameraX, cameraY, cameraZ));
	}

	/**
	 * Attaches the shadow camera of the active set (called by {@code ShadowLists.attach} at set activation). Without an
	 * attached camera {@link #build} does nothing: the engine is inert while no set with shadows is active.
	 */
	public void attach(ShadowCamera camera) {
		this.attach(camera, false);
	}

	/**
	 * As {@link #attach(ShadowCamera)}, with the set's shadow occlusion gate (ADR 0011 rule 1): {@code shadow.culling} is
	 * {@code TRUE}, the pack sets no {@code voxelizeLightBlocks}, and no shadow-stage program writes an image or storage
	 * buffer.
	 */
	public void attach(ShadowCamera camera, boolean allowOcclusion) {
		this.camera = camera;
		this.occlusionAllowed = allowOcclusion;
		this.occlusionFailed = false;
		this.castersActive = false;
		this.occlusion.deactivate();
		this.initialBuilds.reset();
	}

	/** Whether a camera is attached (the mixin reads nothing else while none is). */
	public boolean attached() {
		return this.camera != null;
	}

	/**
	 * Whether the light's list has been built for the attached camera: false until the first {@code setupTerrain} tail with
	 * the camera attached. The shadow frame's hook can run before that tail (the first frame of a set), so its terrain steps
	 * skip the frame while this is false (ShadowPassOps).
	 */
	public boolean built() {
		return this.sorted != null && this.transform != null;
	}

	/**
	 * The light's camera transform of the last build, or null before one. The shadow pass's Sodium globals take the light's
	 * camera offset from it (ShadowPassOps).
	 */
	public @Nullable CameraTransform lightTransform() {
		return this.transform;
	}

	/** Detaches the camera and drops the engine lists (set off, pack switch, reload, device close, a failed shadow step). */
	public void detach() {
		this.camera = null;
		this.lists.clear();
		this.listOwner = null;
		this.sorted = null;
		this.transform = null;
		this.regions = null;
		this.prepared = false;
		this.castersActive = false;
		this.occlusionAllowed = false;
		this.occlusionFailed = false;
		this.occlusion.deactivate();
		this.initialBuilds.reset();
		unbindDraw();
	}

	/**
	 * Builds the light's list. Called by {@code SodiumEngineShadowTerrainMixin} at the TAIL of
	 * {@code SodiumWorldRenderer.setupTerrain}, after the camera's lists are final. Uses the attached camera's matrices as they
	 * were last updated (one frame old; see the class comment). The sections the list reaches that still wait for their first
	 * build are submitted after the traversal, through Sodium's own path ({@link LightInitialBuilds}). The camera's idle state
	 * is read before the traversal, so a busy frame makes no candidate lookups.
	 *
	 * <p>With {@code shadow.culling} {@code true} or {@code reversed} and an orthographic light, the list also leaves out the
	 * sections that cannot cast a shadow into the camera's view ({@link CasterFrustum}, {@link CasterCull}; E9): the
	 * camera's clip matrix is this frame's, the light's direction one frame old, as the light's matrices.
	 *
	 * @param tree           {@code RenderSectionManager.renderableSectionTree}
	 * @param regions        {@code RenderSectionManager.regions}
	 * @param sections       {@code RenderSectionManager.renderSections} (looks the traversed sections up for their first build)
	 * @param frame          {@code RenderSectionManager.frame}
	 * @param searchDistance the render distance in blocks ({@code RenderSectionManager.getRenderDistance}, private: the
	 *                      mixin computes the same value); the light's distance is the lesser of it and the camera's
	 *                      {@code cullRadius} when that is set
	 * @param cameraX       the camera's world X (raw position)
	 * @param cameraY       the camera's world Y
	 * @param cameraZ       the camera's world Z
	 * @param cameraClip    the camera's clip matrix from camera-relative world space ({@code setupTerrain}'s position
	 *                      matrix: the game frustum's projection times its rotation-only model view)
	 * @param minSectionY   the level's first section Y ({@code ClientLevel.getMinSectionY}; 1 with no level)
	 * @param maxSectionY   the level's last section Y (0 with no level)
	 * @param graph         the section graph's handle ({@link ShadowSectionGraphVersion}); a kept occlusion build registers
	 *                      its grid as the handle's box and keys the cache on the in-box count
	 * @param port          Sodium's camera state and submission for the first builds of this build
	 */
	public void build(RemovableMultiForest tree, RenderRegionManager regions, SectionStorage sections, int frame,
			float searchDistance, double cameraX, double cameraY, double cameraZ, Matrix4fc cameraClip,
			int minSectionY, int maxSectionY, ShadowSectionGraphVersion graph, LightInitialBuilds.Port port) {
		ShadowCamera cam = this.camera;
		if (cam == null) {
			return;
		}
		Frustum frustum = new LightFrustum(cam.viewProjection(), LIST_MARGIN);
		if (configureCasters(cam, cameraClip)) {
			frustum = new CasterFrustum(frustum, this.casters);
		}
		Viewport viewport = new Viewport(frustum, new Vector3d(cameraX, cameraY, cameraZ));
		float distance = cam.cullRadius() >= 0f ? Math.min(cam.cullRadius(), searchDistance) : searchDistance;
		pruneRegions(regions, regions.getLoadedRegions());
		this.regions = regions;
		// The shadow occlusion grid (ADR 0011): its own guard, so a bug in it can never trip Engine.shadowListFailed.
		buildOcclusion(cam, sections, graph, minSectionY, maxSectionY, cameraX, cameraY, cameraZ);
		VisibleChunkCollector collector = new VisibleChunkCollector(regions, frame);
		CoordinateSectionVisitor visitor = this.initialBuilds.begin(collector, sections, port);
		if (this.occlusion.active()) {
			visitor = this.occlusion.filter(visitor);
		}
		setBuilding(true);
		try {
			tree.prepareForTraversal();
			TerrainEngine.adapter().traverseForest(tree, visitor, viewport, distance, false);
			this.sorted = collector.createRenderLists(viewport);
			this.transform = viewport.getTransform();
			this.prepared = false;
		} finally {
			setBuilding(false);
		}
		this.initialBuilds.end(port);
	}

	/**
	 * Configures {@link #casters} for one light list build and updates {@link #castersActive}. Package-private so tests can
	 * drive the caster gate without a Sodium traversal.
	 */
	boolean configureCasters(ShadowCamera cam, Matrix4fc cameraClip) {
		this.castersActive = false;
		ShadowCamera.Settings settings = cam.settings();
		if (settings.culling() != ShaderProperties.ShadowCulling.FALSE && settings.fovDegrees() <= 0f) {
			// The light's view Z axis (row 2 of its rotation) points toward the light. The map-view check
			// (-Dmcms.shaders.shadowCasterCull=false) turns the cull off so the shadow map can be compared in isolation.
			Matrix4fc light = cam.modelView();
			float keep = settings.culling() == ShaderProperties.ShadowCulling.REVERSED ? settings.voxelDistance() : -1f;
			if (casterCullEnabled()
				&& this.casters.set(cameraClip, light.m02(), light.m12(), light.m22(), keep)) {
				this.castersActive = true;
				return true;
			}
		}
		return false;
	}

	/** Whether the caster cull is active from the last terrain build. */
	public boolean castersActive() {
		return this.castersActive;
	}

	/**
	 * Whether an entity with the given world-space bounding box may cast a shadow into the camera's view. Returns
	 * {@code true} conservatively when the caster cull is inactive or coordinates are invalid; otherwise tests the box
	 * inflated by {@link #ENTITY_CASTER_MARGIN} against {@link #casters} (which respects {@code shadow.culling=reversed}
	 * and its {@code voxelDistance} keep cube).
	 */
	public boolean mayShadeEntity(double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
			double camX, double camY, double camZ) {
		if (!this.castersActive) {
			return true;
		}
		if (!Double.isFinite(minX) || !Double.isFinite(minY) || !Double.isFinite(minZ)
			|| !Double.isFinite(maxX) || !Double.isFinite(maxY) || !Double.isFinite(maxZ)
			|| minX > maxX || minY > maxY || minZ > maxZ) {
			return true;
		}
		return this.casters.mayShade(
			(float) (minX - camX) - ENTITY_CASTER_MARGIN,
			(float) (minY - camY) - ENTITY_CASTER_MARGIN,
			(float) (minZ - camZ) - ENTITY_CASTER_MARGIN,
			(float) (maxX - camX) + ENTITY_CASTER_MARGIN,
			(float) (maxY - camY) + ENTITY_CASTER_MARGIN,
			(float) (maxZ - camZ) + ENTITY_CASTER_MARGIN);
	}

	/**
	 * Whether any section overlapped by the given world-space bounding box (inflated by {@link #ENTITY_CASTER_MARGIN}
	 * on all six faces to match {@link #mayShadeEntity}) is lit by the shadow occlusion grid. Returns {@code true}
	 * conservatively when occlusion is inactive, coordinates are invalid, or the inflated box spans more than 64
	 * sections; returns {@code false} only when every overlapped section is unlit.
	 */
	public boolean isEntityAreaLit(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
		if (!this.occlusion.active()) {
			return true;
		}
		if (!Double.isFinite(minX) || !Double.isFinite(minY) || !Double.isFinite(minZ)
			|| !Double.isFinite(maxX) || !Double.isFinite(maxY) || !Double.isFinite(maxZ)
			|| minX > maxX || minY > maxY || minZ > maxZ) {
			return true;
		}
		int minSx = (int) Math.floor(minX - ENTITY_CASTER_MARGIN) >> 4;
		int maxSx = (int) Math.floor(maxX + ENTITY_CASTER_MARGIN) >> 4;
		int minSy = (int) Math.floor(minY - ENTITY_CASTER_MARGIN) >> 4;
		int maxSy = (int) Math.floor(maxY + ENTITY_CASTER_MARGIN) >> 4;
		int minSz = (int) Math.floor(minZ - ENTITY_CASTER_MARGIN) >> 4;
		int maxSz = (int) Math.floor(maxZ + ENTITY_CASTER_MARGIN) >> 4;
		long spanX = (long) maxSx - minSx + 1L;
		long spanY = (long) maxSy - minSy + 1L;
		long spanZ = (long) maxSz - minSz + 1L;
		if (spanX <= 0L || spanY <= 0L || spanZ <= 0L
			|| spanX > MAX_ENTITY_OCCLUSION_SECTIONS || spanY > MAX_ENTITY_OCCLUSION_SECTIONS
			|| spanZ > MAX_ENTITY_OCCLUSION_SECTIONS
			|| spanX * spanY * spanZ > MAX_ENTITY_OCCLUSION_SECTIONS) {
			return true;
		}
		for (int sx = minSx; sx <= maxSx; sx++) {
			for (int sz = minSz; sz <= maxSz; sz++) {
				for (int sy = minSy; sy <= maxSy; sy++) {
					if (this.occlusion.isLit(sx, sy, sz)) {
						return true;
					}
				}
			}
		}
		return false;
	}

	/** Whether the occlusion cull is off for the rest of the set after a failed fill (tests and diagnostics). */
	boolean occlusionFailed() {
		return this.occlusionFailed;
	}

	/** Whether the last occlusion build is active. */
	public boolean occlusionActive() {
		return this.occlusion.active();
	}

	/** Whether the caster cull runs ({@code -Dmcms.shaders.shadowCasterCull}, default on; off for the map-view check). */
	static boolean casterCullEnabled() {
		return !"false".equals(System.getProperty("mcms.shaders.shadowCasterCull"));
	}

	/**
	 * Builds the light's occlusion grid. A throw is logged once and turns the cull off for the rest of the set; the light's
	 * list is built without it, as before ADR 0011. Package-private so a test can drive the guard with a throwing storage
	 * (a full {@link #build} needs a GPU renderer and a Sodium traversal).
	 */
	void buildOcclusion(ShadowCamera cam, SectionStorage sections, ShadowSectionGraphVersion graph, int minSectionY,
			int maxSectionY, double cameraX, double cameraY, double cameraZ) {
		if (this.occlusionFailed || !this.occlusionAllowed) {
			this.occlusion.deactivate();
			return;
		}
		try {
			this.occlusion.build(cam, this.occlusionAllowed, sections, graph, minSectionY, maxSectionY, cameraX, cameraY,
				cameraZ);
		} catch (Throwable t) {
			this.occlusionFailed = true;
			this.occlusion.deactivate();
			LOG.error("[mcms-shaders] the shadow occlusion fill failed; the light's list keeps every caster for the rest of"
				+ " the set", t);
		}
	}

	/**
	 * Sets whether {@link #answerRenderList} answers the light's lists. {@link #build} sets it around the traversal; the
	 * package's tests set it to exercise the answer without a Sodium traversal.
	 */
	static void setBuilding(boolean value) {
		INSTANCE.building = value;
	}

	/**
	 * Binds the GPU inputs of the shadow draws: the renderer, the shadow matrices, the fog, the block atlas sampler, the
	 * uniform buffers, and the camera's translucency-sorting flag. The shadow pass binds its own u_Globals, never the main
	 * frame's (ADR 0007 decision 3). The draws read them; calling this again with the same values is safe.
	 *
	 * @param translucentSorted the camera renderer's {@code useTranslucencySorting}: the mesher stores a translucent section
	 *                          with its own index data while sorting is on, and only the sorted path draws that data right
	 *                          (with the shared quad index buffer its triangles join the wrong vertices: long streaks)
	 */
	public void bindDraw(ChunkRenderer renderer, ChunkRenderMatrices matrices, FogParameters fog, GpuSampler sampler,
			GpuBufferSlice uniforms, GpuBuffer sectionTime, boolean translucentSorted) {
		this.renderer = renderer;
		this.matrices = matrices;
		this.fog = fog;
		this.sampler = sampler;
		this.uniforms = uniforms;
		this.sectionTime = sectionTime;
		this.translucentSorted = translucentSorted;
	}

	private void unbindDraw() {
		this.renderer = null;
		this.matrices = null;
		this.fog = null;
		this.sampler = null;
		this.uniforms = null;
		this.sectionTime = null;
	}

	/** Solid terrain of the light's list through {@code ChunkRenderer.prepare/render}, every face (see {@link #draw}). */
	public void drawSolid(RenderPass renderPass) {
		draw(DefaultTerrainRenderPasses.SOLID, renderPass);
	}

	/** Cutout terrain of the light's list; same path as {@link #drawSolid}. */
	public void drawCutout(RenderPass renderPass) {
		draw(DefaultTerrainRenderPasses.CUTOUT, renderPass);
	}

	/**
	 * Translucent terrain of the light's list; same path as {@link #drawSolid}, with the camera's sorting flag: the sections'
	 * own index data in the camera's order. Depth does not depend on the order; a blended shadow colour does, and it gets
	 * the camera's order [inference: no per-light sort is documented].
	 */
	public void drawTranslucent(RenderPass renderPass) {
		draw(DefaultTerrainRenderPasses.TRANSLUCENT, renderPass);
	}

	/**
	 * One pass of the light's list. {@code prepare} fills the batches of every pass, so it runs once per shadow pass (on the
	 * first draw after {@link #clearCachedBatches}); later draws only render. Sodium's block face culling keeps only the faces
	 * that look toward the camera ({@code DefaultChunkRenderer.fillCommandBuffer} reads {@code performance.useBlockFaceCulling}
	 * and {@code getVisibleFaces} from the camera position); the light sees faces the camera does not, so the option reads
	 * false while the light's batches are filled (with it on, faces turned away from the camera left one-texel holes in
	 * shadowcolor0) and is restored at once, on the render thread that owns it.
	 */
	private void draw(TerrainRenderPass pass, RenderPass renderPass) {
		SortedRenderLists lists = this.sorted;
		CameraTransform cameraTransform = this.transform;
		ChunkRenderer chunkRenderer = this.renderer;
		ChunkRenderMatrices shadowMatrices = this.matrices;
		FogParameters fogParameters = this.fog;
		GpuSampler textureSampler = this.sampler;
		GpuBufferSlice globals = this.uniforms;
		GpuBuffer timeInfo = this.sectionTime;
		if (lists == null || cameraTransform == null || chunkRenderer == null || shadowMatrices == null
			|| fogParameters == null || textureSampler == null || globals == null || timeInfo == null) {
			throw new IllegalStateException("the light's terrain drawn before its build or its bindDraw");
		}
		if (!this.prepared) {
			prepareBatches(lists, cameraTransform, chunkRenderer);
			this.prepared = true;
		}
		chunkRenderer.render(shadowMatrices, lists, pass, cameraTransform, fogParameters, this.translucentSorted, renderPass,
			textureSampler, globals, timeInfo, null);
	}

	/** Fills the light's batches of every pass, with the block face culling option off (see {@link #draw}). */
	private void prepareBatches(SortedRenderLists lists, CameraTransform cameraTransform, ChunkRenderer chunkRenderer) {
		SodiumOptions.PerformanceSettings performance = SodiumClientMod.options().performance;
		boolean faceCulling = performance.useBlockFaceCulling;
		performance.useBlockFaceCulling = false;
		try {
			chunkRenderer.prepare(lists, cameraTransform, this.translucentSorted);
		} finally {
			performance.useBlockFaceCulling = faceCulling;
		}
	}

	/**
	 * Clears every loaded region's cached face-culled batches, and makes the next draw prepare again. The cache is one per
	 * region and pass, shared with the camera, and {@code prepare} returns a filled batch as it stands; so the shadow pass
	 * calls this before its first draw (so no camera batch of the previous frame is reused) and after its last one (before the
	 * camera's prepare).
	 */
	public void clearCachedBatches() {
		this.prepared = false;
		RenderRegionManager current = this.regions;
		if (current == null) {
			return;
		}
		for (RenderRegion region : current.getLoadedRegions()) {
			region.clearAllCachedBatches();
		}
	}

	/** The region's engine list, or null when none exists yet (tests and diagnostics). */
	public @Nullable ChunkRenderList listOf(RenderRegion region) {
		return this.lists.get(region);
	}

	/**
	 * The block entities of the light's culled sections, one call each: Sodium's walk of the camera's lists
	 * ({@code SodiumWorldRenderer.iterateVisibleBlockEntities}, javap 26.3 beta.1), over the light's own sorted lists: each
	 * list's sections with entities, then the region's culled block entities of each section. Global block entities are
	 * not in the lists and are not included (the gap is listed in the E5 plan). Allocates the two list iterators per call.
	 */
	public void forEachBlockEntity(Consumer<BlockEntity> consumer) {
		SortedRenderLists lists = this.sorted;
		if (lists == null) {
			return;
		}
		for (var it = lists.iterator(); it.hasNext();) {
			ChunkRenderList list = it.next();
			RenderRegion region = list.getRegion();
			ByteIterator sections = list.sectionsWithEntitiesIterator();
			if (sections == null) {
				continue;
			}
			while (sections.hasNext()) {
				BlockEntity[] culled = region.getCulledBlockEntities(sections.nextByteAsInt());
				if (culled == null) {
					continue;
				}
				for (BlockEntity entity : culled) {
					if (entity != null) {
						consumer.accept(entity);
					}
				}
			}
		}
	}

	private ChunkRenderList listFor(RenderRegion region) {
		return this.lists.computeIfAbsent(region, ChunkRenderList::new);
	}

	/**
	 * Drops the lists of regions that are no longer loaded. A new owner (a new render section manager: a world reload) drops
	 * every list. Within one owner the map is rebuilt from the loaded regions only when it holds more lists than there are
	 * loaded regions (a region unloaded since the last build), so a steady frame does no work here.
	 */
	void pruneRegions(Object owner, Collection<RenderRegion> loaded) {
		if (owner != this.listOwner) {
			this.lists.clear();
			this.listOwner = owner;
			return;
		}
		if (this.lists.size() > loaded.size()) {
			Reference2ReferenceOpenHashMap<RenderRegion, ChunkRenderList> kept = new Reference2ReferenceOpenHashMap<>(loaded.size());
			for (RenderRegion region : loaded) {
				ChunkRenderList list = this.lists.get(region);
				if (list != null) {
					kept.put(region, list);
				}
			}
			this.lists = kept;
		}
	}

	/** The number of region lists held (tests: the prune's effect). */
	int listCount() {
		return this.lists.size();
	}
}
