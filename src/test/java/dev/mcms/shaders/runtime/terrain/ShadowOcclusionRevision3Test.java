// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.terrain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import dev.mcms.shaders.runtime.shadow.ShadowCamera;

/**
 * ADR 0011 Revision 3: the mask margin and stamp window of a kept build, its clamp, and the grid-bounded graph version.
 *
 * <p>Every case is a pair: the same scene with Revision 3's values must log no verify mismatch, and with Revision 2's it must
 * log at least one. The scene is deterministic (fixed worlds, fixed sun angles), and each test runs it twice, so a change
 * that only makes the first half pass shows up here rather than in the flight.
 */
class ShadowOcclusionRevision3Test {

	@AfterEach
	void restore() {
		System.clearProperty("mcms.shaders.shadowOcclusionCache");
	}

	// ---------------------------------------------------------------- path 1: the mask margin

	/**
	 * Path 1, translation: a clipped band and a slowly rising sun with the camera translating sub-bit steps. The quantized
	 * gap between a section and a stamped footprint shrinks by one between the build and a hit.
	 *
	 * <p>Which assert fails for which bug: with Revision 2's one-bit margin the scene logs mismatches (the "Revision 2 must
	 * fail" assert); with Revision 3's three bits it logs none (the "Revision 3 must pass" assert).
	 */
	@Test
	void aSubBitTranslationIsCoveredByThreeBitsAndNotByOne() {
		assertEquals(0, movingSunMismatches(0, 0.3, 0.1, 40),
			"Revision 3's three bits must cover a sub-bit translation");
		assertTrue(movingSunMismatches(1, 0.3, 0.1, 40) >= 1,
			"Revision 2's one-bit margin must miss it");
	}

	/**
	 * Path 1, a rotating light frame, at world level: a standing camera under a rising sun whose frame turns a sub-bit
	 * amount a frame. Three bits log no mismatch and one bit logs several.
	 *
	 * <p>This proves one bit is not enough. The two-bit case is pinned at the mask helpers by {@link
	 * #aGapShrinksByTwoBitsAsAnOppositeEndMoves}; no world-level scene searched for this test logged a mismatch at two
	 * bits.
	 *
	 * <p>Which assert fails for which bug: the margin-one line fails if one bit were treated as enough.
	 */
	@Test
	void aRotatingLightFrameIsNotCoveredByOneBit() {
		assertEquals(0, rotationMismatches(3), "three bits cover a rotating light frame");
		// The scene logs 13 mismatches at one bit (the searched count) and none at two: two is a weaker claim than the
		// decision makes, so this pair proves one bit is too few without claiming two.
		assertTrue(rotationMismatches(1) >= 1, "one bit must miss a rotating light frame (measured 13 mismatches)");
	}

	// ---------------------------------------------------------------- path 2: the stamp window

	/**
	 * Path 2: a non-clean band section wholly outside the plain window but within 16 blocks, on each of the four sides, is
	 * stamped by a kept build, so a drift inside the unclipped bound brings it inside and no cell behind it is culled.
	 *
	 * <p>Which assert fails for which bug: with Revision 2's plain window nothing is stamped out there, so the drift lights
	 * cells behind it and verify logs a mismatch (the "Revision 2 must fail" assert); with Revision 3 the stamp reaches out
	 * and there is none.
	 */
	@Test
	void aBandSectionOutsideTheWindowIsStampedWithinSixteenBlocks() {
		for (int side = 0; side < 4; side++) {
			assertEquals(0, outsideWindowMismatches(side, false), "Revision 3 stamps the " + side + " side");
			assertTrue(outsideWindowMismatches(side, true) >= 1, "Revision 2's window misses the " + side + " side");
		}
	}

	/**
	 * The lemma behind three bits, at the mask helpers alone (ADR 0011 Revision 3, condition 6), with the values a real
	 * build has: {@code halfSpan = 194} (a bit is 6.0625 blocks: the default {@code shadowDistance} 160 plus the band's
	 * margin and 16, halved and divided by 64 bits), a section's footprint half-width of 13.86 blocks (the largest support a
	 * 16-block box has), and one affine light-space drift over the grid box. The footprints keep their half-widths; the
	 * drift moves one footprint's end up and the other's end down, which is what a rotation does.
	 *
	 * <p>Values: the drift is {@code 0.0008 * z} blocks, so over the grid's {@code ±160}-block half extent its exact bound is
	 * 0.128 blocks, far under half a bit (3.03) and the 2-block near-plane slack; at the two section centres 128 blocks
	 * downstream and upstream of the camera along the light it reads {@code +0.1024} and {@code -0.1024}, so the footprint
	 * end on one side moves up and the end on the other moves down. B's upper end starts at {@code -6.1} (bit 30, just
	 * inside that bit's upper edge {@code -6.0625}); S's lower end starts at {@code 6.1} (bit 33, just above that bit's
	 * lower edge {@code 6.0625}). The ends are three bits apart.
	 *
	 * <p>Which assert fails for which bug: with {@link ShadowOcclusion#MASK_QUERY_MARGIN} at two, "the constant must catch"
	 * fails (two bits would have to see a three-bit gap at the build frame); at one it fails as well.
	 */
	@Test
	void aGapShrinksByTwoBitsAsAnOppositeEndMoves() {
		float halfSpan = 194f;
		float half = 13.86f;
		double bit = 2.0 * halfSpan / ShadowOcclusion.MASK_SIZE;
		assertEquals(6.0625, bit, 1e-9);

		// One affine drift over the grid box: the light-space frame turns slightly, so its shift varies with z.
		double a = 0.0, b = 0.0, c = 0.0008, d = 0.0;
		double gx = 0, gy = 0, gz = 0, hx = 160, hy = 160, hz = 160;
		double drift = ShadowOcclusion.cornerDrift(a, b, c, d, gx, gy, gz, hx, hy, hz);
		assertTrue(drift <= 0.5 * bit, "the drift bound must be under half a bit: " + drift);
		assertTrue(drift <= ShadowOcclusion.CACHE_SLACK, "and under the near-plane slack: " + drift);

		// Two section centres on opposite sides of the camera along the light: the drift has opposite signs.
		double shiftDownstream = c * 128.0 + d;   // 128 blocks along the light
		double shiftUpstream = c * -128.0 + d;    // 128 blocks against it
		assertTrue(shiftDownstream > 0 && shiftUpstream < 0, "the two ends move in opposite directions");
		assertTrue(Math.abs(shiftDownstream) < 0.5 * bit && Math.abs(shiftUpstream) < 0.5 * bit,
			"each end moves under half a bit");

		// The build frame: B's upper end in bit 30, S's lower end in bit 33.
		float upperB = -6.1f;
		float lowerS = 6.1f;
		float bCenter = upperB - half, sCenter = lowerS + half;
		int bitB = ShadowOcclusion.bit(upperB, halfSpan);
		int bitS = ShadowOcclusion.bit(lowerS, halfSpan);
		assertEquals(30, bitB, "B's upper end is in bit 30");
		assertEquals(33, bitS, "S's lower end is in bit 33");
		assertEquals(3, bitS - bitB, "the ends are three bits apart at the build frame");

		long[] mask = new long[ShadowOcclusion.MASK_SIZE];
		ShadowOcclusion.stampBits(mask, halfSpan, bCenter, half, 0f, 1f);
		assertFalse(ShadowOcclusion.overlapsBits(mask, halfSpan, sCenter, half, 0f, 1f,
			ShadowOcclusion.MASK_QUERY_MARGIN - 1), "one bit under the constant must miss the three-bit gap");
		assertTrue(ShadowOcclusion.overlapsBits(mask, halfSpan, sCenter, half, 0f, 1f,
			ShadowOcclusion.MASK_QUERY_MARGIN), "the constant must catch the three-bit gap (two would miss it)");

		// The drifted frame: each end crosses one bit, the two of them closing the gap by two.
		float upperNext = upperB + (float) shiftDownstream;
		float lowerNext = lowerS + (float) shiftUpstream;
		assertEquals(31, ShadowOcclusion.bit(upperNext, halfSpan), "B's upper end crossed up one bit");
		assertEquals(32, ShadowOcclusion.bit(lowerNext, halfSpan), "S's lower end crossed down one bit");
		assertEquals(1, ShadowOcclusion.bit(lowerNext, halfSpan) - ShadowOcclusion.bit(upperNext, halfSpan),
			"the gap shrank by exactly two bits");

		// A fresh sweep re-stamps B at the drifted frame and needs only one bit of margin.
		long[] fresh = new long[ShadowOcclusion.MASK_SIZE];
		ShadowOcclusion.stampBits(fresh, halfSpan, bCenter + (float) shiftDownstream, half, 0f, 1f);
		assertTrue(ShadowOcclusion.overlapsBits(fresh, halfSpan, sCenter + (float) shiftUpstream, half, 0f, 1f, 1),
			"one bit suffices once B is stamped at the drifted frame");
	}

	/**
	 * The companion: a pure translation moves every end by the same shift and leaves the half-widths unchanged, so it can
	 * close the quantized gap by at most one bit. That is the "one bit plus a shrink of up to two" half of {@link
	 * ShadowOcclusion#MASK_QUERY_MARGIN}'s comment: a translation needs one bit, a rotation two more than that.
	 *
	 * <p>Values: same {@code halfSpan = 320} (a bit is 10 blocks). B's upper end is {@code -35.0} (bit 28) and S's lower end
	 * {@code -30.0} (bit 29): a one-bit gap, which a no-margin query misses and a one-bit query finds. Both centres then
	 * shift by 6 blocks: B's end goes to {@code -29.0} (bit 29, one up) and S's to {@code -24.0} (bit 29, unchanged), so the
	 * gap closes to zero, by one bit and not two.
	 *
	 * <p>Which assert fails for which bug: a translation that closed the gap by two (the rotation's behaviour) would fail
	 * the last "gap shrank by one" assert.
	 */
	@Test
	void aTranslationMovesTheGapByAtMostOneBit() {
		float halfSpan = 320f;
		float half = 20f;
		float bCenter = -55f, sCenter = -10f;  // upper end -35.0 (bit 28), lower end -30.0 (bit 29)
		assertEquals(28, ShadowOcclusion.bit(bCenter + half, halfSpan), "B's upper end is in bit 28");
		assertEquals(29, ShadowOcclusion.bit(sCenter - half, halfSpan), "S's lower end is in bit 29");
		long[] mask = new long[ShadowOcclusion.MASK_SIZE];
		ShadowOcclusion.stampBits(mask, halfSpan, bCenter, half, 0f, 1f);
		assertFalse(ShadowOcclusion.overlapsBits(mask, halfSpan, sCenter, half, 0f, 1f, 0),
			"no margin misses the one-bit gap at the build frame");
		assertTrue(ShadowOcclusion.overlapsBits(mask, halfSpan, sCenter, half, 0f, 1f, 1),
			"one bit covers the one-bit gap at the build frame");

		// A pure translation: the same shift for every end, the half-widths unchanged.
		float shift = 6f;
		assertEquals(29, ShadowOcclusion.bit(bCenter + shift + half, halfSpan), "B's end crossed one bit up");
		assertEquals(29, ShadowOcclusion.bit(sCenter + shift - half, halfSpan), "S's end stayed in its bit");
		assertEquals(1, ShadowOcclusion.bit(sCenter - half, halfSpan) - ShadowOcclusion.bit(bCenter + half, halfSpan),
			"the ends were one bit apart at the build frame");
		assertEquals(0, ShadowOcclusion.bit(sCenter + shift - half, halfSpan)
			- ShadowOcclusion.bit(bCenter + shift + half, halfSpan), "a translation shrank the gap by one, not two");
	}

	/** The clamp, on all four sides: a footprint wholly past an edge still sets that edge's bits (without it, none). */
	@Test
	void aFootprintPastTheMaskEdgeSetsTheEdgeBit() {
		float halfSpan = 100f;
		int middle = ShadowOcclusion.MASK_SIZE / 2;
		// +u: wholly past bit 63.
		long[] plusU = new long[ShadowOcclusion.MASK_SIZE];
		ShadowOcclusion.stampBits(plusU, halfSpan, halfSpan * 3f, 1f, 0f, 1f);
		assertTrue((plusU[middle] & (1L << 63)) != 0L, "+u past the edge clamps to bit 63");
		// −u: wholly below bit 0.
		long[] minusU = new long[ShadowOcclusion.MASK_SIZE];
		ShadowOcclusion.stampBits(minusU, halfSpan, -halfSpan * 3f, 1f, 0f, 1f);
		assertTrue((minusU[middle] & 1L) != 0L, "−u past the edge clamps to bit 0");
		// +v: wholly past the top row.
		long[] plusV = new long[ShadowOcclusion.MASK_SIZE];
		ShadowOcclusion.stampBits(plusV, halfSpan, 0f, 1f, halfSpan * 3f, 1f);
		assertTrue(plusV[ShadowOcclusion.MASK_SIZE - 1] != 0L, "+v past the edge clamps to the top row");
		// −v: wholly below the bottom row.
		long[] minusV = new long[ShadowOcclusion.MASK_SIZE];
		ShadowOcclusion.stampBits(minusV, halfSpan, 0f, 1f, -halfSpan * 3f, 1f);
		assertTrue(minusV[0] != 0L, "−v past the edge clamps to the bottom row");
	}

	// ---------------------------------------------------------------- random

	/**
	 * Random grids and small drifts inside bounds 4 and 5. Each round has one base light (low elevations, so the band
	 * clips) and one base camera; every frame adds a drift of at most 1.9 blocks of translation and 0.08 degrees of sun, so
	 * consecutive frames really hit the cache and verify really runs.
	 *
	 * <p>Which assert fails for which bug: with Revision 2's mask values (one bit, plain window) the rounds log mismatches
	 * (asserted: the "Revision 2 must fail" lines); a scene that never hits would fail the per-round hit count, and a scene
	 * that never clips would fail the clipped-round count.
	 */
	@Test
	void randomDriftsInsideTheBoundsLogNoMismatch() {
		assertEquals(0, randomMismatches(false, 40), "Revision 3 must log no mismatch over 40 rounds");
		assertTrue(randomMismatches(true, 40) >= 1, "Revision 2's values must log mismatches");
	}

	private static int randomMismatches(boolean revision2, int rounds) {
		System.setProperty("mcms.shaders.shadowOcclusionCache", "verify");
		Random random = new Random(0x5EED_0011L);
		int mismatchedRounds = 0;
		int clippedRounds = 0;
		for (int round = 0; round < rounds; round++) {
			ShadowFixture world = randomWorld(random);
			// One base light and camera a round: low elevation so the band clips, a short distance so it reaches ground.
			double baseElevation = 2.0 + random.nextDouble() * 9.0;
			double baseAzimuth = random.nextDouble() * 360.0;
			float distance = 40f + random.nextFloat() * 40f;
			double baseCamX = random.nextDouble() * 16 - 8, baseCamY = random.nextDouble() * 8;
			double baseCamZ = random.nextDouble() * 16 - 8;
			ShadowOcclusion occlusion = new ShadowOcclusion();
			if (revision2) {
				occlusion.useRevision2Mask();
			}
			int hits = 0;
			for (int frame = 0; frame < 6; frame++) {
				double elevation = baseElevation + frame * 0.03;
				double azimuth = baseAzimuth + frame * 0.05;
				double camX = baseCamX + frame * 0.3, camY = baseCamY + frame * 0.2, camZ = baseCamZ + frame * 0.1;
				ShadowCamera camera = cameraAtTilted(world, elevation, azimuth, camX, camY, camZ, distance, -20.0);
				occlusion.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, camX, camY,
					camZ);
				if (occlusion.cached()) {
					hits++;
				}
				if (occlusion.clipped()) {
					clippedRounds++;
				}
			}
			if (revision2) {
				if (occlusion.verifyMismatches() > 0) {
					mismatchedRounds++;
				}
			} else {
				assertTrue(hits >= 2, "round " + round + " must hit the cache: " + hits);
				assertEquals(0, occlusion.verifyMismatches(), "round " + round + " logged a mismatch");
			}
		}
		if (revision2) {
			return mismatchedRounds;
		}
		assertTrue(clippedRounds > 0, "some rounds must have a clipped band");
		return 0;
	}

	/** A camera whose light is at the given elevation and azimuth on a tilted path, at a world position. */
	private static ShadowCamera cameraAtTilted(ShadowFixture world, double elevation, double azimuth, double camX,
			double camY, double camZ, float distance, double tilt) {
		double phi = Math.toRadians(tilt);
		double e = Math.toRadians(elevation), a = Math.toRadians(azimuth);
		return world.camera(camX, camY, camZ, (float) (Math.cos(e) * Math.cos(a)),
			(float) (Math.cos(phi) * Math.sin(e)), (float) (-Math.sin(phi) * Math.sin(e)), (float) tilt, distance);
	}

	// ---------------------------------------------------------------- the mask state

	/** A kept build's mask state is three bits and the 17-block window; the uncached sweep's is one bit and no window. */
	@Test
	void theMaskStateDependsOnWhetherTheCacheRuns() {
		ShadowFixture world = surfaceWorld();
		ShadowCamera camera = sun(world, 30.0, 20.0, 0.0);
		ShadowOcclusion kept = new ShadowOcclusion();
		kept.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		assertEquals(3, kept.queryMarginForTest(), "a kept build queries with three bits");
		assertEquals(17f, kept.stampWindowForTest(), "a kept build stamps 17 blocks past the plain window");

		System.setProperty("mcms.shaders.shadowOcclusionCache", "false");
		ShadowOcclusion uncached = new ShadowOcclusion();
		uncached.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		assertEquals(1, uncached.queryMarginForTest(), "the uncached sweep queries with one bit");
		assertEquals(0f, uncached.stampWindowForTest(), "and stamps nothing past the plain window");


	}

	/**
	 * The window's size, at the stamp test alone: a footprint whose centre is {@code halfSpan + 12} away (12 blocks outside
	 * the plain window) is reached by a 17-block window and missed by a 1-block one.
	 *
	 * <p>Which assert fails for which bug: with the kept build's window at 1 block instead of 17, the "must reach" assert
	 * fails; with it at the plain window (0), both the 12- and the 17-block cases fail.
	 */
	@Test
	void theStampWindowReachesTheDriftBound() {
		float halfSpan = 194f;
		// A footprint of half-width 13.86 whose centre is 12 blocks outside the plain window on +u.
		float center = halfSpan + 12f + 13.86f;
		assertTrue(ShadowOcclusion.reachesStampWindow(center, 13.86f, 0f, 1f, halfSpan, 17f),
			"a 17-block window must reach a footprint 12 blocks out");
		assertFalse(ShadowOcclusion.reachesStampWindow(center, 13.86f, 0f, 1f, halfSpan, 1f),
			"a 1-block window must miss a footprint 12 blocks out");
		// Exactly at the edge counts (the test is inclusive): a footprint whose nearest end is 17 blocks out.
		float edge = halfSpan + 17f + 13.86f;
		assertTrue(ShadowOcclusion.reachesStampWindow(edge, 13.86f, 0f, 1f, halfSpan, 17f), "the edge is inclusive");
		assertFalse(ShadowOcclusion.reachesStampWindow(edge + 0.5f, 13.86f, 0f, 1f, halfSpan, 17f),
			"one block past the edge is out");
		// v is tested the same way, and the two axes must both be reached.
		float vCentre = halfSpan + 12f + 13.86f;
		assertFalse(ShadowOcclusion.reachesStampWindow(0f, 1f, vCentre, 13.86f, halfSpan, 1f),
			"a 1-block window must miss the same distance on v");
		assertFalse(ShadowOcclusion.reachesStampWindow(-(halfSpan + 12f + 13.86f), 13.86f, 0f, 1f, halfSpan, 1f),
			"and on −u");
	}

	// ---------------------------------------------------------------- the retained handle and the log baselines

	/**
	 * Finding 1: the build's graph handle must not outlive the build. {@link ShadowOcclusion#graphForTest()} is the one
	 * field that holds it; after a kept build with handle A, a gate-off build (as the Nether and End take every frame) and
	 * {@code deactivate()}, it must be null, so A's section manager and level cannot be kept alive through it.
	 *
	 * <p>Which assert fails for which bug: a retained handle field (the deleted {@code version}) fails the gate-off and
	 * deactivate asserts. This test checks the one field the build stores the handle in, not every field of the class.
	 */
	@Test
	void aGateOffBuildHoldsNoGraphHandle() {
		ShadowFixture world = solidFloorWorld();
		TestGraphVersion graph = new TestGraphVersion();
		ShadowOcclusion occlusion = new ShadowOcclusion();
		build(occlusion, world, sun(world, 40.0, 20.0, 0.0), graph, 0.0);
		// The handle overload clears the reference in its finally, so nothing outlives the build that read it.
		assertNull(occlusion.graphForTest(), "the handle is dropped when the build returns");

		// A gate-off build (a horizon sun) and deactivate hold nothing either.
		build(occlusion, world, sun(world, 0.5, 20.0, 0.0), graph, 0.0);
		assertNull(occlusion.graphForTest(), "a gate-off build drops the handle");
		occlusion.deactivate();
		assertNull(occlusion.graphForTest(), "deactivate drops the handle");
	}

	/**
	 * A new graph handle restarts its counters at zero, so the log's interval must read zero for it, not a negative
	 * increment. {@link ShadowOcclusion#intervalDelta} is the arithmetic the log uses.
	 */
	@Test
	void aNewHandlesLowerCountersMoveTheBaselineAndLogNoNegative() {
		assertEquals(3, ShadowOcclusion.intervalDelta(8, 5), "a normal interval reports its increment");
		assertEquals(0, ShadowOcclusion.intervalDelta(0, 5), "a restarted counter reports zero, not −5");
		assertEquals(0, ShadowOcclusion.intervalDelta(2, 9), "any lower reading reports zero");
	}

	// ---------------------------------------------------------------- the graph version

	@Test
	void aMutationOutsideTheRegisteredBoxKeepsTheHit() {
		ShadowFixture world = solidFloorWorld();
		TestGraphVersion graph = new TestGraphVersion();
		ShadowOcclusion occlusion = new ShadowOcclusion();
		build(occlusion, world, sun(world, 40.0, 20.0, 0.0), graph, 0.0);
		assertTrue(occlusion.active());
		assertFalse(graph.box().equals("empty"), "the kept build must register its grid as the box: " + graph.box());

		build(occlusion, world, sun(world, 40.0, 20.0, 0.0), graph, 0.0);
		assertEquals(1L, occlusion.cacheHits(), "the same frame is a hit");

		// A section added, removed and changed far outside the grid: the hit stands, and verify sees nothing.
		System.setProperty("mcms.shaders.shadowOcclusionCache", "verify");
		graph.mutation(world.minSectionX - 40, 0, 0);
		graph.mutation(world.minSectionX - 41, 0, 0);
		graph.mutation(world.minSectionX - 42, 0, 0);
		build(occlusion, world, sun(world, 40.0, 20.0, 0.0), graph, 0.0);
		assertEquals(2L, occlusion.cacheHits(), "out-of-box mutations must not rebuild");
		assertEquals(0, occlusion.verifyMismatches());
	}

	@Test
	void aMutationInsideTheRegisteredBoxForcesARebuild() {
		ShadowFixture world = solidFloorWorld();
		TestGraphVersion graph = new TestGraphVersion();
		ShadowOcclusion occlusion = new ShadowOcclusion();
		build(occlusion, world, sun(world, 40.0, 20.0, 0.0), graph, 0.0);
		build(occlusion, world, sun(world, 40.0, 20.0, 0.0), graph, 0.0);
		assertEquals(1L, occlusion.cacheHits());

		// A visibility change in another y of a swept column (the grid's own x and z, its top y).
		graph.mutation(0, world.maxSectionY, 0);
		build(occlusion, world, sun(world, 40.0, 20.0, 0.0), graph, 0.0);
		assertEquals(1L, occlusion.cacheHits(), "an in-box change must rebuild, not hit");

		// destroy is always in box.
		graph.destroyed();
		build(occlusion, world, sun(world, 40.0, 20.0, 0.0), graph, 0.0);
		assertEquals(1L, occlusion.cacheHits(), "destroy forces a rebuild");
	}

	/**
	 * The key comes from the count registration returns, not one read before it. This handle's count moves from 5 to 9
	 * during registration (as a mutation landing between the read and the registration would), and {@code graphVersion()}
	 * then reads 9. A key snapshotted from the pre-registration read (5) would miss every following frame; one taken from
	 * the registration's 9 hits.
	 */
	@Test
	void theKeyComesFromTheRegistrationCount() {
		ShadowFixture world = solidFloorWorld();
		ShadowSectionGraphVersion odd = new ShadowSectionGraphVersion() {
			private int count = 5;

			@Override
			public int mcmsMetal$graphVersion() {
				return this.count;
			}

			@Override
			public int mcmsMetal$registerBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
				this.count = 9;
				return this.count;
			}

			@Override
			public int mcmsMetal$outOfBoxIncrements() {
				return 0;
			}
		};
		ShadowOcclusion occlusion = new ShadowOcclusion();
		occlusion.build(sun(world, 40.0, 20.0, 0.0), true, world.storage(), odd, world.minSectionY, world.maxSectionY,
			0.0, 0.0, 0.0);
		occlusion.build(sun(world, 40.0, 20.0, 0.0), true, world.storage(), odd, world.minSectionY, world.maxSectionY,
			0.0, 0.0, 0.0);
		assertEquals(1L, occlusion.cacheHits(), "the key must be the registration's 9, not the pre-registration 5");
	}

	@Test
	void registeringANewBoxCausesNoExtraRebuild() {
		ShadowFixture world = solidFloorWorld();
		TestGraphVersion graph = new TestGraphVersion();
		ShadowOcclusion occlusion = new ShadowOcclusion();
		build(occlusion, world, sun(world, 40.0, 20.0, 0.0), graph, 0.0);
		// A rebuild (the graph moved), which registers the box and snapshots the count it returns.
		graph.mutation(0, 0, 0);
		build(occlusion, world, sun(world, 40.0, 20.0, 0.0), graph, 0.0);
		assertEquals(2L, occlusion.cacheRebuilds(), "the in-box change rebuilt once");

		// The next frame registers the same box again and must hit: registration does not increment.
		build(occlusion, world, sun(world, 40.0, 20.0, 0.0), graph, 0.0);
		assertEquals(1L, occlusion.cacheHits(), "registering a box must not force another rebuild");
	}

	// ---------------------------------------------------------------- scenes

	/** A slowly rising sun with the camera translating {@code camStep} a frame, seeded, run twice for margin 3 and 1. */
	private static int movingSunMismatches(int margin, double camStep, double elevationStep, int frames) {
		System.setProperty("mcms.shaders.shadowOcclusionCache", "verify");
		ShadowFixture world = surfaceWorld();
		ShadowOcclusion occlusion = new ShadowOcclusion();
		if (margin != ShadowOcclusion.MASK_QUERY_MARGIN) {
			occlusion.useQueryMargin(margin);
		}
		for (int frame = 0; frame < frames; frame++) {
			double x = frame * camStep;
			ShadowCamera camera = cameraAt(world, 24.0 + frame * elevationStep, 30.0, x, 0.0);
			occlusion.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, x, 0.0, 0.0);
		}
		return occlusion.verifyMismatches();
	}

	/**
	 * The rotation scene: a standing camera at a short sun distance (so the near plane tilts through the surface) and a
	 * rising sun at 0.3 degrees a frame for 60 frames, which turns the light-space frame by 17.6 degrees in all and moves
	 * the two ends of a footprint across bit boundaries in opposite directions.
	 */
	private static int rotationMismatches(int margin) {
		System.setProperty("mcms.shaders.shadowOcclusionCache", "verify");
		ShadowFixture world = rotationWorld();
		ShadowOcclusion occlusion = new ShadowOcclusion();
		if (margin != ShadowOcclusion.MASK_QUERY_MARGIN) {
			occlusion.useQueryMargin(margin);
		}
		for (int frame = 0; frame < 60; frame++) {
			double elevation = Math.toRadians(8.0 + frame * 0.3), azimuth = Math.toRadians(135.0);
			ShadowCamera camera = world.camera(0.0, 0.0, 0.0, (float) (Math.cos(elevation) * Math.cos(azimuth)),
				(float) Math.sin(elevation), (float) (Math.cos(elevation) * Math.sin(azimuth)), -40f, 60f);
			occlusion.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		}
		return occlusion.verifyMismatches();
	}

	/** The rotation scene's world: rock below, open air above, at the 60-block sun distance its near plane tilts through. */
	private static ShadowFixture rotationWorld() {
		ShadowFixture world = new ShadowFixture(-14, 6, -8, 4, -3, 3);
		world.fill(ShadowFixture.layout(p -> true));
		for (int y = 0; y <= 4; y++) {
			for (int z = -3; z <= 3; z++) {
				for (int x = -14; x <= 6; x++) {
					world.put(x, y, z, ShadowFixture.air());
				}
			}
		}
		world.wireColumns();
		return world;
	}

	/**
	 * Path 2: a band section wholly outside the plain window but within 16 blocks, on one side. A flat world with a short
	 * 60-block sun distance and the sun at 6 degrees, on a tilted path so Z stays active, drops the near plane through the
	 * surface and puts solid surface runs out at the mask's edge; a 0.02-degree rise per frame drifts the frame a few blocks
	 * in. Sides 0 and 1 vary u (the light's X axis, by the azimuth) and sides 2 and 3 vary v (the light's Y axis, by the tilt).
	 *
	 * <p>Which assert fails for which bug: with Revision 2's plain window such a run is never stamped, the drift brings it
	 * inside, and the cells behind it that the cached grid culled are lit fresh (mismatches, measured 1 to 4 a side);
	 * Revision 3's window reaches out to it, so none. Without the clamp the run past bit 63 would set no bit at all and the
	 * Revision 3 half would fail too.
	 *
	 * @param side 0 = −u, 1 = +u, 2 = −v, 3 = +v
	 * @param revision2 true for Revision 2's plain window (the negative control)
	 */
	private static int outsideWindowMismatches(int side, boolean revision2) {
		return outsideWindowMismatches(side, revision2, 17f);
	}

	private static int outsideWindowMismatches(int side, boolean revision2, float window) {
		System.setProperty("mcms.shaders.shadowOcclusionCache", "verify");
		ShadowFixture world = new ShadowFixture(-30, 30, -8, 6, -30, 30);
		world.fill(ShadowFixture.layout(p -> true));
		for (int y = 0; y <= 6; y++) {
			for (int z = -30; z <= 30; z++) {
				for (int x = -30; x <= 30; x++) {
					world.put(x, y, z, ShadowFixture.air());
				}
			}
		}
		world.wireColumns();
		double azimuth = switch (side) {
			case 0 -> 180.0;
			case 1 -> 0.0;
			default -> 45.0;
		};
		double tilt = switch (side) {
			case 2 -> 10.0;
			case 3 -> -10.0;
			default -> -40.0;
		};
		double phi = Math.toRadians(tilt);
		ShadowOcclusion occlusion = new ShadowOcclusion();
		if (revision2) {
			occlusion.useRevision2Mask();
		}
		occlusion.useStampWindow(window);
		for (int frame = 0; frame < 4; frame++) {
			double e = Math.toRadians(6.0 + frame * 0.02), a = Math.toRadians(azimuth);
			// FrameUniforms' tilted sun, toward the light: (cos a cos e, cos p sin e, -sin p sin e).
			ShadowCamera camera = world.camera(0.0, 0.0, 0.0, (float) (Math.cos(e) * Math.cos(a)),
				(float) (Math.cos(phi) * Math.sin(e)), (float) (-Math.sin(phi) * Math.sin(e)), (float) tilt, 60f);
			occlusion.build(camera, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		}
		return occlusion.verifyMismatches();
	}

	// ---------------------------------------------------------------- worlds and cameras

	/** Air over solid rock, wide and tall enough that the grid stays put under the scenes' small moves. */
	private static ShadowFixture surfaceWorld() {
		ShadowFixture world = new ShadowFixture(-14, 6, -8, 4, -3, 3);
		world.fill(ShadowFixture.layout(p -> true));
		for (int y = 0; y <= 4; y++) {
			for (int z = -3; z <= 3; z++) {
				for (int x = -14; x <= 6; x++) {
					world.put(x, y, z, ShadowFixture.air());
				}
			}
		}
		world.wireColumns();
		return world;
	}

	private static ShadowFixture solidFloorWorld() {
		ShadowFixture world = new ShadowFixture(-6, 6, -4, 4, -6, 6);
		world.fill(ShadowFixture.layout(p -> true));
		for (int y = 0; y <= 4; y++) {
			for (int z = -6; z <= 6; z++) {
				for (int x = -6; x <= 6; x++) {
					world.put(x, y, z, ShadowFixture.air());
				}
			}
		}
		world.wireColumns();
		return world;
	}

	private static ShadowFixture randomWorld(Random random) {
		ShadowFixture world = new ShadowFixture(-8, 8, -6, 4, -8, 8);
		for (int y = -6; y <= 4; y++) {
			for (int z = -8; z <= 8; z++) {
				for (int x = -8; x <= 8; x++) {
					int kind = random.nextInt(4);
					ShadowFixture.SectionLayout layout = switch (kind) {
						case 0 -> ShadowFixture.air();
						case 1 -> ShadowFixture.layout(p -> (p >> 8 & 15) < 8);
						default -> ShadowFixture.layout(p -> true);
					};
					world.put(x, y, z, layout);
				}
			}
		}
		world.wireColumns();
		return world;
	}

	/** A camera at {@code (x, 0, 0)} looking toward the light at the given elevation and azimuth (degrees). */
	private static ShadowCamera cameraAt(ShadowFixture world, double elevation, double azimuth, double x, double y) {
		double e = Math.toRadians(elevation), a = Math.toRadians(azimuth);
		return world.camera(x, y, 0.0, (float) (Math.cos(e) * Math.cos(a)), (float) Math.sin(e),
			(float) (Math.cos(e) * Math.sin(a)), -40f, 140f);
	}

	private static ShadowCamera sun(ShadowFixture world, double elevation, double azimuth, double camShift) {
		return cameraAt(world, elevation, azimuth, camShift, 0.0);
	}

	private static void build(ShadowOcclusion occlusion, ShadowFixture world, ShadowCamera camera, TestGraphVersion graph,
			double camX) {
		occlusion.build(camera, true, world.storage(), graph, world.minSectionY, world.maxSectionY, camX, 0.0, 0.0);
	}
}
