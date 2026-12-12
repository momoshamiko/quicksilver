// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.entities;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

/**
 * The range bookkeeping of the per-vertex ids (plan.md E4): builder requests open ranges on the staging buffer's
 * draws, the upload's last flush closes the final one, and {@link EntityCapture.Ranges#resolve} packs each draw's
 * ranges in order at the draw's base vertex ({@code vertexOffset / stride}, assigned by upload with
 * {@code Mth.roundToward}), the address its {@code [[vertex_id]]} reads (ProgramRequest.PerVertexIds).
 */
class EntityVertexIdsTest {

	private static final int DEF = EntityIds.NO_FILE;
	private static final int[] DEFAULTS = {DEF, DEF, DEF};
	private static final int[] IDS_A = {21, 200, 7};
	private static final int[] IDS_B = {42, 240, 9};
	private static final int[] IDS_C = {5, 6, 8};

	@Test
	void mergedDrawGivesEachEntityItsOwnIds() {
		// two submits of one stride merge into one draw: entity A's vertices then entity B's, no gap
		Object draw = new Object();
		EntityCapture.Ranges ranges = new EntityCapture.Ranges();
		ranges.builderRequested(0, draw, IDS_A);
		ranges.builderRequested(96, draw, IDS_B);
		ranges.lastBuilderFlushed(192);
		ranges.addUploadedDraw(draw, 24, 0);
		ranges.resolve(192, DEFAULTS);
		byte[] buffer = ranges.sideBuffer(24).bytes();
		assertArrayEquals(IDS_A, EntityVertexIds.idAt(buffer, 0));
		assertArrayEquals(IDS_A, EntityVertexIds.idAt(buffer, 3));
		assertArrayEquals(IDS_B, EntityVertexIds.idAt(buffer, 4));
		assertArrayEquals(IDS_B, EntityVertexIds.idAt(buffer, 7));
	}

	@Test
	void theBaseVertexComesFromTheUploadNotTheStagingOffset() {
		// the draw's vertexOffset is 5 vertices into the packed buffer: its records start there, not at byte 0
		Object draw = new Object();
		EntityCapture.Ranges ranges = new EntityCapture.Ranges();
		ranges.builderRequested(0, draw, IDS_A);
		ranges.lastBuilderFlushed(48);
		ranges.addUploadedDraw(draw, 24, 5);
		ranges.resolve(48, DEFAULTS);
		byte[] buffer = ranges.sideBuffer(24).bytes();
		assertArrayEquals(DEFAULTS, EntityVertexIds.idAt(buffer, 0));
		assertArrayEquals(IDS_A, EntityVertexIds.idAt(buffer, 5));
		assertArrayEquals(IDS_A, EntityVertexIds.idAt(buffer, 6));
	}

	@Test
	void interleavedDrawsEachKeepTheirOwnPackedRanges() {
		// three draws interleaved in one staging buffer: a 36-byte entity format, a 28-byte format, entity again.
		// Upload packs them in draw order with Mth.roundToward: vertexOffsets 0, 56 and 108 (base vertices 0, 2, 3)
		Object entities = new Object(), particles = new Object(), entitiesAgain = new Object();
		EntityCapture.Ranges ranges = new EntityCapture.Ranges();
		ranges.builderRequested(0, entities, IDS_A);
		ranges.builderRequested(36, particles, IDS_B);
		ranges.builderRequested(64, entitiesAgain, IDS_C);
		ranges.lastBuilderFlushed(100);
		ranges.addUploadedDraw(entities, 36, 0);
		ranges.addUploadedDraw(particles, 28, 2);
		ranges.addUploadedDraw(entitiesAgain, 36, 3);
		ranges.resolve(100, DEFAULTS);
		byte[] entityBuffer = ranges.sideBuffer(36).bytes();
		assertArrayEquals(IDS_A, EntityVertexIds.idAt(entityBuffer, 0));
		assertArrayEquals(IDS_C, EntityVertexIds.idAt(entityBuffer, 3));
		// the vertex the padding skipped keeps the defaults
		assertArrayEquals(DEFAULTS, EntityVertexIds.idAt(entityBuffer, 1));
		byte[] particleBuffer = ranges.sideBuffer(28).bytes();
		assertArrayEquals(IDS_B, EntityVertexIds.idAt(particleBuffer, 2));
		assertArrayEquals(DEFAULTS, EntityVertexIds.idAt(particleBuffer, 0));
	}

	@Test
	void oneDrawRevisitedAcrossOtherBuildersIsPackedInItsOwnOrder() {
		// the draw is requested again after another draw's builder (getOrAddDraw revisits): its two ranges are
		// packed one after the other, so its vertices 0-1 carry A and 2-3 carry B, whatever the staging bytes between
		Object draw = new Object(), other = new Object();
		EntityCapture.Ranges ranges = new EntityCapture.Ranges();
		ranges.builderRequested(0, draw, IDS_A);
		ranges.builderRequested(48, other, DEFAULTS);
		ranges.builderRequested(76, draw, IDS_B);
		ranges.lastBuilderFlushed(124);
		ranges.addUploadedDraw(draw, 24, 0);
		ranges.addUploadedDraw(other, 28, 2);
		ranges.resolve(124, DEFAULTS);
		byte[] buffer = ranges.sideBuffer(24).bytes();
		assertArrayEquals(IDS_A, EntityVertexIds.idAt(buffer, 0));
		assertArrayEquals(IDS_A, EntityVertexIds.idAt(buffer, 1));
		assertArrayEquals(IDS_B, EntityVertexIds.idAt(buffer, 2));
		assertArrayEquals(IDS_B, EntityVertexIds.idAt(buffer, 3));
	}

	@Test
	void unclaimedVerticesCarryTheDefaultIds() {
		int[] unlisted = {EntityIds.UNLISTED, EntityIds.UNLISTED, EntityIds.UNLISTED};
		Object draw = new Object();
		EntityCapture.Ranges ranges = new EntityCapture.Ranges();
		ranges.builderRequested(0, draw, unlisted);
		ranges.builderRequested(48, draw, IDS_A);
		ranges.lastBuilderFlushed(144);
		ranges.addUploadedDraw(draw, 24, 0);
		ranges.resolve(144, unlisted);
		byte[] buffer = ranges.sideBuffer(24).bytes();
		assertArrayEquals(unlisted, EntityVertexIds.idAt(buffer, 0));
		assertArrayEquals(unlisted, EntityVertexIds.idAt(buffer, 1));
		assertArrayEquals(IDS_A, EntityVertexIds.idAt(buffer, 2));
		assertArrayEquals(IDS_A, EntityVertexIds.idAt(buffer, 5));
	}

	@Test
	void aDrawMissingFromTheUploadClaimsNoPackedVertices() {
		// the first draw's bytes are gone (it was empty at upload): the kept draw packs from vertex 0 on its own
		Object gone = new Object(), kept = new Object();
		EntityCapture.Ranges ranges = new EntityCapture.Ranges();
		ranges.builderRequested(0, gone, IDS_A);
		ranges.builderRequested(48, kept, IDS_B);
		ranges.lastBuilderFlushed(96);
		ranges.addUploadedDraw(kept, 24, 0);
		ranges.resolve(96, DEFAULTS);
		byte[] buffer = ranges.sideBuffer(24).bytes();
		assertArrayEquals(IDS_B, EntityVertexIds.idAt(buffer, 0));
		assertArrayEquals(IDS_B, EntityVertexIds.idAt(buffer, 1));
	}

	@Test
	void aStrideWithNoRangeHasNoSideBuffer() {
		Object draw = new Object();
		EntityCapture.Ranges ranges = new EntityCapture.Ranges();
		ranges.builderRequested(0, draw, DEFAULTS);
		ranges.lastBuilderFlushed(24);
		ranges.addUploadedDraw(draw, 24, 0);
		ranges.resolve(24, DEFAULTS);
		assertNull(ranges.sideBuffer(28));
	}

	@Test
	void resetStartsAFrameEmpty() {
		Object draw = new Object();
		EntityCapture.Ranges ranges = new EntityCapture.Ranges();
		ranges.builderRequested(0, draw, IDS_A);
		ranges.lastBuilderFlushed(24);
		assertEquals(1, ranges.rangeCount());
		ranges.reset();
		assertEquals(0, ranges.rangeCount());
	}

	@Test
	void theBufferRejectsNegativeVerticesAndNonPositiveStrides() {
		EntityVertexIds ids = new EntityVertexIds(24, DEF, DEF, DEF);
		assertThrows(IllegalArgumentException.class, () -> ids.vertex(-1, 1, 1, 1));
		assertThrows(IllegalArgumentException.class, () -> new EntityVertexIds(0, DEF, DEF, DEF));
		ids.build(1);
		assertEquals(EntityVertexIds.BYTES_PER_VERTEX, ids.byteCount()); // rounds up to one vertex
	}

	@Test
	void compactModeOmitsAllDefaultStride() {
		Object drawA = new Object(), drawB = new Object();
		EntityCapture.Ranges ranges = new EntityCapture.Ranges();
		ranges.builderRequested(0, drawA, DEFAULTS);
		ranges.builderRequested(96, drawB, DEFAULTS);
		ranges.lastBuilderFlushed(192);
		ranges.addUploadedDraw(drawA, 24, 0, 4);
		ranges.addUploadedDraw(drawB, 24, 4, 4);
		ranges.resolve(4_000_000L, DEFAULTS, true);
		assertEquals(0, ranges.sideBufferCount());
		assertNull(ranges.sideBuffer(24));
	}

	@Test
	void compactModeProducesZeroByteUniformEntryWhenEveryUploadedVertexSharesOneNonDefaultTriple() {
		int[] shadowEntity = {65535, 0, 0};
		Object drawA = new Object(), drawB = new Object();
		EntityCapture.Ranges ranges = new EntityCapture.Ranges();
		ranges.builderRequested(0, drawA, shadowEntity);
		ranges.builderRequested(144, drawB, shadowEntity);
		ranges.lastBuilderFlushed(288);
		ranges.addUploadedDraw(drawA, 36, 100, 4);
		ranges.addUploadedDraw(drawB, 36, 120, 4);
		ranges.resolve(4_000_000L, DEFAULTS, true);
		assertEquals(1, ranges.sideBufferCount());
		EntityVertexIds ids = ranges.sideBuffer(36);
		assertNotNull(ids);
		assertTrue(ids.isUniform());
		assertEquals(65535, ids.uniformEntity());
		assertEquals(0, ids.uniformBlockEntity());
		assertEquals(0, ids.uniformItem());
		assertEquals(0, ids.byteCount());
		assertEquals(0, ids.baseVertex());
		assertEquals(0, ids.vertexCount());
	}

	@Test
	void compactModeFallsBackToMixedWhenAnyUploadedVertexIsUnclaimed() {
		// drawA is fully claimed with IDS_A, but drawB of the same stride has no claimed ranges: NOT uniform!
		Object drawA = new Object(), drawB = new Object();
		EntityCapture.Ranges ranges = new EntityCapture.Ranges();
		ranges.builderRequested(0, drawA, IDS_A);
		ranges.lastBuilderFlushed(96);
		ranges.addUploadedDraw(drawA, 24, 100, 4);
		ranges.addUploadedDraw(drawB, 24, 108, 4);
		ranges.resolve(4_000_000L, DEFAULTS, true);
		EntityVertexIds ids = ranges.sideBuffer(24);
		assertNotNull(ids);
		assertFalse(ids.isUniform());
		assertEquals(100, ids.baseVertex());
		assertEquals(12, ids.vertexCount());
		assertEquals(12 * EntityVertexIds.BYTES_PER_VERTEX, ids.byteCount());
		byte[] buf = ids.bytes();
		for (int v = 0; v < 4; v++) {
			assertArrayEquals(IDS_A, EntityVertexIds.idAt(buf, v));
		}
		for (int v = 4; v < 12; v++) {
			assertArrayEquals(DEFAULTS, EntityVertexIds.idAt(buf, v));
		}
	}

	@Test
	void compactModeFallsBackToMixedWhenDrawIsOnlyPartiallyClaimedOrHasInvalidRange() {
		// One draw with 6 uploaded vertices where only 4 were claimed -> must stay mixed, not uniform.
		Object partial = new Object();
		EntityCapture.Ranges ranges = new EntityCapture.Ranges();
		ranges.builderRequested(0, partial, IDS_A);
		ranges.lastBuilderFlushed(96);
		ranges.addUploadedDraw(partial, 24, 50, 6);
		ranges.resolve(1_000_000L, DEFAULTS, true);
		EntityVertexIds ids = ranges.sideBuffer(24);
		assertNotNull(ids);
		assertFalse(ids.isUniform());
		assertEquals(50, ids.baseVertex());
		assertEquals(6, ids.vertexCount());
		byte[] buf = ids.bytes();
		assertArrayEquals(IDS_A, EntityVertexIds.idAt(buf, 0));
		assertArrayEquals(IDS_A, EntityVertexIds.idAt(buf, 3));
		assertArrayEquals(DEFAULTS, EntityVertexIds.idAt(buf, 4));
		assertArrayEquals(DEFAULTS, EntityVertexIds.idAt(buf, 5));

		// Misaligned range (length % stride != 0) on the same stride also prevents uniform classification.
		ranges.reset();
		Object aligned = new Object(), misaligned = new Object();
		ranges.builderRequested(0, aligned, IDS_A);
		ranges.builderRequested(96, misaligned, IDS_A);
		ranges.lastBuilderFlushed(106); // 10 bytes not divisible by 24
		ranges.addUploadedDraw(aligned, 24, 10, 4);
		ranges.addUploadedDraw(misaligned, 24, 14, 0);
		ranges.resolve(106, DEFAULTS, true);
		ids = ranges.sideBuffer(24);
		assertNotNull(ids);
		assertFalse(ids.isUniform());

		// Unknown vertexCount (-1, 3-arg addUploadedDraw) also prevents false uniform classification.
		ranges.reset();
		Object unknown = new Object();
		ranges.builderRequested(0, unknown, IDS_A);
		ranges.lastBuilderFlushed(96);
		ranges.addUploadedDraw(unknown, 24, 10);
		ranges.resolve(240, DEFAULTS, true);
		ids = ranges.sideBuffer(24);
		assertNotNull(ids);
		assertFalse(ids.isUniform());
		assertEquals(10, ids.baseVertex());
	}

	@Test
	void compactModeFallsBackWhenOneDrawOverflowsAndAnotherUnderflows() {
		// Guard against sum(claimed) == sum(uploaded) masking an over-claimed draw + under-claimed draw.
		Object drawA = new Object(), drawB = new Object();
		EntityCapture.Ranges ranges = new EntityCapture.Ranges();
		ranges.builderRequested(0, drawA, IDS_A);
		ranges.builderRequested(144, drawB, IDS_A); // 6 vertices on drawA (over its 4), 2 vertices on drawB (under its 4)
		ranges.lastBuilderFlushed(192);
		ranges.addUploadedDraw(drawA, 24, 20, 4);
		ranges.addUploadedDraw(drawB, 24, 30, 4);
		ranges.resolve(192, DEFAULTS, true);
		EntityVertexIds ids = ranges.sideBuffer(24);
		assertNotNull(ids);
		assertFalse(ids.isUniform());
		assertEquals(20, ids.baseVertex());
		assertEquals(14, ids.vertexCount());
	}

	@Test
	void compactModePacksOnlyTightWindowAtHighBaseVertexWithGaps() {
		// Two draws of stride 24 at high base vertices near the tail of a 4 MB buffer, separated by a gap of 4 vertices.
		Object drawA = new Object(), drawB = new Object(), otherStride = new Object();
		EntityCapture.Ranges ranges = new EntityCapture.Ranges();
		ranges.builderRequested(0, otherStride, DEFAULTS);
		ranges.builderRequested(3_999_000L, drawA, IDS_A);
		ranges.builderRequested(3_999_096L, drawB, IDS_B);
		ranges.lastBuilderFlushed(3_999_192L);
		ranges.addUploadedDraw(otherStride, 36, 0, 111_083);
		ranges.addUploadedDraw(drawA, 24, 166_625, 4);
		ranges.addUploadedDraw(drawB, 24, 166_633, 4);
		ranges.resolve(4_000_000L, DEFAULTS, true);

		// otherStride is all-default -> omitted; stride 24 packs only 12 vertices instead of 166,667!
		assertNull(ranges.sideBuffer(36));
		assertEquals(1, ranges.sideBufferCount());
		EntityVertexIds ids = ranges.sideBuffer(24);
		assertNotNull(ids);
		assertFalse(ids.isUniform());
		assertEquals(166_625, ids.baseVertex());
		assertEquals(12, ids.vertexCount());
		assertEquals(12 * EntityVertexIds.BYTES_PER_VERTEX, ids.byteCount());

		ByteBuffer direct = ids.directBytes();
		assertEquals(0, direct.position());
		assertEquals(ids.byteCount(), direct.remaining());
		for (int v = 0; v < 4; v++) {
			assertEquals(IDS_A[0], direct.getInt(v * 12));
			assertEquals(IDS_A[1], direct.getInt(v * 12 + 4));
			assertEquals(IDS_A[2], direct.getInt(v * 12 + 8));
		}
		for (int v = 4; v < 8; v++) {
			assertEquals(DEFAULTS[0], direct.getInt(v * 12));
			assertEquals(DEFAULTS[1], direct.getInt(v * 12 + 4));
			assertEquals(DEFAULTS[2], direct.getInt(v * 12 + 8));
		}
		for (int v = 8; v < 12; v++) {
			assertEquals(IDS_B[0], direct.getInt(v * 12));
			assertEquals(IDS_B[1], direct.getInt(v * 12 + 4));
			assertEquals(IDS_B[2], direct.getInt(v * 12 + 8));
		}
	}

	@Test
	void repeatedUploadEndDrawResetCyclesDoNotAccumulateRanges() {
		EntityCapture.Ranges ranges = new EntityCapture.Ranges();
		for (int cycle = 0; cycle < 50; cycle++) {
			Object draw = new Object();
			int[] expected = {cycle + 1, cycle + 2, cycle + 3};
			ranges.builderRequested(0, draw, expected);
			ranges.lastBuilderFlushed(48);
			ranges.addUploadedDraw(draw, 24, 0, 2);
			ranges.resolve(48, DEFAULTS, true);
			assertEquals(1, ranges.rangeCount());
			EntityVertexIds ids = ranges.sideBuffer(24);
			assertNotNull(ids);
			assertTrue(ids.isUniform());
			assertEquals(cycle + 1, ids.uniformEntity());
			ranges.reset(); // endDraw()
			assertEquals(0, ranges.rangeCount());
			assertEquals(0, ranges.sideBufferCount());
		}
	}

	@Test
	void legacyModePacksFullBufferFromZeroDirectly() {
		Object draw = new Object();
		EntityCapture.Ranges ranges = new EntityCapture.Ranges();
		ranges.builderRequested(0, draw, IDS_A);
		ranges.lastBuilderFlushed(48);
		ranges.addUploadedDraw(draw, 24, 10, 2);
		ranges.resolve(480, DEFAULTS, false);
		EntityVertexIds ids = ranges.sideBuffer(24);
		assertNotNull(ids);
		assertFalse(ids.isUniform());
		assertEquals(0, ids.baseVertex());
		assertEquals(20, ids.vertexCount());
		assertEquals(20 * EntityVertexIds.BYTES_PER_VERTEX, ids.byteCount());
		byte[] buf = ids.bytes();
		assertArrayEquals(DEFAULTS, EntityVertexIds.idAt(buf, 0));
		assertArrayEquals(IDS_A, EntityVertexIds.idAt(buf, 10));
		assertArrayEquals(IDS_A, EntityVertexIds.idAt(buf, 11));
		assertArrayEquals(DEFAULTS, EntityVertexIds.idAt(buf, 19));
	}

	@Test
	void levelRenderWindowAndCompactFlagLifecycle() {
		try {
			EntityCapture.endLevelRender();
			assertFalse(EntityCapture.inLevelRender());
			EntityCapture.beginLevelRender();
			assertTrue(EntityCapture.inLevelRender());
			EntityCapture.frameEnded();
			assertFalse(EntityCapture.inLevelRender());

			EntityCapture.setCompactVertexIdsForTest(Boolean.FALSE);
			assertFalse(EntityCapture.compactVertexIds());
			EntityCapture.setCompactVertexIdsForTest(Boolean.TRUE);
			assertTrue(EntityCapture.compactVertexIds());
		} finally {
			EntityCapture.setCompactVertexIdsForTest(null);
			EntityCapture.endLevelRender();
		}
	}
}
