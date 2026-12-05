// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.terrain;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.estimation.UploadResourceBudget;
import net.caffeinemc.mods.sodium.client.render.chunk.occlusion.GraphDirection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import dev.mcms.shaders.pack.ConstValue;
import dev.mcms.shaders.pack.ShaderProperties;
import dev.mcms.shaders.runtime.shadow.ShadowCamera;

/**
 * The shadow occlusion grid (ADR 0011) over synthetic section layouts whose every section is a real Sodium
 * {@code VisibilitySet[]} ({@link ShadowFixture} resolves each layout with Sodium's own {@code DirectionalVisGraph}). What
 * the tests pin:
 *
 * <ul>
 * <li>The sweep's shape: a solid floor lights its surface and leaves the rock under it dark; a skylight shaft reaches the
 * floor under it; a buried air pocket stays dark.</li>
 * <li>Axis order and the direction selection, by a brute-force dense parallel voxel ray march of the same world: every
 * section the sweep calls lit holds the first opaque block a light ray meets, across all four untilted and all eight
 * tilted light octants.</li>
 * <li>Every gate of rule 1 (switches, direction windows, grid caps, missing and out-of-grid sections) and the near-plane
 * band's light-space mask.</li>
 * </ul>
 *
 * <p>The fixture's worlds keep solid rock along the grid's upstream faces, because rule 5 seeds the boundary: a ray may
 * enter the grid there, so an air section on an upstream face is lit (and passes light on).
 */
class ShadowOcclusionTest {

	private static final float DISTANCE = 140f;

	/** The sweep micro-benchmark's warm-up builds and measured runs (medians, so no single run's time is reported). */
	private static final int BENCH_WARMUP = 20;
	private static final int BENCH_RUNS = 21;

	@AfterEach
	void restoreSwitches() {
		System.clearProperty("mcms.shaders.shadowOcclusion");
	}

	// ---------------------------------------------------------------- synthetic layouts

	@Test
	void aSolidFloorLightsItsSurfaceAndLeavesTheRockUnderItDark() {
		ShadowFixture world = new ShadowFixture(-4, 4, -4, 2, 0, 0);
		world.fill(ShadowFixture.layout(p -> true));
		for (int x = -4; x <= 4; x++) {
			world.put(x, 0, 0, ShadowFixture.layout(ShadowFixture::solidFloor));
			world.put(x, 1, 0, ShadowFixture.air());
			world.put(x, 2, 0, ShadowFixture.air());
		}
		ShadowOcclusion occlusion = build(world, downWestSun(world), true);

		assertTrue(occlusion.active(), "every gate passes");
		assertTrue(occlusion.isLit(0, 2, 0), "the top row is the light's upstream face");
		assertTrue(occlusion.isLit(0, 0, 0), "the floor's top face is lit");
		assertFalse(occlusion.isLit(0, -1, 0), "the floor's 16-block slab blocks the light under it");
		assertFalse(occlusion.isLit(0, -3, 0), "and the rock below stays dark");
	}

	@Test
	void aSkylightShaftLightsTheFloorUnderIt() {
		ShadowFixture world = new ShadowFixture(-4, 4, -3, 1, 0, 0);
		world.fill(ShadowFixture.layout(p -> true));
		for (int y = -3; y <= 1; y++) {
			world.put(0, y, 0, ShadowFixture.layout(p -> (p & 15) != 8 || (p >> 4 & 15) != 9));
		}
		world.put(0, 1, 0, ShadowFixture.air());
		ShadowOcclusion occlusion = build(world, downWestSun(world), true);

		assertTrue(occlusion.isLit(0, 1, 0), "open air under the light");
		assertTrue(occlusion.isLit(0, 0, 0), "the shaft runs through the slab of every section");
		assertTrue(occlusion.isLit(0, -1, 0));
		assertTrue(occlusion.isLit(0, -3, 0), "the light reaches the bottom of the shaft");
	}

	@Test
	void aBuriedAirPocketStaysDark() {
		// Every section solid except a one-section air pocket at (0, -2): nothing above or beside it is open.
		ShadowFixture world = new ShadowFixture(-4, 4, -4, 2, 0, 0);
		world.fill(ShadowFixture.layout(p -> true));
		for (int x = -4; x <= 4; x++) {
			world.put(x, 2, 0, ShadowFixture.air());
		}
		world.put(0, -2, 0, ShadowFixture.air());
		ShadowOcclusion occlusion = build(world, downWestSun(world), true);

		assertTrue(occlusion.isLit(0, 2, 0));
		assertFalse(occlusion.isLit(0, -2, 0), "no light-facing face connects the pocket to the upstream row");
	}

	// ---------------------------------------------------------------- brute force ray march

	@Test
	void everyLitSectionHoldsTheFirstOpaqueBlockOfADenseParallelRay() {
		for (int octant = 0; octant < 12; octant++) {
			assertNoRayViolation(octant);
		}
	}

	private static void assertNoRayViolation(int octant) {
		float[] toward = octantTowardLight(octant);
		float[] travel = {-toward[0], -toward[1], -toward[2]};
		boolean tilted = octant < 8;
		ShadowFixture world = new ShadowFixture(0, 3, 0, 3, 0, 3);
		boolean[][] solid = fillRandomWorld(world, octant);
		// The camera sits at the world's centre, not its upstream corner: otherwise the near-plane band cuts through the
		// upstream rows and the mask suppresses downstream culling for octants whose light enters from a corner.
		ShadowCamera camera = world.camera(32.0, 32.0, 32.0, toward[0], toward[1], toward[2], tilted ? -40f : 0f, DISTANCE);
		ShadowOcclusion occlusion = new ShadowOcclusion();
		occlusion.build(camera, true, world.storage(), world.minSectionY, world.maxSectionY, 32.0, 32.0, 32.0);
		assertTrue(occlusion.active(), "octant " + octant + " is outside every transition window; L="
			+ (-camera.modelView().m02()) + "," + (-camera.modelView().m12()) + "," + (-camera.modelView().m22())
			+ " grid=" + occlusion.gridX() + "x" + occlusion.gridY() + "x" + occlusion.gridZ());
		// The band must not swallow the whole grid: at the centre the camera is inside it, and the mask is empty.
		assertFalse(occlusion.clipped(), "octant " + octant + " must have an unclipped near-plane band");
		assertTrue(occlusion.culledCells() > 0, "octant " + octant + " must cull something: " + occlusion.culledCells());

		List<String> violations = new ArrayList<>();
		int hits = 0;
		for (int rayZ = 0; rayZ < 64; rayZ++) {
			for (int rayX = 0; rayX < 64; rayX++) {
				int hit = firstOpaque(solid, travel, perpendicular(travel, rayX - 32.0, rayZ - 32.0));
				if (hit < 0) {
					continue;
				}
				hits++;
				int sx = hit & 3, sz = hit >> 2 & 3, sy = hit >> 4 & 3;
				if (!occlusion.isLit(sx, sy, sz)) {
					violations.add("octant " + octant + " ray (" + rayX + ", " + rayZ + ") first hit section (" + sx + ", "
						+ sy + ", " + sz + ") is culled");
					if (violations.size() > 4) {
						break;
					}
				}
			}
			if (violations.size() > 4) {
				break;
			}
		}
		assertTrue(hits > 200, "octant " + octant + " must march enough rays that hit something: " + hits);
		assertTrue(violations.isEmpty(), String.join("\n", violations));
	}

	/** Fills the 4 x 4 x 4 section world from the octant's seed; returns the per-section solid block table. */
	private static boolean[][] fillRandomWorld(ShadowFixture world, int octant) {
		boolean[][] solid = new boolean[64][4096];
		long seed = 0x9E3779B97F4A7C15L * (octant + 1);
		for (int y = 0; y <= 3; y++) {
			for (int z = 0; z <= 3; z++) {
				for (int x = 0; x <= 3; x++) {
					seed = seed * 6364136223846793005L + 1442695040888963407L;
					// The two extreme Y layers are fully solid, so every light direction leaves cells behind them dark: the
					// per-octant assertion that the grid culls something then holds for both Y signs.
					int kind = y == 0 || y == 3 ? 4 : (int) Math.floorMod(seed >>> 33, 6);
					boolean[] blocks = solid[y * 16 + z * 4 + x];
					for (int i = 0; i < 4096; i++) {
						int px = i & 15, py = i >> 8 & 15, pz = i >> 4 & 15;
						blocks[i] = switch (kind) {
							case 0 -> false;
							case 1 -> (py + px) % 3 != 0 && pz % 4 != 0;
							case 2 -> (px ^ pz) < 3 || py == 0;
							case 3 -> py < 8 && px < 14;
							case 4 -> true;
							default -> (py == px && pz == 7) || pz == 0;
						};
					}
					if (kind == 0) {
						world.put(x, y, z, null);  // an absent (loaded-edge) section: open
					} else {
						world.put(x, y, z, ShadowFixture.layout(p -> blocks[p]));
					}
				}
			}
		}
		return solid;
	}

	/**
	 * Marches the ray from well upstream of the 64-block world along {@code travel} with a 3D DDA (one voxel per axis
	 * change, so every step is face-adjacent, as Sodium's connectivity is), and returns the first opaque block's section
	 * packed as {@code sx | sz << 2 | sy << 4}, or -1.
	 */
	private static int firstOpaque(boolean[][] solid, float[] travel, double[] offset) {
		// A point well upstream of the box's centre, displaced by the ray's own offset in the light's cross-section.
		double x = 32.0 + offset[0] - travel[0] * 200.0;
		double y = 32.0 + offset[1] - travel[1] * 200.0;
		double z = 32.0 + offset[2] - travel[2] * 200.0;
		int ix = (int) Math.floor(x), iy = (int) Math.floor(y), iz = (int) Math.floor(z);
		double tdx = travel[0] == 0f ? Double.POSITIVE_INFINITY : 1.0 / Math.abs(travel[0]);
		double tdy = travel[1] == 0f ? Double.POSITIVE_INFINITY : 1.0 / Math.abs(travel[1]);
		double tdz = travel[2] == 0f ? Double.POSITIVE_INFINITY : 1.0 / Math.abs(travel[2]);
		double tmx = travel[0] == 0f ? Double.POSITIVE_INFINITY : (travel[0] > 0 ? ix + 1 - x : x - ix) / Math.abs(travel[0]);
		double tmy = travel[1] == 0f ? Double.POSITIVE_INFINITY : (travel[1] > 0 ? iy + 1 - y : y - iy) / Math.abs(travel[1]);
		double tmz = travel[2] == 0f ? Double.POSITIVE_INFINITY : (travel[2] > 0 ? iz + 1 - z : z - iz) / Math.abs(travel[2]);
		int sx = travel[0] > 0 ? 1 : -1, sy = travel[1] > 0 ? 1 : -1, sz = travel[2] > 0 ? 1 : -1;
		for (int step = 0; step < 3000; step++) {
			if (ix >= 0 && ix < 64 && iy >= 0 && iy < 64 && iz >= 0 && iz < 64
				&& solid[(iy >> 4) << 4 | (iz >> 4) << 2 | (ix >> 4)][ShadowFixture.local(ix & 15, iy & 15, iz & 15)]) {
				return (ix >> 4) | (iz >> 4) << 2 | (iy >> 4) << 4;
			}
			// Done once the ray is past the box on every axis it travels along.
			if (ix > 64 && sx > 0 || ix < -1 && sx < 0 || iy > 64 && sy > 0 || iy < -1 && sy < 0
				|| iz > 64 && sz > 0 || iz < -1 && sz < 0) {
				return -1;
			}
			if (tmx <= tmy && tmx <= tmz) {
				ix += sx;
				tmx += tdx;
			} else if (tmy <= tmz) {
				iy += sy;
				tmy += tdy;
			} else {
				iz += sz;
				tmz += tdz;
			}
		}
		return -1;
	}

	/** Two unit axes perpendicular to {@code travel}; a 64-ray lattice of them spans 57.6 of the 64 blocks. */
	private static double[] perpendicular(float[] travel, double u, double v) {
		// The most horizontal world axis gives the first perpendicular (the sun path's own cross-section).
		float ax = Math.abs(travel[0]), ay = Math.abs(travel[1]), az = Math.abs(travel[2]);
		double[] e1;
		if (ay <= ax && ay <= az) {
			e1 = new double[] {-travel[2], 0, travel[0]};
		} else if (ax <= az) {
			e1 = new double[] {0.0, -travel[2], travel[1]};
		} else {
			e1 = new double[] {-travel[1], travel[0], 0.0};
		}
		double l1 = Math.sqrt(e1[0] * e1[0] + e1[1] * e1[1] + e1[2] * e1[2]);
		e1[0] /= l1;
		e1[1] /= l1;
		e1[2] /= l1;
		double[] e2 = {travel[1] * e1[2] - travel[2] * e1[1], travel[2] * e1[0] - travel[0] * e1[2],
			travel[0] * e1[1] - travel[1] * e1[0]};
		double scale = 0.9;
		return new double[] {(e1[0] * u + e2[0] * v) * scale, (e1[1] * u + e2[1] * v) * scale,
			(e1[2] * u + e2[2] * v) * scale};
	}

	/**
	 * One unit vector toward the light per octant: 0-7 tilted (all sign combinations), 8-11 untilted (Z zero). The
	 * components are slightly unequal so no ray passes exactly through a voxel corner or edge: Sodium's connectivity is
	 * face-to-face, and a corner-crossing ray is not a path any face-connected flood can express.
	 */
	private static float[] octantTowardLight(int octant) {
		int i = octant % 8;
		float lx = ((i & 1) == 0 ? 1f : -1f) * 1.07f;
		float ly = ((i & 2) == 0 ? 1f : -1f) * 1.0f;
		float lz = octant >= 8 ? 0f : ((i & 4) == 0 ? 1f : -1f) * 0.93f;
		double len = Math.sqrt(lx * lx + ly * ly + lz * lz);
		return new float[] {(float) (lx / len), (float) (ly / len), (float) (lz / len)};
	}

	// ---------------------------------------------------------------- near-plane band

	// The band world: a solid run, a buried zero-quad section behind it along the low sun's travel (west and down), and a
	// cave floor sealed on five sides whose only light-facing side is the buried section's face. The camera is placed so the
	// run's corner lies a few blocks inside the near plane.
	static final int RUN_X = -8, RUN_Y = 0;
	static final int BURIED_X = -10, BURIED_Y = -1;
	static final int CAVE_X = -12, CAVE_Y = -2;

	/**
	 * ADR case (a), differential on one camera: with the run inside the near-plane band the buried zero-quad section and the
	 * sealed cave behind it stay lit (only {@code clippedMask} can keep them so); with an identical world whose run is out of
	 * the band nothing stamps and the sealed cave is culled. Removing {@code clippedMask} fails the first half.
	 */
	@Test
	void aRunInTheBandKeepsTheSealedCaveBehindItLitAndOutOfTheBandItIsCulled() {
		ShadowFixture world = bandWorld();
		ShadowOcclusion kept = buildBand(world, bandCamera(world, 4f, 0f));
		assertTrue(kept.active());
		assertTrue(kept.clipped(), "the solid run is inside the near-plane band");
		assertTrue(kept.isLit(RUN_X, RUN_Y, 0), "the run itself is lit");
		assertTrue(kept.isLit(BURIED_X, BURIED_Y, 0),
			"the buried zero-quad section behind the clipped run stays lit: only the mask can keep it so");
		assertTrue(kept.isLit(CAVE_X, CAVE_Y, 0),
			"the sealed cave whose only light-facing side is behind the clipped run stays lit");

		// The same world's run, far outside the band: nothing stamps, so the light's own graph culls the sealed cave.
		ShadowOcclusion culled = buildBand(world, bandCamera(world, 200f, 0f));
		assertTrue(culled.active());
		assertFalse(culled.clipped(), "with the run far outside the band nothing stamps");
		assertFalse(culled.isLit(CAVE_X, CAVE_Y, 0), "the sealed cave behind the solid run is culled");
	}

	/** A clean sky band stamps nothing. */
	@Test
	void cleanSkyAirInTheBandLeavesTheMaskEmpty() {
		ShadowFixture world = ShadowFixture.bandSky();
		ShadowOcclusion occlusion = buildBand(world, bandCamera(world, 4f, 0f));

		assertTrue(occlusion.active());
		assertFalse(occlusion.clipped(), "the band is pure air: nothing to clip");
	}

	/** An unbuilt section in the band is non-clean (no visibility data yet) and stamps. */
	@Test
	void anUnbuiltSectionInTheBandCountsAsNonClean() {
		ShadowFixture world = ShadowFixture.bandSky();
		world.putUnbuilt(RUN_X, RUN_Y, 0);
		ShadowOcclusion occlusion = buildBand(world, bandCamera(world, 4f, 0f));

		assertTrue(occlusion.active());
		assertTrue(occlusion.clipped(), "an unbuilt section has no visibility data, so the GPU may clip it: it stamps");
	}

	/**
	 * A built invisible section in the band is clean only when it is also all-connected: an air section ({@code EMPTY}) is,
	 * and the buried zero-quad section ({@code [0L]}, also invisible) is not. Both halves of that condition matter here.
	 */
	@Test
	void onlyAnAllConnectedInvisibleSectionInTheBandIsClean() {
		ShadowFixture airBand = ShadowFixture.bandSky();
		airBand.put(RUN_X, RUN_Y, 0, ShadowFixture.air());
		assertTrue(airBand.section(RUN_X, RUN_Y, 0).isInvisible(), "the air section reads as invisible");
		assertFalse(buildBand(airBand, bandCamera(airBand, 4f, 0f)).clipped(),
			"a built invisible all-connected section is clean");

		ShadowFixture quadBand = ShadowFixture.bandSky();
		quadBand.put(RUN_X, RUN_Y, 0, ShadowFixture.buriedZeroQuad());
		assertTrue(quadBand.section(RUN_X, RUN_Y, 0).isInvisible(), "the zero-quad section reads as invisible too");
		assertTrue(buildBand(quadBand, bandCamera(quadBand, 4f, 0f)).clipped(),
			"but it connects nothing, so the ALL_CONNECTED half fails and it stamps");
	}

	/** One instance across a clipped build and a clean one: the mask's bits are cleared before the second build uses them. */
	@Test
	void aCleanBuildClearsTheMaskSoTheNextCullWorks() {
		ShadowFixture world = bandWorld();
		ShadowOcclusion occlusion = new ShadowOcclusion();
		ShadowCamera clippedCamera = bandCamera(world, 4f, 0f);
		occlusion.build(clippedCamera, true, world.storage(), world.minSectionY, world.maxSectionY, bandCameraX,
			bandCameraY, 0.0);
		assertTrue(occlusion.clipped());
		assertTrue(occlusion.isLit(CAVE_X, CAVE_Y, 0), "the clipped build keeps the sealed cave lit");
		assertTrue(java.util.Arrays.stream(occlusion.clippedMask()).anyMatch(bits -> bits != 0L),
			"the clipped build set mask bits");

		ShadowCamera cleanCamera = bandCamera(world, 200f, 0f);
		occlusion.build(cleanCamera, true, world.storage(), world.minSectionY, world.maxSectionY, bandCameraX,
			bandCameraY, 0.0);
		assertFalse(occlusion.clipped(), "the clean band stamps nothing");
		assertTrue(java.util.Arrays.stream(occlusion.clippedMask()).allMatch(bits -> bits == 0L),
			"the mask from the previous build is cleared, so it cannot keep culling off");
		assertFalse(occlusion.isLit(CAVE_X, CAVE_Y, 0), "the clean build culls the sealed cave again");
	}

	/** {@code shadowIntervalSize} widens the band: a section just outside the plain margin is inside with a big interval. */
	@Test
	void theIntervalSizeWidensTheNearPlaneBand() {
		ShadowFixture world = ShadowFixture.bandSky();
		world.put(RUN_X, RUN_Y, 0, ShadowFixture.layout(p -> true));
		// A target distance of 30 blocks is outside the plain margin (16) and inside intervalSize 16's (about 43.7).
		ShadowOcclusion plain = buildBand(world, bandCamera(world, 30f, 0f));
		float distance = plain.bandDistance(RUN_X, RUN_Y, 0);
		assertTrue(distance > plain.nearMargin(), "the run is outside the plain margin: " + distance);
		assertFalse(plain.clipped(), "so it does not stamp");

		ShadowOcclusion widened = buildBand(world, bandCamera(world, 30f, 16f));
		assertTrue(widened.nearMargin() > plain.nearMargin() + 16f,
			"intervalSize 16 widens the margin: " + widened.nearMargin());
		assertTrue(distance < widened.nearMargin(), "the run is inside the widened margin: " + distance);
		assertTrue(widened.clipped(), "the widened band reaches the run");
	}

	/** The mask query widens the footprint by one bit on each side: a stamp one bit away is still hit, two bits is not. */
	@Test
	void theMaskQueryWidensTheFootprintByOneBit() {
		float halfSpan = 200f;
		long[] mask = new long[ShadowOcclusion.MASK_SIZE];
		ShadowOcclusion.stampBits(mask, halfSpan, bitCentre(40, halfSpan), 1f, bitCentre(20, halfSpan), 1f);
		assertTrue(ShadowOcclusion.overlapsBits(mask, halfSpan, bitCentre(39, halfSpan), 1f, bitCentre(20, halfSpan), 1f,
			1), "one bit to the left is inside the widened footprint");
		assertFalse(ShadowOcclusion.overlapsBits(mask, halfSpan, bitCentre(38, halfSpan), 1f, bitCentre(20, halfSpan), 1f,
			1), "two bits to the left is outside it");
		assertFalse(ShadowOcclusion.overlapsBits(mask, halfSpan, bitCentre(39, halfSpan), 1f, bitCentre(20, halfSpan), 1f,
			0), "without the widening the same query misses");
	}

	/** The light-space coordinate of the centre of bit {@code index}. */
	private static float bitCentre(int index, float halfSpan) {
		return (float) ((index + 0.5) / ShadowOcclusion.MASK_SIZE * 2.0 * halfSpan - halfSpan);
	}

	/**
	 * The band world: an all-air box, the solid run at {@link #RUN_X}, {@link #RUN_Y}, the buried zero-quad section behind it
	 * along the low sun's travel, and a cave floor at {@link #CAVE_X}, {@link #CAVE_Y} sealed on five sides (its only
	 * light-facing side is the buried section's face).
	 */
	private static ShadowFixture bandWorld() {
		ShadowFixture world = ShadowFixture.bandSky();
		world.put(RUN_X, RUN_Y, 0, ShadowFixture.layout(p -> true));
		world.put(BURIED_X, BURIED_Y, 0, ShadowFixture.buriedZeroQuad());
		world.put(CAVE_X, CAVE_Y, 0, ShadowFixture.air());
		for (int dx = -1; dx <= 1; dx++) {
			for (int dy = -1; dy <= 1; dy++) {
				if (dx == 0 && dy == 0) {
					continue;
				}
				world.put(CAVE_X + dx, CAVE_Y + dy, 0, ShadowFixture.layout(p -> true));
			}
		}
		return world;
	}

	/** The position the last {@link #bandCamera} solved for (the build takes the raw position apart from the matrices). */
	private static double bandCameraX, bandCameraY;

	/**
	 * A camera whose near plane crosses the run's box so the run's corner lies {@code target} blocks inside the band: the
	 * camera is moved along the light's travel until the run's band distance is that target. {@link #bandCameraX} and
	 * {@link #bandCameraY} then hold its position, which {@code build} takes apart from the camera's own matrices.
	 *
	 * @param target       blocks the run's corner should lie inside the near plane (a small number puts it in the band)
	 * @param intervalSize {@code shadowIntervalSize}, which widens the band by {@code sqrt(3) * intervalSize}
	 */
	private static ShadowCamera bandCamera(ShadowFixture world, float target, float intervalSize) {
		double[] travel = ShadowFixture.lowSunTravel();
		double x = RUN_X * 16 + 8 - travel[0] * (100.05 + target);
		double y = RUN_Y * 16 + 8 - travel[1] * (100.05 + target);
		for (int i = 0; i < 14; i++) {
			ShadowCamera camera = ShadowFixture.shadowCamera(x, y, 0.0, travel[0], travel[1], 0f, DISTANCE, intervalSize);
			ShadowOcclusion probe = new ShadowOcclusion();
			probe.build(camera, true, world.storage(), world.minSectionY, world.maxSectionY, x, y, 0.0);
			if (!probe.active()) {
				// The camera is outside the level; back toward it.
				x -= travel[0] * 16.0;
				y -= travel[1] * 16.0;
				continue;
			}
			double distance = probe.bandDistance(RUN_X, RUN_Y, 0);
			x -= travel[0] * (target - distance);
			y -= travel[1] * (target - distance);
		}
		bandCameraX = x;
		bandCameraY = y;
		return ShadowFixture.shadowCamera(x, y, 0.0, travel[0], travel[1], 0f, DISTANCE, intervalSize);
	}

	/** The band build: the camera's matrices, the world's storage, and the raw position the solve found. */
	private static ShadowOcclusion buildBand(ShadowFixture world, ShadowCamera camera) {
		ShadowOcclusion occlusion = new ShadowOcclusion();
		occlusion.build(camera, true, world.storage(), world.minSectionY, world.maxSectionY, bandCameraX, bandCameraY,
			0.0);
		return occlusion;
	}

	// ---------------------------------------------------------------- gates

	@Test
	void theSwitchAndTheCallerGateTurnTheCullOff() {
		ShadowFixture world = solidFloorWorld();
		ShadowCamera camera = downWestSun(world);

		assertTrue(build(world, camera, true).active(), "all gates on");
		assertFalse(build(world, camera, false).active(), "allowOcclusion false");

		System.setProperty("mcms.shaders.shadowOcclusion", "false");
		ShadowOcclusion off = build(world, camera, true);
		assertFalse(off.active());
		assertTrue(off.isLit(0, -3, 0), "an inactive cull answers lit everywhere");
		System.clearProperty("mcms.shaders.shadowOcclusion");
		assertTrue(build(world, camera, true).active(), "the switch reads again on the next build");
	}

	@Test
	void thePackSwitchesTurnTheCullOff() {
		ShadowFixture world = solidFloorWorld();

		assertFalse(build(world, cameraWith(world, ShaderProperties.ShadowCulling.FALSE), true).active(),
			"shadow.culling false draws every caster");
		assertFalse(build(world, cameraWith(world, ShaderProperties.ShadowCulling.REVERSED), true).active(),
			"shadow.culling reversed voxelizes caves the light never reaches");
		assertFalse(build(world, fovCamera(world), true).active(), "a perspective shadow camera has no parallel rays");
	}

	@Test
	void theDirectionWindowsTurnTheCullOff() {
		ShadowFixture world = solidFloorWorld();

		assertFalse(build(world, world.camera(0, 0, 0, 0.6f, 0.01f, 0.8f, -40f, DISTANCE), true).active(),
			"the sun/moon flip window (|L.y| under 0.02)");
		assertFalse(build(world, world.camera(0, 0, 0, 0.005f, 0.7f, 0f, 0f, DISTANCE), true).active(),
			"the noon X-flip window (|L.x| under 0.01)");
		assertFalse(build(world, world.camera(0, 0, 0, 0.7f, 0.7f, 0.005f, -40f, DISTANCE), true).active(),
			"the tilted Z window (|L.z| under 0.01)");
		assertTrue(build(world, world.camera(0, 0, 0, 0.7f, 0.7f, 0f, 0f, DISTANCE), true).active(),
			"an untilted path has L.z exactly 0 (FrameUniforms multiplies by sin(0)), so Z is inactive");
		// An untilted path with a real L.z is not what FrameUniforms produces; ADR 0011's Z rule still enables the cull with
		// Z active, and the exit mask then carries a Z direction (this pins the rule, not a frame the engine can draw).
		ShadowOcclusion zActive = build(world, world.camera(0, 0, 0, 0.7f, 0.7f, 0.05f, 0f, DISTANCE), true);
		assertTrue(zActive.active(), "an untilted path with |L.z| >= 0.01 keeps the cull with Z active");
		assertTrue((zActive.exitMask() & (1 << net.caffeinemc.mods.sodium.client.render.chunk.occlusion.GraphDirection.NORTH))
			!= 0, "and its exit mask has a Z direction");
		ShadowOcclusion zInactive = build(world, world.camera(0, 0, 0, 0.7f, 0.7f, 0f, 0f, DISTANCE), true);
		assertTrue(zInactive.active());
		assertFalse((zInactive.exitMask() & ((1 << net.caffeinemc.mods.sodium.client.render.chunk.occlusion.GraphDirection.NORTH)
			| (1 << net.caffeinemc.mods.sodium.client.render.chunk.occlusion.GraphDirection.SOUTH))) != 0,
			"an untilted path keeps Z inactive");
	}

	@Test
	void aGridPastTheCapsTurnsTheCullOffInsteadOfClamping() {
		// A shadow box of radius 600 needs 75 sections per axis (1200 blocks plus the pad), past MAX_GRID_XZ.
		ShadowFixture world = new ShadowFixture(-40, 40, 0, 0, -40, 40);
		world.fill(ShadowFixture.air());
		ShadowCamera camera = world.camera(0.0, 0.0, 0.0, 0.05f, 0.9987f, 0f, 0f, 600f);
		ShadowOcclusion occlusion = build(world, camera, true);

		assertFalse(occlusion.active(), "the widened frustum needs more than 65 sections per axis");
		assertTrue(occlusion.isLit(0, 0, 0), "an inactive cull lists every section");
		assertTrue(occlusion.isLit(39, 0, 39), "including far ones (never a clamped boundary)");
	}

	@Test
	void aLevelWithoutSectionsTurnsTheCullOff() {
		ShadowFixture world = new ShadowFixture(0, 0, -2, 0, 0, 0);
		world.fill(ShadowFixture.air());
		ShadowOcclusion occlusion = new ShadowOcclusion();
		occlusion.build(downWestSun(world), true, world.storage(), 1, 0, 0, 0, 0);
		assertFalse(occlusion.active(), "minSectionY > maxSectionY is no vertical grid at all");
	}

	@Test
	void outOfGridAndMissingSectionsStayLit() {
		ShadowFixture world = solidFloorWorld();
		world.putUnbuilt(0, 1, 0);       // reached by the light, but not built yet
		ShadowOcclusion occlusion = build(world, downWestSun(world), true);
		assertTrue(occlusion.active());

		assertTrue(occlusion.isLit(40, 0, 40), "outside the grid");
		assertTrue(occlusion.isLit(0, 3, 0), "above the level's sections");
		assertTrue(occlusion.isLit(0, 1, 0), "an unbuilt section reached by the light stays lit for its first build");
	}

	@Test
	void anAbsentSectionDoesNotBlockTheLightBehindIt() {
		// The section under the floor is absent (the loaded edge): its neighbour below must stay lit and unbuilt.
		ShadowFixture world = new ShadowFixture(-4, 4, -4, 2, 0, 0);
		world.fill(ShadowFixture.layout(p -> true));
		for (int x = -4; x <= 4; x++) {
			world.put(x, 2, 0, ShadowFixture.air());
			world.put(x, 0, 0, ShadowFixture.layout(ShadowFixture::solidFloor));
			world.put(x, -1, 0, null);
			world.put(x, -2, 0, ShadowFixture.air());
		}
		ShadowOcclusion occlusion = build(world, downWestSun(world), true);

		assertTrue(occlusion.isLit(0, -1, 0), "an absent section is lit when reached");
		assertTrue(occlusion.isLit(0, -2, 0), "and passes the light on");
	}

	// ---------------------------------------------------------------- additional synthetic cases

	/**
	 * A side overhang with an angled sun: an opaque roof seals the top, so no section is lit from the seeded boundary row,
	 * and the only light is the angled sun through the entrance. The section at the light's entrance is lit and the section
	 * under the overhang behind it is dark.
	 */
	@Test
	void aSideOverhangLightsItsEntranceAndShadesTheSectionBehindIt() {
		// Sections: y = 1 is the roof (solid everywhere), y = 0 is the passage, y = -1 is the open air under it (the world
		// has no floor section). The sun travels west and down, so its light enters the passage through its east end (x = 4)
		// and cannot reach x = 1 behind the run.
		ShadowFixture world = new ShadowFixture(0, 4, -1, 1, 0, 0);
		world.fill(ShadowFixture.layout(p -> true));
		for (int x = 0; x <= 4; x++) {
			world.put(x, 0, 0, ShadowFixture.air());
			world.put(x, -1, 0, ShadowFixture.air());
		}
		// A solid block in the passage at x = 2: x = 3 is the lit entrance, x = 1 behind it is shaded.
		world.put(2, 0, 0, ShadowFixture.layout(p -> true));
		ShadowOcclusion occlusion = build(world, downWestSun(world), true);

		assertTrue(occlusion.active());
		assertTrue(occlusion.isLit(3, 0, 0), "the passage at the light's east entrance is lit");
		assertFalse(occlusion.isLit(1, 0, 0), "the passage behind the overhang is dark: the roof seals the top");
	}

	/**
	 * Z travel: a solid roof and floor seal the world off from the Y boundary seeds and the side walls block the X seeds,
	 * so a section in the middle can only be reached by stepping along Z. An untilted path ({@code sunPathRotation == 0})
	 * keeps Z inactive and the far section is dark; a tilted path with a real {@code L.z} seeds the Z faces and the corridor
	 * carries light to it.
	 */
	@Test
	void theUntiltedPathKeepsZInactiveAndTheTiltedPathTravelsZ() {
		// Five sections per axis: a roof at y = 1 and a floor at y = -1 across the whole world, and at y = 0 a corridor open
		// from z = 2 to the upstream z face, with x = 0 and x = 4 solid so no X seed reaches the middle.
		ShadowFixture world = new ShadowFixture(0, 4, -1, 1, 0, 4);
		world.fill(ShadowFixture.layout(p -> true));
		for (int x = 1; x <= 3; x++) {
			for (int z = 2; z <= 4; z++) {
				world.put(x, 0, z, ShadowFixture.air());
			}
		}
		// The light travels down and west (its toward-light is up and east), so its upstream X face is the high-x side.
		ShadowCamera untilted = world.camera(0.0, 0.0, 0.0, 0.02f, 0.9998f, 0f, 0f, DISTANCE);
		ShadowOcclusion untiltedGrid = build(world, untilted, true);
		assertTrue(untiltedGrid.active());
		assertFalse(untiltedGrid.isLit(2, 0, 2), "without Z travel the far section is dark");
		assertTrue((untiltedGrid.exitMask() & ((1 << GraphDirection.NORTH) | (1 << GraphDirection.SOUTH))) == 0,
			"the untilted exit mask has no Z direction");

		ShadowCamera tilted = world.camera(0.0, 0.0, 0.0, 0.02f, 0.9998f, 0.05f, -40f, DISTANCE);
		ShadowOcclusion tiltedGrid = build(world, tilted, true);
		assertTrue(tiltedGrid.active());
		assertTrue((tiltedGrid.exitMask() & ((1 << GraphDirection.NORTH) | (1 << GraphDirection.SOUTH))) != 0,
			"the tilted exit mask carries a Z direction");
		assertTrue(tiltedGrid.isLit(2, 0, 2), "with Z travel the corridor carries light to the far section");
	}

	/** A level past {@code MAX_GRID_Y} sections (1024 blocks) turns the cull off rather than clamping. */
	@Test
	void aLevelPastTheVerticalCapTurnsTheCullOff() {
		ShadowFixture world = new ShadowFixture(0, 0, -40, 40, 0, 0);
		world.fill(ShadowFixture.air());
		ShadowOcclusion occlusion = new ShadowOcclusion();
		occlusion.build(downWestSun(world), true, world.storage(), -40, 40, 0.0, 0.0, 0.0);
		assertFalse(occlusion.active(), "81 sections is past MAX_GRID_Y (64)");
		assertTrue(occlusion.isLit(0, 40, 0), "an inactive cull lists every section");
	}

	// ---------------------------------------------------------------- first builds

	/**
	 * The real first-build count: {@link ShadowOcclusion#filter} wraps a {@link LightInitialBuilds} traversal, so an unbuilt
	 * section the light cannot reach never reaches the collector and is never submitted, while an unbuilt lit surface
	 * section is. A budget of no time (0 nanos) makes the submission a no-op, so the count is the collector's own list.
	 */
	@Test
	void unlitUnbuiltSectionsAreNotCollectedAndLitUnbuiltSurfaceSectionsAre() {
		ShadowFixture world = new ShadowFixture(-4, 4, -4, 2, 0, 0);
		world.fill(ShadowFixture.layout(p -> true));
		for (int x = -4; x <= 4; x++) {
			world.put(x, 2, 0, ShadowFixture.air());
			world.put(x, 0, 0, ShadowFixture.layout(ShadowFixture::solidFloor));
		}
		// Unbuilt sections: one in the open surface air (lit), one deep in the rock (unlit).
		world.putUnbuilt(0, 2, 0);
		world.putUnbuilt(0, -3, 0);
		// A section waiting for its first build has Sodium's INITIAL_BUILD pending update (LightInitialBuilds.wantsInitialBuild).
		world.section(0, 2, 0).setPendingUpdate(net.caffeinemc.mods.sodium.client.render.chunk.ChunkUpdateTypes.INITIAL_BUILD, 0L);
		world.section(0, -3, 0).setPendingUpdate(net.caffeinemc.mods.sodium.client.render.chunk.ChunkUpdateTypes.INITIAL_BUILD, 0L);
		ShadowOcclusion occlusion = build(world, downWestSun(world), true);
		assertTrue(occlusion.active());

		List<RenderSection> collected = new ArrayList<>();
		LightInitialBuilds firstBuilds = new LightInitialBuilds();
		LightInitialBuilds.Port port = new LightInitialBuilds.Port() {
			@Override
			public boolean cameraIdle() {
				return true;
			}

			@Override
			public net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkJobCollector newCollector() {
				return new net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkJobCollector(0L,
					result -> { });
			}

			@Override
			public UploadResourceBudget newBudget() {
				return new UploadResourceBudget() {
					@Override
					public boolean isAvailable() {
						return false;  // no time: end() submits nothing, so the collector's list is what begin() found
					}

					@Override
					public void consume(long duration, long size) {
					}
				};
			}

			@Override
			public void submit(net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkJobCollector c,
					RenderSection section, UploadResourceBudget budget) {
				collected.add(section);
			}
		};
		// The collector records every visit through LightInitialBuilds' own lookup; wrap it so only lit sections reach it.
		var visitor = occlusion.filter(firstBuilds.begin((x, y, z) -> { }, world.storage(), port));
		for (int x = -3; x <= 3; x++) {
			visitor.visit(x, 2, 0);   // the surface air row, where the unbuilt surface section sits
			visitor.visit(x, -3, 0);  // deep rock, where the unbuilt dark section sits
		}
		firstBuilds.end(port);

		// LightInitialBuilds collects internally; a budget of no time still tells us nothing was submitted, so count the
		// candidates through a second run whose budget has room.
		assertTrue(collected.isEmpty(), "a budget with no time submits nothing");

		collected.clear();
		LightInitialBuilds.Port room = new LightInitialBuilds.Port() {
			@Override
			public boolean cameraIdle() {
				return true;
			}

			@Override
			public net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkJobCollector newCollector() {
				return new net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkJobCollector(
					Long.MAX_VALUE, result -> { });
			}

			@Override
			public UploadResourceBudget newBudget() {
				return new UploadResourceBudget() {
					@Override
					public boolean isAvailable() {
						return true;
					}

					@Override
					public void consume(long duration, long size) {
					}
				};
			}

			@Override
			public void submit(net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkJobCollector c,
					RenderSection section, UploadResourceBudget budget) {
				collected.add(section);
			}
		};
		LightInitialBuilds firstBuilds2 = new LightInitialBuilds();
		var visitor2 = occlusion.filter(firstBuilds2.begin((x, y, z) -> { }, world.storage(), room));
		for (int x = -3; x <= 3; x++) {
			visitor2.visit(x, 2, 0);
			visitor2.visit(x, -3, 0);
		}
		firstBuilds2.end(room);

		assertTrue(collected.stream().anyMatch(sec -> sec.getChunkX() == 0 && sec.getChunkY() == 2),
			"the lit unbuilt surface section is submitted: " + collected);
		assertFalse(collected.stream().anyMatch(sec -> sec.getChunkX() == 0 && sec.getChunkY() == -3),
			"the unlit unbuilt rock section is not submitted: " + collected);
	}

	// ---------------------------------------------------------------- timing

	@Test
	void theSweepCostsLittleOnRealisticGrids() {
		// The two realistic grids of the ADR (26 x 24 x 26 and the 65 x 24 x 65 cap), each measured cold (a column walk with
		// the links wired, a new graph version per build) and cached (the same key again: no sweep at all). No wall-clock
		// assertion: the measurement is the output, and the test fails only if a fill cannot run at all.
		// The fixture world is one section narrower than the grid it produces at this layout, so a 25-section world gives
		// the ADR's 26-grid and a 64-section world the 65-grid.
		long[][] small = sweepNanos(25, 24, 25);
		long[][] large = sweepNanos(65, 24, 65);
		System.out.printf("shadow occlusion build: 26x24x26 cold %d us, cached %d us; 65x24x65 cold %d us, cached %d us%n",
			small[0][0] / 1000L, small[1][0] / 1000L, large[0][0] / 1000L, large[1][0] / 1000L);
		assertTrue(small[0][0] > 0L && large[0][0] > 0L, "both grids filled cold");
		assertTrue(small[1][0] > 0L && large[1][0] > 0L, "both grids answered cached");
	}

	/**
	 * One grid's cold and cached times in nanoseconds (medians of {@link #BENCH_RUNS} builds after {@link #BENCH_WARMUP}
	 * warm-ups): a surface world (air above, rock below) seen from a camera above it, so the near-plane band sits in sky and
	 * the grid culls the rock. Columns are wired like Sodium's, and each cold build gets a new graph version so the cache
	 * cannot answer it; the cached runs repeat the last key, so each is a hit.
	 *
	 * @return {@code {cold {median, min}, cached {median, min}}}
	 */
	private static long[][] sweepNanos(int sizeX, int sizeY, int sizeZ) {
		ShadowFixture world = new ShadowFixture(0, sizeX - 1, 0, sizeY - 1, 0, sizeZ - 1);
		ShadowFixture.SectionLayout rock = ShadowFixture.layout(p -> true);
		ShadowFixture.SectionLayout air = ShadowFixture.air();
		int surface = sizeY * 3 / 4;
		for (int y = 0; y < sizeY; y++) {
			for (int z = 0; z < sizeZ; z++) {
				for (int x = 0; x < sizeX; x++) {
					world.put(x, y, z, y >= surface ? air : rock);
				}
			}
		}
		world.wireColumns();
		// The light travels down and a little east; the shadow box is sized so the widened grid is the requested size and
		// inside MAX_GRID_XZ (the pad is ~24 blocks each way plus the corner growth).
		float radius = (sizeX - 1) * 8f - 47f;
		double camX = sizeX * 8.0, camY = sizeY * 16.0, camZ = sizeZ * 8.0;
		ShadowCamera camera = world.camera(camX, camY, camZ, 0.20f, 0.9798f, 0f, 0f, radius);
		ShadowOcclusion occlusion = new ShadowOcclusion();
		int version = 0;
		for (int i = 0; i < BENCH_WARMUP; i++) {
			occlusion.build(camera, true, world.storage(), ++version, 0, sizeY - 1, camX, camY, camZ);
		}
		assertTrue(occlusion.active(), "the benchmark grid must be active: " + occlusion.gridX() + "x" + occlusion.gridY()
			+ "x" + occlusion.gridZ());
		assertTrue(occlusion.gridX() >= sizeX - 1 && occlusion.gridZ() >= sizeZ - 2,
			"the benchmark grid must be the requested size: " + occlusion.gridX() + "x" + occlusion.gridY() + "x"
				+ occlusion.gridZ());
		long[] cold = new long[BENCH_RUNS];
		for (int i = 0; i < cold.length; i++) {
			long start = System.nanoTime();
			occlusion.build(camera, true, world.storage(), ++version, 0, sizeY - 1, camX, camY, camZ);
			cold[i] = System.nanoTime() - start;
		}
		int cachedKey = version;
		long[] cached = new long[BENCH_RUNS];
		for (int i = 0; i < cached.length; i++) {
			long start = System.nanoTime();
			occlusion.build(camera, true, world.storage(), cachedKey, 0, sizeY - 1, camX, camY, camZ);
			cached[i] = System.nanoTime() - start;
		}
		assertTrue(occlusion.cacheHits() >= BENCH_RUNS, "the cached runs must have hit: " + occlusion.cacheHits());
		java.util.Arrays.sort(cold);
		java.util.Arrays.sort(cached);
		System.out.printf("  %dx%dx%d grid -> %dx%dx%d: %d lit, %d culled%n", sizeX, sizeY, sizeZ,
			occlusion.gridX(), occlusion.gridY(), occlusion.gridZ(), occlusion.litCells(), occlusion.culledCells());
		return new long[][] {{cold[cold.length / 2], cold[0]}, {cached[cached.length / 2], cached[0]}};
	}

	// ---------------------------------------------------------------- helpers

	private static ShadowFixture solidFloorWorld() {
		ShadowFixture world = new ShadowFixture(-4, 4, -4, 2, 0, 0);
		world.fill(ShadowFixture.layout(p -> true));
		for (int x = -4; x <= 4; x++) {
			world.put(x, 2, 0, ShadowFixture.air());
			world.put(x, 1, 0, ShadowFixture.air());
			world.put(x, 0, 0, ShadowFixture.layout(ShadowFixture::solidFloor));
		}
		return world;
	}

	private static ShadowOcclusion build(ShadowFixture world, ShadowCamera camera, boolean allowOcclusion) {
		ShadowOcclusion occlusion = new ShadowOcclusion();
		occlusion.build(camera, allowOcclusion, world.storage(), world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		return occlusion;
	}

	/**
	 * A steep sun east of the camera and a little up: its light points east and up, so it travels down and west. Both
	 * active axes are outside the transition windows.
	 */
	private static ShadowCamera downWestSun(ShadowFixture world) {
		return world.camera(0.0, 0.0, 0.0, 0.05f, 0.9987f, 0f, 0f, DISTANCE);
	}

	/** A 20-degree sun east and above (untilted): its light travels down and west, the low sun the near-plane band guards. */
	private static ShadowCamera lowSun(ShadowFixture world) {
		double elevation = Math.toRadians(20.0);
		return world.camera(0.0, 0.0, 0.0, (float) Math.cos(elevation), (float) Math.sin(elevation), 0f, 0f, DISTANCE);
	}

	private static ShadowCamera cameraWith(ShadowFixture world, ShaderProperties.ShadowCulling culling) {
		Map<String, ConstValue> constants = new HashMap<>();
		constants.put("shadowDistance", ConstValue.parse("float", Float.toString(DISTANCE)).orElseThrow());
		ShadowCamera camera = new ShadowCamera();
		camera.configure(ShadowCamera.Settings.of(constants, 0f, culling));
		camera.update(0.0, 0.0, 0.0, 0.05f, 0.9987f, 0f);
		return camera;
	}

	private static ShadowCamera fovCamera(ShadowFixture world) {
		Map<String, ConstValue> constants = new HashMap<>();
		constants.put("shadowDistance", ConstValue.parse("float", Float.toString(DISTANCE)).orElseThrow());
		constants.put("shadowMapFov", ConstValue.parse("float", "70").orElseThrow());
		ShadowCamera camera = new ShadowCamera();
		camera.configure(ShadowCamera.Settings.of(constants, 0f));
		camera.update(0.0, 0.0, 0.0, 0.05f, 0.9987f, 0f);
		return camera;
	}
}
