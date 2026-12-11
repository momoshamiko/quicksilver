// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.pack;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link TargetUnion} shadow constant collection, including {@code entityShadowDistanceMul}. */
final class TargetUnionTest {

	private static ResolvedProgram directProgram(String name, String fragmentText) {
		ProgramDirectives directives = ProgramDirectives.of(List.of(new StageFile('f', name + ".fsh", fragmentText)));
		return new ResolvedProgram(name, null, ResolvedProgram.Source.DIRECT, Optional.of(name), Optional.empty(),
			List.of(), List.of(), Optional.of(directives));
	}

	@Test
	void entityShadowDistanceMulIsRecognizedAsShadowConstant() {
		assertTrue(TargetUnion.isShadowConstant("entityShadowDistanceMul"));
		assertTrue(TargetUnion.isShadowConstant("shadowDistance"));
		assertTrue(TargetUnion.isShadowConstant("voxelDistance"));
		assertFalse(TargetUnion.isShadowConstant("ambientOcclusionLevel"));
	}

	@Test
	void targetUnionCollectsEntityShadowDistanceMulAndReportsConflicts() {
		ResolvedProgram first = directProgram("shadow", """
			const float shadowDistance = 160.0;
			const float entityShadowDistanceMul = 0.125;
			/* DRAWBUFFERS:0 */
			void main() {}
			""");
		ResolvedProgram second = directProgram("composite", """
			const float entityShadowDistanceMul = 0.5;
			/* DRAWBUFFERS:0 */
			void main() {}
			""");
		TargetUnion union = TargetUnion.of(List.of(first, second));
		assertTrue(union.shadowConstants().containsKey("entityShadowDistanceMul"));
		assertEquals(0.125, union.shadowConstants().get("entityShadowDistanceMul").values().get(0), 1e-9,
			"the first running program wins");
		assertTrue(union.conflicts().stream().anyMatch(c -> c.contains("entityShadowDistanceMul")),
			union.conflicts().toString());
	}
}
