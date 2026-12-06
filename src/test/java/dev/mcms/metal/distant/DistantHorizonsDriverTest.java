// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.distant;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Pure DH 3.4.0 render-pass classification helper tests ({@link DistantHorizonsDriver#isOpaquePass},
 * {@link DistantHorizonsDriver#updatesProjection}).
 */
class DistantHorizonsDriverTest {

	private enum FakeTerrainRenderPass {
		OPAQUE,
		OPAQUE_WITHOUT_SSAO,
		TRANSPARENT
	}

	@Test
	void treatsOpaqueAndOpaqueWithoutSsaoAsOpaqueAndOnlyTransparentAsTransparent() {
		assertTrue(DistantHorizonsDriver.isOpaquePass(FakeTerrainRenderPass.OPAQUE));
		assertTrue(DistantHorizonsDriver.isOpaquePass(FakeTerrainRenderPass.OPAQUE_WITHOUT_SSAO));
		assertFalse(DistantHorizonsDriver.isOpaquePass(FakeTerrainRenderPass.TRANSPARENT));
		assertTrue(DistantHorizonsDriver.isOpaquePass(null));
		assertTrue(DistantHorizonsDriver.isOpaquePass("TRANSPARENT"));
		assertTrue(DistantHorizonsDriver.isOpaquePass(new Object()));
	}

	@Test
	void updatesProjectionOnlyOnThePrimaryOpaquePass() {
		assertTrue(DistantHorizonsDriver.updatesProjection(FakeTerrainRenderPass.OPAQUE));
		assertFalse(DistantHorizonsDriver.updatesProjection(FakeTerrainRenderPass.OPAQUE_WITHOUT_SSAO));
		assertFalse(DistantHorizonsDriver.updatesProjection(FakeTerrainRenderPass.TRANSPARENT));
		assertFalse(DistantHorizonsDriver.updatesProjection(null));
		assertFalse(DistantHorizonsDriver.updatesProjection("OPAQUE"));
		assertFalse(DistantHorizonsDriver.updatesProjection(new Object()));
	}
}
