// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.gbuffers;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.mcms.glsl.msl.ProgramTranslation;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link GbufferPlans#shadowWritesSideEffects()} (ADR 0011 rule 1): a built shadow-stage program that binds a custom image
 * or a writable storage buffer keeps every caster, so the occlusion cull stays off; one whose {@code buffers()} lists only
 * uniform blocks ({@code QsFrame}, {@code QsDraw}) does not.
 *
 * <p>Checked on the reflection record the gate reads, so the answer is the predicate's own and needs no GPU: the plans'
 * computed flag is that predicate over the built shadow pipelines' reflections (see {@code GbufferPlans.Builder}), and a
 * GPU test of a whole pack's flag is the corpus's business, not this unit's.
 */
class ShadowSideEffectsTest {

	private static ProgramTranslation.Reflection reflection(List<ProgramTranslation.Reflection.ResourceUse> images,
			List<ProgramTranslation.Reflection.ResourceUse> buffers) {
		return new ProgramTranslation.Reflection(List.of(), List.of(), images, buffers, List.of(), List.of(),
			ProgramTranslation.Reflection.none().flags(), new int[] {1, 1, 1}, 0, List.of(), List.of());
	}

	private static ProgramTranslation.Reflection.ResourceUse block(String name, int slot, boolean storage) {
		return new ProgramTranslation.Reflection.ResourceUse(name, slot, storage ? "device float*" : "float", "read_write",
			storage, storage ? 0 : -1);
	}

	private static ProgramTranslation.Reflection.ResourceUse image(String name, int slot) {
		return new ProgramTranslation.Reflection.ResourceUse(name, slot, "texture3d<float, access::write>", "write");
	}

	@Test
	void aShadowProgramWithOnlyUniformBlocksHasNoSideEffects() {
		assertFalse(GbufferPlans.reflectionWritesSideEffects(reflection(List.of(),
			List.of(block("QsFrame", 0, false), block("QsDraw", 1, false)))),
			"QsFrame and QsDraw are uniform blocks, not storage buffers");
	}

	@Test
	void aShadowProgramWritingACustomImageHasSideEffects() {
		assertTrue(GbufferPlans.reflectionWritesSideEffects(reflection(List.of(image("colortex0", 0)), List.of())),
			"an image binding is a custom write");
	}

	@Test
	void aShadowProgramWritingAStorageBufferHasSideEffects() {
		assertTrue(GbufferPlans.reflectionWritesSideEffects(reflection(List.of(), List.of(block("Verts", 0, true)))),
			"a storage buffer write is a side effect");
	}

	@Test
	void aUniformBlockAndAStorageBufferTogetherHaveSideEffects() {
		assertTrue(GbufferPlans.reflectionWritesSideEffects(reflection(List.of(),
			List.of(block("QsDraw", 0, false), block("Verts", 1, true)))));
	}
}
