// Quicksilver: original code, Apache-2.0.
package dev.mcms.metal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Pure unit tests for {@link MetalEncoder#isPartialRenderArea(int, int, int, int, int, int)}.
 */
class RenderAreaClearTest {

	@Test
	void fullAndOversizedAreasAreNotPartial() {
		assertFalse(MetalEncoder.isPartialRenderArea(0, 0, 64, 32, 64, 32));
		assertFalse(MetalEncoder.isPartialRenderArea(0, 0, 128, 64, 64, 32));
		assertFalse(MetalEncoder.isPartialRenderArea(-10, -5, 80, 50, 64, 32));
		assertFalse(MetalEncoder.isPartialRenderArea(0, 0, Integer.MAX_VALUE, Integer.MAX_VALUE, 64, 32));
	}

	@Test
	void zeroTargetSizeIsNeverPartial() {
		assertFalse(MetalEncoder.isPartialRenderArea(0, 0, 0, 0, 0, 0));
		assertFalse(MetalEncoder.isPartialRenderArea(10, 10, 10, 10, 0, 32));
		assertFalse(MetalEncoder.isPartialRenderArea(10, 10, 10, 10, 64, 0));
	}

	@Test
	void subRectanglesEmptyAndOutOfBoundsArePartial() {
		// Left and right halves (side-by-side shadow cascades)
		assertTrue(MetalEncoder.isPartialRenderArea(0, 0, 32, 32, 64, 32));
		assertTrue(MetalEncoder.isPartialRenderArea(32, 0, 32, 32, 64, 32));
		// Top/bottom/interior dirty rect
		assertTrue(MetalEncoder.isPartialRenderArea(0, 0, 64, 16, 64, 32));
		assertTrue(MetalEncoder.isPartialRenderArea(0, 16, 64, 16, 64, 32));
		assertTrue(MetalEncoder.isPartialRenderArea(8, 8, 16, 16, 64, 32));
		// Empty or negative sizes
		assertTrue(MetalEncoder.isPartialRenderArea(0, 0, 0, 32, 64, 32));
		assertTrue(MetalEncoder.isPartialRenderArea(0, 0, 64, 0, 64, 32));
		assertTrue(MetalEncoder.isPartialRenderArea(0, 0, -4, 32, 64, 32));
		// Negative origin covering only part of the target
		assertTrue(MetalEncoder.isPartialRenderArea(-10, 0, 50, 32, 64, 32));
		// Completely outside or extreme int bounds (no 32-bit overflow)
		assertTrue(MetalEncoder.isPartialRenderArea(100, 100, 16, 16, 64, 32));
		assertTrue(MetalEncoder.isPartialRenderArea(Integer.MIN_VALUE, 0, 10, 32, 64, 32));
		assertTrue(MetalEncoder.isPartialRenderArea(10, 0, Integer.MAX_VALUE, 32, 64, 32));
	}
}
