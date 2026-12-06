// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.distant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Version gating and vertex stride selection for Distant Horizons 3.3.4 and 3.4.0 ({@link DistantHorizonsRuntime}).
 */
class DistantHorizonsRuntimeTest {

	@Test
	void classifiesSupportedVersionsAndStripsBuildMetadata() {
		assertTrue(DistantHorizonsRuntime.is334("3.3.4"));
		assertTrue(DistantHorizonsRuntime.is334("3.3.4+mc26.3"));
		assertFalse(DistantHorizonsRuntime.is334("3.4.0"));
		assertFalse(DistantHorizonsRuntime.is334("3.4.0+mc26.3"));
		assertFalse(DistantHorizonsRuntime.is334("3.3.5"));
		assertFalse(DistantHorizonsRuntime.is334("3.5.0"));
		assertFalse(DistantHorizonsRuntime.is334(""));
		assertFalse(DistantHorizonsRuntime.is334(null));

		assertTrue(DistantHorizonsRuntime.is340("3.4.0"));
		assertTrue(DistantHorizonsRuntime.is340("3.4.0+mc26.3"));
		assertFalse(DistantHorizonsRuntime.is340("3.3.4"));
		assertFalse(DistantHorizonsRuntime.is340("3.3.4+mc26.3"));
		assertFalse(DistantHorizonsRuntime.is340("3.3.5"));
		assertFalse(DistantHorizonsRuntime.is340("3.5.0"));
		assertFalse(DistantHorizonsRuntime.is340(""));
		assertFalse(DistantHorizonsRuntime.is340(null));

		assertTrue(DistantHorizonsRuntime.supportedVersion("3.3.4"));
		assertTrue(DistantHorizonsRuntime.supportedVersion("3.3.4+mc26.3"));
		assertTrue(DistantHorizonsRuntime.supportedVersion("3.4.0"));
		assertTrue(DistantHorizonsRuntime.supportedVersion("3.4.0+mc26.3"));
		assertFalse(DistantHorizonsRuntime.supportedVersion("3.3.5"));
		assertFalse(DistantHorizonsRuntime.supportedVersion("3.5.0"));
		assertFalse(DistantHorizonsRuntime.supportedVersion(""));
		assertFalse(DistantHorizonsRuntime.supportedVersion(null));
	}

	@Test
	void selectsVertexStrideByVersionAndDefaultsToSixteenOutsideFabric() {
		assertEquals(16, DistantHorizonsRuntime.vertexStrideFor("3.3.4"));
		assertEquals(16, DistantHorizonsRuntime.vertexStrideFor("3.3.4+mc26.3"));
		assertEquals(24, DistantHorizonsRuntime.vertexStrideFor("3.4.0"));
		assertEquals(24, DistantHorizonsRuntime.vertexStrideFor("3.4.0+mc26.3"));
		assertEquals(16, DistantHorizonsRuntime.vertexStrideFor("3.3.5"));
		assertEquals(16, DistantHorizonsRuntime.vertexStrideFor("3.5.0"));
		assertEquals(16, DistantHorizonsRuntime.vertexStrideFor(""));
		assertEquals(16, DistantHorizonsRuntime.vertexStrideFor(null));

		assertNull(DistantHorizonsRuntime.installedVersion());
		assertEquals(16, DistantHorizonsRuntime.activeVertexStride());
		assertFalse(DistantHorizonsRuntime.active());
	}
}
