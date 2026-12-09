// Quicksilver: original code, Apache-2.0.
package dev.mcms.metal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.mojang.renderpearl.api.device.DeviceLimits;
import org.junit.jupiter.api.Test;

/** Verifies the RenderPearl 26.4 {@link DeviceLimits} fields reported by {@link MetalDevice}. */
class MetalDeviceLimitsTest {

	@Test
	void deviceLimitsMatchMetal26_4Capabilities() {
		long maxBuffer = 1L << 32;
		DeviceLimits limits = MetalDevice.limits(maxBuffer);
		assertEquals(16, limits.maxAnisotropy());
		assertEquals(256, limits.minUniformOffsetAlignment());
		assertEquals(16384, limits.maxTextureSize());
		assertEquals(maxBuffer, limits.maxMemoryAllocationSize());
		assertEquals(Integer.MAX_VALUE, limits.maxMultiDrawDirectInterleavedDrawCount());
		assertEquals(Integer.MAX_VALUE, limits.maxDrawIndirectDrawCount());
		assertEquals(1 << 27, limits.maxTexelBufferElements());
	}
}
