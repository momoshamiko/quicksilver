// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.terrain;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import dev.mcms.shaders.runtime.shadow.ShadowCamera;

/**
 * ADR 0011 Revision 2's two additions to {@link ShadowOcclusion}: the column-major sweep over Sodium's
 * {@code adjacentDown}/{@code adjacentUp} links, and the cross-frame cache keyed on the section graph's version and the
 * light frame's drift.
 *
 * <p>The column-walk tests compare the sweep against a pure {@link SectionStorage#getConsistent} reference (the same DAG
 * sweep with no pointer walk) cell by cell, so a link that points to the wrong section, a disposed section, or an absent
 * column shows up as a mismatch rather than as a silently different grid.
 */
class ShadowOcclusionRevision2Test {

	@AfterEach
	void restore() {
		System.clearProperty("mcms.shaders.shadowOcclusionCache");
	}

	// ---------------------------------------------------------------- column walk

	@Test
	void theColumnWalkMatchesThePureLookupSweepCellByCell() {
		Random random = new Random(20261130L);
		for (int round = 0; round < 12; round++) {
			assertColumnParity(random);
		}
	}

	private static void assertColumnParity(Random random) {
		ShadowFixture world = new ShadowFixture(-3, 3, -4, 4, -3, 3);
		world.fill(ShadowFixture.layout(p -> true));
		for (int y = -4; y <= 4; y++) {
			for (int z = -3; z <= 3; z++) {
				for (int x = -3; x <= 3; x++) {
					int kind = random.nextInt(6);
					switch (kind) {
						case 0 -> world.put(x, y, z, ShadowFixture.air());
						case 1 -> world.put(x, y, z, ShadowFixture.layout(p -> (p >> 8 & 15) < 8));
						case 2 -> world.put(x, y, z, null);  // an absent column: the loaded edge
						case 3 -> world.put(x, y, z, ShadowFixture.air());  // unlit gaps follow from the solid layers
						default -> world.put(x, y, z, ShadowFixture.layout(p -> true));
					}
				}
			}
		}
		// A disposed section keeps its place in the storage, as Sodium leaves it.
		world.disposeSection(0, 0, 0);
		world.wireColumns();
		ShadowCamera camera = world.camera(0.0, 0.0, 0.0, 0.55f, 0.82f, 0.15f, -40f, 140f);

		ShadowOcclusion walked = new ShadowOcclusion();
		walked.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		assertTrue(walked.active(), "the reference grid must be active for the comparison to mean anything");
		ShadowOcclusion reference = pureSweep(world, camera);
		assertArrayEquals(reference.litMask(), walked.litMask(), "a cell differs between the column walk and the pure lookups");
	}

	/**
	 * The advance-first rule's own case, taken from a searched world (3 x 3 x 3 sections, one hand-built layout per cell)
	 * whose grid really holds a lit / unlit / lit column: the pointer must step across the sealed middle before the lower
	 * lit cell is used, so a walk that stepped after using the section would read the wrong one.
	 */
	@Test
	void aColumnWithALitCellAfterAnUnlitOneIsWalkedCorrectly() {
		// The kinds are the searched world's, in (x, y, z) order; each maps to one built layout below.
		int[][][] kinds = {
			{{2, 4, 4}, {1, 2, 3}, {3, 1, 0}},
			{{4, 3, 0}, {4, 1, 0}, {0, 0, 0}},
			{{3, 1, 1}, {2, 0, 3}, {4, 1, 3}},
		};
		ShadowFixture world = new ShadowFixture(0, 2, 0, 2, 0, 2);
		for (int y = 0; y < 3; y++) {
			for (int z = 0; z < 3; z++) {
				for (int x = 0; x < 3; x++) {
					world.put(x, y, z, searchedLayout(kinds[y][z][x]));
				}
			}
		}
		world.wireColumns();
		ShadowCamera camera = world.camera(16.0, 16.0, 16.0, 0.9f, 0.4f, 0.15f, -40f, 24f);
		ShadowOcclusion walked = new ShadowOcclusion();
		walked.build(camera, true, world.storage(), 1, 0, 2, 16.0, 16.0, 16.0);
		assertTrue(walked.active(), "the probe grid must be active");
		ShadowOcclusion reference = new ShadowOcclusion();
		reference.usePureLookups();
		reference.build(camera, true, world.storage(), 1, 0, 2, 16.0, 16.0, 16.0);
		assertArrayEquals(reference.litMask(), walked.litMask(), "the walk differs from the pure sweep on the probe world");
		assertTrue(hasLitAfterUnlitInAColumn(walked), "the probe world must hold a lit cell after an unlit one in one column");
	}

	/** The five section layouts the searched probe world uses (solid, air, and three single-face openings). */
	private static ShadowFixture.SectionLayout searchedLayout(int kind) {
		return switch (kind) {
			case 0 -> ShadowFixture.layout(p -> true);
			case 1 -> ShadowFixture.air();
			case 2 -> ShadowFixture.layout(p -> (p & 15) == 15);              // an opening through the section's east face
			case 3 -> ShadowFixture.layout(p -> (p >> 8 & 15) < 8);            // closed through its lower half
			default -> ShadowFixture.layout(p -> (p >> 4 & 15) == 15);         // an opening through its south face
		};
	}

	/**
	 * Whether any (x, z) column has a lit cell after an unlit one in the sweep's own {@code y} order (upstream first): the
	 * case the column walk's advance-first rule protects (the pointer must step before the section is used, even across an
	 * unlit gap). The walk starts at the upstream {@code y}, which is the far end when the light travels down.
	 */
	private static boolean hasLitAfterUnlitInAColumn(ShadowOcclusion occlusion) {
		byte[] mask = occlusion.litMask();
		int sizeY = occlusion.gridY();
		int sizeZ = occlusion.gridZ();
		int sizeX = mask.length / (sizeY * sizeZ);
		boolean down = (occlusion.exitMask() & 1) != 0;  // DOWN is bit 0: the sweep runs from y = maxY down
		for (int x = 0; x < sizeX; x++) {
			for (int z = 0; z < sizeZ; z++) {
				boolean sawUnlit = false;
				for (int i = 0; i < sizeY; i++) {
					int y = down ? sizeY - 1 - i : i;
					boolean lit = mask[y + sizeY * (z + sizeZ * x)] != 0;
					if (!lit) {
						sawUnlit = true;
					} else if (sawUnlit) {
						return true;
					}
				}
			}
		}
		return false;
	}

	/** The same DAG sweep, reading every section through {@code getConsistent} and taking no pointer step. */
	private static ShadowOcclusion pureSweep(ShadowFixture world, ShadowCamera camera) {
		ShadowOcclusion occlusion = new ShadowOcclusion();
		occlusion.usePureLookups();
		occlusion.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		return occlusion;
	}

	@Test
	void aLoadedColumnCostsOneConsistentLookup() {
		// A world wide enough to hold the whole grid, so every column is loaded and the walk finds its first lit cell
		// through the storage exactly once. A small shadow distance keeps the grid inside the fixture.
		ShadowFixture world = new ShadowFixture(-8, 8, -4, 4, -8, 8);
		world.fill(ShadowFixture.layout(p -> true));
		for (int y = -4; y <= 4; y++) {
			for (int z = -8; z <= 8; z++) {
				for (int x = -8; x <= 8; x++) {
					world.put(x, y, z, y >= 0 ? ShadowFixture.air() : ShadowFixture.layout(p -> true));
				}
			}
		}
		world.wireColumns();
		ShadowCamera camera = world.camera(0.0, 0.0, 0.0, 0.35f, 0.93f, 0.0f, 0f, 40f);
		ShadowOcclusion occlusion = new ShadowOcclusion();
		world.resetLookups();
		occlusion.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		assertTrue(occlusion.active());
		// Exactly one lookup per (x, z) column of the grid: the walk reaches each column's first lit cell once and then
		// steps by pointer for the rest.
		int columns = occlusion.gridX() * occlusion.gridZ();
		assertEquals(columns, world.lookups(), "one lookup per loaded column, not one per lit cell");
		assertTrue(occlusion.litCells() > columns, "the columns must hold more than their first cell: " + occlusion.litCells());
	}

	// ---------------------------------------------------------------- cache

	@Test
	void aSteadyFrameHitsTheCacheWithNoLookup() {
		ShadowFixture world = new ShadowFixture(-3, 3, -4, 4, -3, 3);
		world.fill(ShadowFixture.air());
		world.wireColumns();
		ShadowCamera camera = world.camera(0.0, 0.0, 0.0, 0.35f, 0.93f, 0f, 0f, 140f);
		ShadowOcclusion occlusion = new ShadowOcclusion();
		occlusion.build(camera, true, world.storage(), 7, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		assertTrue(occlusion.active());
		assertEquals(0L, occlusion.cacheHits(), "the first build is a rebuild");

		world.resetLookups();
		occlusion.build(camera, true, world.storage(), 7, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		assertEquals(1L, occlusion.cacheHits(), "the second, unchanged frame is a hit");
		assertEquals(1L, occlusion.cacheRebuilds());
		assertEquals(0, world.lookups(), "a hit takes no section lookup");
		assertTrue(occlusion.cached(), "the grid still answers");
	}

	@Test
	void everyCacheKeyTermAloneForcesARebuild() {
		ShadowFixture world = new ShadowFixture(-3, 3, -4, 4, -3, 3);
		world.fill(ShadowFixture.air());
		world.wireColumns();
		ShadowCamera camera = world.camera(0.0, 0.0, 0.0, 0.35f, 0.93f, 0f, 0f, 140f);
		ShadowOcclusion occlusion = new ShadowOcclusion();

		// The first build is always a rebuild; then a graph version bump alone is another.
		build(occlusion, world, camera, 1);
		assertEquals(1L, occlusion.cacheRebuilds(), "the first build is a rebuild");
		build(occlusion, world, camera, 2);
		assertEquals(2L, occlusion.cacheRebuilds(), "a graph version bump rebuilds");

		// Another storage instance alone.
		ShadowFixture other = new ShadowFixture(-3, 3, -4, 4, -3, 3);
		other.fill(ShadowFixture.air());
		build(occlusion, other, camera, 2);
		assertEquals(3L, occlusion.cacheRebuilds(), "another storage rebuilds");

		// Another exit mask alone (the light's octant).
		ShadowCamera otherOctant = world.camera(0.0, 0.0, 0.0, -0.35f, 0.93f, 0f, 0f, 140f);
		build(occlusion, other, otherOctant, 2);
		assertEquals(4L, occlusion.cacheRebuilds(), "another exit mask rebuilds");

		// A grid bound change alone: the camera moved far enough sideways to slide the grid a section over, with the same
		// light octant and every other key term unchanged.
		ShadowCamera faraway = world.camera(48.0, 0.0, 0.0, -0.35f, 0.93f, 0f, 0f, 140f);
		buildAt(occlusion, other, faraway, 2, 48.0, 0.0);
		assertEquals(5L, occlusion.cacheRebuilds(), "a grid bound change rebuilds");

		// A steady frame after the shake-up is a hit; a fresh instance's second frame is a hit too; the switch off never hits.
		buildAt(occlusion, other, faraway, 2, 48.0, 0.0);
		assertEquals(5L, occlusion.cacheRebuilds(), "the same frame again is a hit");
		assertEquals(1L, occlusion.cacheHits());
		ShadowOcclusion steady = new ShadowOcclusion();
		build(steady, other, faraway, 2);
		build(steady, other, faraway, 2);
		assertEquals(1L, steady.cacheRebuilds(), "a genuinely steady second frame is a hit");
		assertEquals(1L, steady.cacheHits());
		long hitsBefore = occlusion.cacheHits();
		System.setProperty("mcms.shaders.shadowOcclusionCache", "false");
		occlusion.build(faraway, true, other.storage(), 2, other.minSectionY, other.maxSectionY, 48.0, 0.0, 0.0);
		assertEquals(hitsBefore, occlusion.cacheHits(), "the switch off never hits");
		occlusion.deactivate();
		assertFalse(occlusion.cached(), "deactivate clears the cache");

		System.clearProperty("mcms.shaders.shadowOcclusionCache");
	}

	// ---------------------------------------------------------------- the cache key's terms, one at a time

	/**
	 * A flat, fully loaded world whose grid is smaller than the fixture, so a camera move or a small light turn never leaves
	 * it: every test below changes exactly one cache-key term.
	 */
	private static ShadowFixture driftWorld() {
		ShadowFixture world = new ShadowFixture(-12, 12, -4, 4, -12, 12);
		world.fill(ShadowFixture.layout(p -> true));
		for (int y = 0; y <= 4; y++) {
			for (int z = -12; z <= 12; z++) {
				for (int x = -12; x <= 12; x++) {
					world.put(x, y, z, ShadowFixture.air());
				}
			}
		}
		world.wireColumns();
		return world;
	}

	/**
	 * A camera at the origin whose light is {@code elevationDegrees} above the horizon and tilted by {@code towardZ}. Its
	 * shadow grid does not snap, and its orthographic near plane translates with the viewer, so in world space only a change
	 * of the light's direction (or a raw move the snapping would otherwise hide) drifts it.
	 */
	private static ShadowCamera sunAt(double elevationDegrees, float towardZ) {
		double e = Math.toRadians(elevationDegrees);
		ShadowCamera camera = new ShadowCamera();
		camera.configure(ShadowCamera.Settings.of(java.util.Map.of("shadowDistance",
			dev.mcms.shaders.pack.ConstValue.parse("float", "64").orElseThrow()), 0f));
		camera.update(0.0, 0.0, 0.0, (float) Math.cos(e), (float) Math.sin(e), towardZ);
		return camera;
	}

	/**
	 * The drift bound's own arithmetic, at its limit: the exact maximum of an affine function over a box is the value at
	 * the centre plus each half extent times its axis coefficient, so a coefficient inside the slack passes and one just
	 * past it fails, on every axis and for a pure offset.
	 */
	@Test
	void theCornerDriftBoundIsExactAtItsLimit() {
		// A 32 x 16 x 32 block box centred at the origin: hx = 16, hy = 8, hz = 16.
		double gx = 0, gy = 0, gz = 0, hx = 16, hy = 8, hz = 16;
		assertEquals(0.0, ShadowOcclusion.cornerDrift(0, 0, 0, 0, gx, gy, gz, hx, hy, hz), 1e-9);
		// A pure offset moves every corner by the same amount.
		assertEquals(2.0, ShadowOcclusion.cornerDrift(0, 0, 0, 2.0, gx, gy, gz, hx, hy, hz), 1e-9);
		assertEquals(2.1, ShadowOcclusion.cornerDrift(0, 0, 0, -2.1, gx, gy, gz, hx, hy, hz), 1e-9);
		// A coefficient of 1/8 on X is exactly 2 blocks across the 16-block half extent; a larger one passes it.
		assertEquals(2.0, ShadowOcclusion.cornerDrift(0.125, 0, 0, 0, gx, gy, gz, hx, hy, hz), 1e-9);
		assertTrue(ShadowOcclusion.cornerDrift(0.125 * 1.05, 0, 0, 0, gx, gy, gz, hx, hy, hz) > 2.0);
		// The signs of the offset and the axes add up.
		assertEquals(3.0, ShadowOcclusion.cornerDrift(0.0625, 0, 0, 2.0, gx, gy, gz, hx, hy, hz), 1e-9);
		// Every axis contributes: 1/8 on Y is 1 block, 1/16 on Z is 1 block.
		assertEquals(2.0, ShadowOcclusion.cornerDrift(0, 0.125, 0.0625, 0, gx, gy, gz, hx, hy, hz), 1e-9);
	}

	/**
	 * The near-plane bound, isolated: with no grid snapping a camera move along the light translates the world-space near
	 * plane by exactly the move, so 1.9 blocks is inside {@link ShadowOcclusion#CACHE_SLACK} and 2.1 is past it.
	 */
	@Test
	void aMoveOf1Point9AlongTheLightHitsAnd2Point1Rebuilds() {
		ShadowFixture world = driftWorld();
		ShadowCamera base = sunAt(88.5, 0f);
		float towardX = base.modelView().m02(), towardY = base.modelView().m12();
		ShadowOcclusion occlusion = new ShadowOcclusion();
		occlusion.build(base, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		String bounds = occlusion.boundsForTest();

		// The light's travel is -toward, so moving along it by `along` moves the camera by -toward * along.
		occlusion.build(base, true, world.storage(), 1, world.minSectionY, world.maxSectionY, -towardX * 1.9,
			-towardY * 1.9, 0.0);
		assertEquals(bounds, occlusion.boundsForTest(), "the 1.9-block move must keep the grid");
		assertEquals(1L, occlusion.cacheHits(), "a 1.9-block move along the light is inside CACHE_SLACK");
		assertEquals(1L, occlusion.cacheRebuilds(), "and did not rebuild");

		occlusion.build(base, true, world.storage(), 1, world.minSectionY, world.maxSectionY, -towardX * 2.1,
			-towardY * 2.1, 0.0);
		assertEquals(2L, occlusion.cacheRebuilds(), "a 2.1-block move along the light is past CACHE_SLACK");
	}

	@Test
	void theDriftIsMeasuredFromTheSnapshotNotTheLastFrame() {
		ShadowFixture world = driftWorld();
		ShadowCamera base = sunAt(88.5, 0f);
		float towardX = base.modelView().m02(), towardY = base.modelView().m12();
		ShadowOcclusion occlusion = new ShadowOcclusion();
		occlusion.build(base, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		long builtAt = occlusion.cacheRebuilds();

		// Three half-block steps: cumulative drift 0.5, 1.0, 1.5. Each is measured from the build frame, so all hit; the
		// next frame past 1.9 (below) is the one that rebuilds, which is only true if the reference stayed the build frame.
		for (int step = 1; step <= 3; step++) {
			double along = step * 0.5;
			occlusion.build(base, true, world.storage(), 1, world.minSectionY, world.maxSectionY, -towardX * along,
				-towardY * along, 0.0);
			assertEquals(builtAt, occlusion.cacheRebuilds(), "a cumulative drift of " + along + " blocks must still hit");
		}
		assertEquals(3L, occlusion.cacheHits());

		// A 2.4-block total is past the bound (1.9 is the last hit, measured in the test above).
		occlusion.build(base, true, world.storage(), 1, world.minSectionY, world.maxSectionY, -towardX * 2.4,
			-towardY * 2.4, 0.0);
		assertEquals(builtAt + 1L, occlusion.cacheRebuilds(), "the cumulative drift past 1.9 blocks rebuilds");
	}

	/**
	 * The unclipped {@code (u, v)} limit, isolated: a 3-degree sun (so a raw camera Y move drifts the light-space frame by
	 * {@code sin 3 = 0.052} blocks per block, and the near plane by far less than {@link ShadowOcclusion#CACHE_SLACK}), no
	 * snapping, and only the raw Y changed, so the grid bounds never move. A 15-block move is inside the 16 the bound
	 * allows; 17 is past it.
	 */
	@Test
	void aRawYMovesTheFrameFifteenBlocksItHitsAndSeventeenItRebuilds() {
		ShadowFixture world = rawYWorld(false);
		ShadowCamera camera = rawYSun();
		ShadowOcclusion occlusion = new ShadowOcclusion();
		occlusion.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		String bounds = occlusion.boundsForTest();

		occlusion.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 15.0, 0.0);
		assertArrayEquals(bounds.toCharArray(), occlusion.boundsForTest().toCharArray(),
			"the raw-Y move must keep the grid");
		assertEquals(1L, occlusion.cacheHits(), "15 blocks of frame drift is inside the 16 the unclipped bound allows");
		assertEquals(1L, occlusion.cacheRebuilds(), "and did not rebuild");

		occlusion.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 17.0, 0.0);
		assertEquals(2L, occlusion.cacheRebuilds(), "17 blocks of frame drift is past the unclipped bound");
	}

	/**
	 * The clipped bound is half a mask bit, not 16 blocks: the very same raw-Y moves that an unclipped band allows rebuild
	 * once the band stamps. Both worlds keep their grid bounds under the moves.
	 */
	@Test
	void theClippedBoundIsHalfAMaskBitWhereTheUnclippedOneIsSixteenBlocks() {
		ShadowFixture rock = rawYWorld(true);
		ShadowCamera camera = rawYSun();
		ShadowOcclusion clipped = new ShadowOcclusion();
		clipped.build(camera, true, rock.storage(), 1, rock.minSectionY, rock.maxSectionY, 0.0, 0.0, 0.0);
		assertTrue(clipped.clipped(), "the rock world's 3-degree band must be clipped");
		String clippedBounds = clipped.boundsForTest();
		clipped.build(camera, true, rock.storage(), 1, rock.minSectionY, rock.maxSectionY, 0.0, 1.0, 0.0);
		assertTrue(clippedBounds.equals(clipped.boundsForTest()), "the 1-block move must keep the grid");
		assertEquals(1L, clipped.cacheHits(), "1 block of frame drift is inside half a mask bit");

		clipped.build(camera, true, rock.storage(), 1, rock.minSectionY, rock.maxSectionY, 0.0, 5.0, 0.0);
		assertTrue(clippedBounds.equals(clipped.boundsForTest()), "the 5-block move must keep the grid");
		assertEquals(2L, clipped.cacheRebuilds(), "5 blocks of frame drift is past half a mask bit (~3.05)");

		// The same 5-block move on the unclipped world hits: the tight bound is the one that fired above.
		ShadowFixture air = rawYWorld(false);
		ShadowOcclusion unclipped = new ShadowOcclusion();
		unclipped.build(camera, true, air.storage(), 1, air.minSectionY, air.maxSectionY, 0.0, 0.0, 0.0);
		assertFalse(unclipped.clipped(), "the air world's band must be unclipped");
		String airBounds = unclipped.boundsForTest();
		unclipped.build(camera, true, air.storage(), 1, air.minSectionY, air.maxSectionY, 0.0, 5.0, 0.0);
		assertTrue(airBounds.equals(unclipped.boundsForTest()), "the 5-block move must keep the grid");
		assertEquals(1L, unclipped.cacheHits(), "the same 5 blocks an unclipped band allows");
	}

	/**
	 * The world the raw-Y drift tests use: air above solid rock (or all air), wide and tall enough that the grid stays put
	 * under any move they make.
	 */
	private static ShadowFixture rawYWorld(boolean rock) {
		ShadowFixture world = new ShadowFixture(-12, 12, -8, 4, -12, 12);
		world.fill(rock ? ShadowFixture.layout(p -> true) : ShadowFixture.air());
		if (rock) {
			for (int y = 0; y <= 4; y++) {
				for (int z = -12; z <= 12; z++) {
					for (int x = -12; x <= 12; x++) {
						world.put(x, y, z, ShadowFixture.air());
					}
				}
			}
		}
		world.wireColumns();
		return world;
	}

	/** A 3-degree sun (so {@code sin 3} scales a raw Y move into frame drift), with no snapping. */
	private static ShadowCamera rawYSun() {
		double e = Math.toRadians(3.0);
		ShadowCamera camera = new ShadowCamera();
		camera.configure(ShadowCamera.Settings.of(java.util.Map.of("shadowDistance",
			dev.mcms.shaders.pack.ConstValue.parse("float", "140").orElseThrow(), "shadowIntervalSize",
			dev.mcms.shaders.pack.ConstValue.parse("float", "0").orElseThrow()), 0f));
		camera.update(0.0, 0.0, 0.0, (float) Math.cos(e), (float) Math.sin(e), 0f);
		return camera;
	}

	@Test
	void aSidewaysMoveAcrossASectionBoundaryRebuildsAndMatchesAFreshSweep() {
		ShadowFixture world = driftWorld();
		ShadowCamera camera = sunAt(88.5, 0f);
		ShadowOcclusion occlusion = new ShadowOcclusion();
		occlusion.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		String before = occlusion.boundsForTest();

		// 9 blocks in X: inside the 16-block drift bound, but far enough to slide a grid bound on this layout.
		occlusion.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 9.0, 0.0, 0.0);
		assertNotEquals(before, occlusion.boundsForTest(), "the sideways move must have moved a grid bound");
		assertEquals(2L, occlusion.cacheRebuilds(), "a grid bound change rebuilds even inside the drift bound");

		ShadowOcclusion fresh = new ShadowOcclusion();
		fresh.usePureLookups();
		fresh.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 9.0, 0.0, 0.0);
		assertArrayEquals(fresh.litMask(), occlusion.litMask(), "the rebuild must answer exactly the fresh sweep");
	}

	@Test
	void aClippedBandRebuildsOnASunTurnAnUnclippedBandWouldAllow() {
		// A low sun whose near plane dips over ground: the mask is stamped, so the bound is half a mask bit, not 16 blocks.
		ShadowFixture world = new ShadowFixture(-14, 6, -8, 4, -3, 3);
		world.fill(ShadowFixture.air());
		for (int y = -8; y <= -2; y++) {
			for (int z = -3; z <= 3; z++) {
				for (int x = -14; x <= 6; x++) {
					world.put(x, y, z, ShadowFixture.layout(p -> true));
				}
			}
		}
		world.put(-8, 0, 0, ShadowFixture.layout(p -> true));
		world.wireColumns();
		double e = Math.toRadians(20.0);
		ShadowCamera base = world.camera(0.0, 0.0, 0.0, (float) Math.cos(e), (float) Math.sin(e), 0f, 0f, 140f);
		ShadowOcclusion occlusion = new ShadowOcclusion();
		occlusion.build(base, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		assertTrue(occlusion.active());
		assertTrue(occlusion.clipped(), "the low sun's band must be clipped for the tight bound to apply");

		// A 1.5-degree turn: well under the 16-block unclipped bound, but past half a mask bit of (u, v) drift across the
		// grid's corners (each bit is 2 * halfSpan / 64 = 6.1 blocks, so half a bit is about 3.05).
		double turned = Math.toRadians(21.5);
		occlusion.build(world.camera(0.0, 0.0, 0.0, (float) Math.cos(turned), (float) Math.sin(turned), 0f, 0f, 140f),
			true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		assertEquals(2L, occlusion.cacheRebuilds(), "a clipped band rebuilds on a drift an unclipped band would allow");
	}

	/** A detached or re-attached light must not keep the old world's storage in the cache key. */
	@Test
	void deactivateDropsTheCachedStorage() {
		ShadowFixture world = driftWorld();
		ShadowOcclusion occlusion = new ShadowOcclusion();
		occlusion.build(sunAt(60.0, 0f), true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		// cached() is the last build's hit flag; the key's validity is what holds the storage.
		assertNotNull(occlusion.cachedSectionsForTest(), "the build stored its key");
		assertEquals(world.storage(), occlusion.cachedSectionsForTest(), "the key holds the world's storage");

		occlusion.deactivate();
		assertNull(occlusion.cachedSectionsForTest(), "deactivate must drop the world's storage reference");
		assertFalse(occlusion.cached(), "and the hit");
	}

	@Test
	void eachSettingsTermAloneRebuildsOrDeactivates() {
		ShadowFixture world = driftWorld();
		float towardX = (float) Math.cos(Math.toRadians(45.0)), towardY = (float) Math.sin(Math.toRadians(45.0));
		java.util.Map<String, dev.mcms.shaders.pack.ConstValue> base = new java.util.HashMap<>();
		base.put("shadowDistance", dev.mcms.shaders.pack.ConstValue.parse("float", "64").orElseThrow());
		base.put("shadowIntervalSize", dev.mcms.shaders.pack.ConstValue.parse("float", "0").orElseThrow());

		ShadowOcclusion occlusion = new ShadowOcclusion();
		occlusion.build(cameraWith(base, towardX, towardY), true, world.storage(), 1, world.minSectionY,
			world.maxSectionY, 0.0, 0.0, 0.0);
		long rebuilds = occlusion.cacheRebuilds();

		// The shadow distance alone changes the mask's geometry, so it must rebuild.
		java.util.Map<String, dev.mcms.shaders.pack.ConstValue> distance = new java.util.HashMap<>(base);
		distance.put("shadowDistance", dev.mcms.shaders.pack.ConstValue.parse("float", "72").orElseThrow());
		occlusion.build(cameraWith(distance, towardX, towardY), true, world.storage(), 1, world.minSectionY,
			world.maxSectionY, 0.0, 0.0, 0.0);
		assertEquals(++rebuilds, occlusion.cacheRebuilds(), "the shadow distance alone rebuilds");

		// The interval size alone changes the band margin, so it must rebuild.
		java.util.Map<String, dev.mcms.shaders.pack.ConstValue> interval = new java.util.HashMap<>(base);
		interval.put("shadowIntervalSize", dev.mcms.shaders.pack.ConstValue.parse("float", "4").orElseThrow());
		occlusion.build(cameraWith(interval, towardX, towardY), true, world.storage(), 1, world.minSectionY,
			world.maxSectionY, 0.0, 0.0, 0.0);
		assertEquals(++rebuilds, occlusion.cacheRebuilds(), "the interval size alone rebuilds");

		// The Y bounds alone.
		occlusion.build(cameraWith(base, towardX, towardY), true, world.storage(), 1, world.minSectionY + 1,
			world.maxSectionY, 0.0, 0.0, 0.0);
		assertEquals(++rebuilds, occlusion.cacheRebuilds(), "the Y bounds alone rebuild");

		// The culling switch alone: a non-TRUE culling turns the cull off (the gate), and the cache with it.
		java.util.Map<String, dev.mcms.shaders.pack.ConstValue> props = new java.util.HashMap<>();
		props.put("shadowDistance", dev.mcms.shaders.pack.ConstValue.parse("float", "64").orElseThrow());
		ShadowCamera reversedCamera = new ShadowCamera();
		reversedCamera.configure(ShadowCamera.Settings.of(props, 0f, dev.mcms.shaders.pack.ShaderProperties.ShadowCulling.REVERSED));
		reversedCamera.update(0.0, 0.0, 0.0, towardX, towardY, 0f);
		occlusion.build(reversedCamera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		assertFalse(occlusion.active(), "shadow.culling reversed turns the cull off");
		assertFalse(occlusion.cached(), "and the cache with it");

		// The perspective switch alone: a shadowMapFov above 0 turns the cull off.
		java.util.Map<String, dev.mcms.shaders.pack.ConstValue> perspective = new java.util.HashMap<>(base);
		perspective.put("shadowMapFov", dev.mcms.shaders.pack.ConstValue.parse("float", "70").orElseThrow());
		occlusion.build(cameraWith(perspective, towardX, towardY), true, world.storage(), 1, world.minSectionY,
			world.maxSectionY, 0.0, 0.0, 0.0);
		assertFalse(occlusion.active(), "a perspective shadow camera turns the cull off");
	}

	/** A camera from one constants map (no snapping unless the map says so), with the given light direction. */
	private static ShadowCamera cameraWith(java.util.Map<String, dev.mcms.shaders.pack.ConstValue> constants,
			float towardX, float towardY) {
		ShadowCamera camera = new ShadowCamera();
		camera.configure(ShadowCamera.Settings.of(constants, 0f));
		camera.update(0.0, 0.0, 0.0, towardX, towardY, 0f);
		return camera;
	}

	// ---------------------------------------------------------------- verify mode	// ---------------------------------------------------------------- verify mode

	@Test
	void verifyModeFindsNoMismatchAcrossAMovingSun() {
		System.setProperty("mcms.shaders.shadowOcclusionCache", "verify");
		// A surface with solid rock below and a few towers as occluders, seen from above and from far enough that the
		// near-plane band lies in sky air (so the one-bit mask boundary case cannot arise): the sun rises slowly and the
		// camera drifts, so most frames hit the cache and a few (past the drift bounds) rebuild.
		ShadowFixture world = occluderWorld();
		world.wireColumns();
		ShadowOcclusion occlusion = new ShadowOcclusion();
		for (int frame = 0; frame < 80; frame++) {
			double elevation = Math.toRadians(26.0 + frame * 0.1);
			double camX = frame * 0.2;
			ShadowCamera camera = world.camera(camX, 64.0, 0.0, (float) Math.cos(elevation),
				(float) Math.sin(elevation), 0.03f, -40f, 96f);
			occlusion.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, camX, 64.0, 0.0);
			assertTrue(occlusion.active(), "frame " + frame + " must stay outside every transition window");
		}
		assertTrue(occlusion.cacheHits() > 0, "the walk must have hit the cache: " + occlusion.cacheHits());
		assertTrue(occlusion.cacheRebuilds() >= 2, "and rebuilt at least twice: " + occlusion.cacheRebuilds());
		assertFalse(occlusion.clipped(), "the band must be sky air, so no mask-boundary case can arise");
		assertEquals(0, occlusion.verifyMismatches(),
			"verify mode found a cell the cache falsely culled across a moving sun and camera");
	}

	/** A surface with solid rock below and three towers, so the sweep culls real cells and the band is sky air. */
	private static ShadowFixture occluderWorld() {
		ShadowFixture world = new ShadowFixture(-8, 8, -4, 4, -8, 8);
		world.fill(ShadowFixture.air());
		for (int y = -4; y <= -2; y++) {
			for (int z = -8; z <= 8; z++) {
				for (int x = -8; x <= 8; x++) {
					world.put(x, y, z, ShadowFixture.layout(p -> true));
				}
			}
		}
		for (int[] tower : new int[][] {{-3, -3}, {2, 4}, {5, -5}}) {
			world.put(tower[0], -1, tower[1], ShadowFixture.layout(p -> true));
			world.put(tower[0], 0, tower[1], ShadowFixture.layout(p -> true));
		}
		return world;
	}

	/**
	 * Finding 2's own case for verify mode: the same frame built twice, so the scratch sweep and the cached sweep see the
	 * very same grid, camera and near plane. Any difference can only come from the scratch sweep itself, and must be none.
	 * (The drifting cases live in {@link #verifyModeFindsNoMismatchAcrossAMovingSun}, whose world keeps its near-plane band
	 * in sky air where the one-bit mask-boundary caveat cannot arise.)
	 */
	@Test
	void aVerifyHitOfTheSameFrameFindsNothing() {
		System.setProperty("mcms.shaders.shadowOcclusionCache", "verify");
		// A clipped band (solid rock under open air, a 3-degree sun) with two towers behind it: a real band, real occluders.
		ShadowFixture world = rawYWorld(true);
		ShadowCamera camera = rawYSun();
		ShadowOcclusion occlusion = new ShadowOcclusion();
		occlusion.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		assertTrue(occlusion.clipped(), "the band must be clipped");

		occlusion.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		assertEquals(1L, occlusion.cacheHits(), "the same frame must hit the cache");
		assertEquals(0, occlusion.verifyMismatches(), "a fresh sweep of the same frame lights exactly the cached grid");
	}

	/** A throw inside a rebuild must leave the class safe on its own: no stale key, no hit for the next frame. */
	@Test
	void aThrowInsideARebuildLeavesTheCacheInvalid() {
		ShadowFixture world = driftWorld();
		ShadowOcclusion occlusion = new ShadowOcclusion();
		occlusion.build(sunAt(60.0, 0f), true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		assertNotNull(occlusion.cachedSectionsForTest(), "the first build stored its key");

		assertThrows(IllegalStateException.class, () -> occlusion.build(sunAt(60.0, 0f), true, new ThrowingStorage(),
			1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0));
		assertNull(occlusion.cachedSectionsForTest(), "the failed rebuild cleared the key before filling");
		assertFalse(occlusion.cached(), "and the next frame cannot hit it");
	}

	/** A storage whose consistent lookup always throws, as a broken Sodium state would. */
	private static final class ThrowingStorage
			implements net.caffeinemc.mods.sodium.client.render.chunk.storage.SectionStorage {
		@Override
		public RenderSection getConsistent(long key) {
			throw new IllegalStateException("the storage refused");
		}

		@Override
		public RenderSection getCurrent(long key) {
			throw new IllegalStateException("the storage refused");
		}

		@Override
		public boolean hasSectionConsistent(long key) {
			return false;
		}

		@Override
		public void queuePut(long key, RenderSection section) {
		}

		@Override
		public RenderSection queueRemove(long key) {
			return null;
		}

		@Override
		public void deleteAll() {
		}

		@Override
		public int size() {
			return 0;
		}

		@Override
		public void startSafeReadPhase() {
		}

		@Override
		public void endSafeReadPhase() {
		}

		@Override
		public String getDebugInfo() {
			return "throwing";
		}
	}

	@Test
	void aVerifyHitLeavesTheCachedGridUntouched() {
		System.setProperty("mcms.shaders.shadowOcclusionCache", "verify");
		ShadowFixture world = occluderWorld();
		world.wireColumns();
		ShadowCamera camera = world.camera(0.0, 64.0, 0.0, 0.42f, 0.9f, 0.03f, -40f, 96f);
		ShadowOcclusion occlusion = new ShadowOcclusion();
		occlusion.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 64.0, 0.0);

		byte[] state = occlusion.stateForTest().clone();
		long[] mask = occlusion.clippedMask().clone();
		boolean clipped = occlusion.clipped();
		int lit = occlusion.litCells();
		int culled = occlusion.culledCells();

		occlusion.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 64.0, 0.0);
		assertEquals(1L, occlusion.cacheHits(), "the second frame is a hit");
		assertArrayEquals(state, occlusion.stateForTest(), "the verify sweep clobbered the cached state");
		assertArrayEquals(mask, occlusion.clippedMask(), "the verify sweep clobbered the cached mask");
		assertEquals(clipped, occlusion.clipped(), "the verify sweep changed the clipped answer");
		assertEquals(lit, occlusion.litCells(), "the verify sweep changed the lit count");
		assertEquals(culled, occlusion.culledCells(), "the verify sweep changed the culled count");
	}

	@Test
	void verifyModeCountsAFalselyCulledCell() {
		System.setProperty("mcms.shaders.shadowOcclusionCache", "verify");
		ShadowFixture world = new ShadowFixture(-3, 3, -4, 4, -3, 3);
		world.fill(ShadowFixture.air());
		world.wireColumns();
		ShadowCamera camera = world.camera(0.0, 0.0, 0.0, 0.35f, 0.93f, 0f, 0f, 140f);
		ShadowOcclusion occlusion = new ShadowOcclusion();
		build(occlusion, world, camera, 1);
		assertTrue(occlusion.active());
		// Poison one cached cell that the fresh sweep lights, then let the next frame hit the cache.
		poisonOneLitCell(occlusion);
		occlusion.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		assertTrue(occlusion.cacheHits() >= 1L, "the poisoned grid must be served from the cache for the check to run");
		assertTrue(occlusion.verifyMismatches() > 0, "verify mode must count the falsely culled cell");
	}

	// ---------------------------------------------------------------- sectionVisibilityChanged

	@Test
	void sectionVisibilityChangedSeesOnlyVisibilityAndEmptiness() {
		ShadowFixture world = new ShadowFixture(0, 0, 0, 0, 0, 0);
		world.put(0, 0, 0, ShadowFixture.layout(p -> true));
		RenderSection section = world.section(0, 0, 0);
		BuiltSectionInfo same = world.infoOf(0, 0, 0);

		assertFalse(ShadowOcclusion.sectionVisibilityChanged(section, same),
			"the same visibility data and emptiness is not a graph change");
		assertTrue(ShadowOcclusion.sectionVisibilityChanged(section, null), "a cleared info changes the graph");
		assertTrue(ShadowOcclusion.sectionVisibilityChanged(section, ShadowFixture.air().info()),
			"a change of emptiness (invisible) changes the graph");

		ShadowFixture other = new ShadowFixture(0, 0, 0, 0, 0, 0);
		other.put(0, 0, 0, ShadowFixture.layout(p -> (p >> 8 & 15) == 0));
		BuiltSectionInfo changedData = other.infoOf(0, 0, 0);
		assertTrue(ShadowOcclusion.sectionVisibilityChanged(world.section(0, 0, 0), changedData),
			"a change of visibility data changes the graph");

		world.putUnbuilt(0, 0, 0);
		assertTrue(ShadowOcclusion.sectionVisibilityChanged(world.section(0, 0, 0), same), "an unbuilt section changes");

		// Emptiness alone: both sections carry [0L], but the buried zero-quad one has no render pass (invisible) while a solid
		// section with a render pass is visible.
		ShadowFixture buried = new ShadowFixture(0, 0, 0, 0, 0, 0);
		buried.put(0, 0, 0, ShadowFixture.buriedZeroQuad());
		ShadowFixture solid = new ShadowFixture(0, 0, 0, 0, 0, 0);
		solid.put(0, 0, 0, ShadowFixture.layout(p -> true));
		assertTrue(buried.section(0, 0, 0).isInvisible(), "the buried zero-quad section is invisible");
		assertFalse(solid.section(0, 0, 0).isInvisible(), "the solid section is visible");
		assertArrayEquals(new long[] {0L}, solid.infoOf(0, 0, 0).visibilityData, "both carry the same [0L] encoding");
		assertTrue(ShadowOcclusion.sectionVisibilityChanged(buried.section(0, 0, 0), solid.infoOf(0, 0, 0)),
			"emptiness alone (invisible to visible, same visibility data) changes the graph");
	}

	// ---------------------------------------------------------------- helpers

	private static void build(ShadowOcclusion occlusion, ShadowFixture world, ShadowCamera camera, int graphVersion) {
		occlusion.build(camera, true, world.storage(), graphVersion, world.minSectionY, world.maxSectionY, 0.0, 0.0,
			0.0);
	}

	/** The build with the camera's own Y as the raw position's Y (the drift tests move along the light, which has one). */
	private static void buildAt(ShadowOcclusion occlusion, ShadowFixture world, ShadowCamera camera, int graphVersion,
			double camX, double camY) {
		occlusion.build(camera, true, world.storage(), graphVersion, world.minSectionY, world.maxSectionY, camX, camY,
			0.0);
	}

	/** Sets one lit cell's stored state to zero through the test's own view of the array (a deliberate false cull). */
	private static void poisonOneLitCell(ShadowOcclusion occlusion) {
		byte[] state = occlusion.stateForTest();
		for (int i = 0; i < state.length; i++) {
			if ((state[i] & 0x3F) != 0) {
				state[i] = 0;
				return;
			}
		}
	}
}
