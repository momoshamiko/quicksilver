// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.mcms.shaders.pack.PropertiesText;
import dev.mcms.shaders.pack.ShaderProperties;
import org.junit.jupiter.api.Test;

/**
 * The set's shadow occlusion gate (ADR 0011 rule 1; {@link Engine#occlusionAllowed}): the cull runs only when the pack's
 * {@code shadow.culling} is {@code true} (or unset, its documented default), it does not set
 * {@code voxelizeLightBlocks = true}, and no built shadow-stage program writes a custom image or storage buffer.
 */
class EngineOcclusionGateTest {

	private static ShaderProperties props(String text) {
		return ShaderProperties.from(PropertiesText.parse(text));
	}

	@Test
	void cullingTrueWithNoVoxelizerAndNoSideEffectsAllowsTheCull() {
		assertTrue(Engine.occlusionAllowed(props(""), false), "unset shadow.culling is the documented true");
		assertTrue(Engine.occlusionAllowed(props("shadow.culling=true\n"), false));
	}

	@Test
	void cullingFalseOrReversedDisablesTheCull() {
		assertFalse(Engine.occlusionAllowed(props("shadow.culling=false\n"), false),
			"shadow.culling=false draws every caster");
		assertFalse(Engine.occlusionAllowed(props("shadow.culling=reversed\n"), false),
			"reversed voxelizes in-view caves the light never reaches");
	}

	@Test
	void voxelizeLightBlocksDisablesTheCull() {
		assertFalse(Engine.occlusionAllowed(props("voxelizeLightBlocks=true\n"), false));
		assertTrue(Engine.occlusionAllowed(props("voxelizeLightBlocks=false\n"), false), "explicit false still allows it");
	}

	@Test
	void aShadowStageImageOrStorageBufferWriteDisablesTheCull() {
		assertFalse(Engine.occlusionAllowed(props(""), true),
			"a shadow program that writes a custom image or storage buffer keeps every caster");
	}
}
