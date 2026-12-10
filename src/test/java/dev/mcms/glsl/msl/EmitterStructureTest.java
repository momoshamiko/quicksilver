// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.glsl.msl;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.mcms.glsl.Translator;
import dev.mcms.glsl.ast.Unit;
import dev.mcms.glsl.parse.Parser;
import dev.mcms.glsl.sema.SourceLine;
import dev.mcms.glsl.sema.Stage;
import dev.mcms.glsl.transform.EngineRewrites;
import dev.mcms.glsl.types.ArrayType;
import dev.mcms.glsl.types.MatrixType;
import dev.mcms.glsl.types.ScalarType;
import dev.mcms.glsl.types.StructField;
import dev.mcms.glsl.types.VectorType;
import java.util.List;
import org.junit.jupiter.api.Test;

final class EmitterStructureTest {

	@Test
	void std430PlacesEachMemberAtItsAlignment() {
		List<StructField> fields = List.of(new StructField("a", VectorType.VEC2), new StructField("b", ScalarType.FLOAT),
			new StructField("c", VectorType.VEC3), new StructField("d", ScalarType.FLOAT));
		assertArrayEquals(new long[] {0, 8, 16, 28}, Layouts.offsets(fields, Layouts.Std.STD430));
	}

	@Test
	void std140GivesArrayElementsASixteenByteStrideAndStd430DoesNot() {
		assertEquals(16, Layouts.arrayStride(ScalarType.FLOAT, Layouts.Std.STD140));
		assertEquals(4, Layouts.arrayStride(ScalarType.FLOAT, Layouts.Std.STD430));
		assertEquals(48, Layouts.size(new ArrayType(ScalarType.FLOAT, 3), Layouts.Std.STD140));
		assertEquals(12, Layouts.size(new ArrayType(ScalarType.FLOAT, 3), Layouts.Std.STD430));
	}

	@Test
	void mat3HasThreeColumnsOfSixteenBytesInBothRules() {
		assertEquals(48, Layouts.size(MatrixType.MAT3, Layouts.Std.STD140));
		assertEquals(48, Layouts.size(MatrixType.MAT3, Layouts.Std.STD430));
	}

	@Test
	void ftransformBecomesTheModelViewProjectionTimesVertex() {
		String text = "#version 120\nvoid main() { gl_Position = ftransform(); }\n";
		Unit unit = EngineRewrites.apply(Parser.parse(text));
		String printed = unit.toString();
		assertTrue(printed.contains("gl_ModelViewProjectionMatrix"), printed);
		assertTrue(printed.contains("gl_Vertex"), printed);
		assertFalse(printed.contains("\"ftransform\""), printed);
	}

	private static List<SourceLine> lines(String text) {
		return java.util.stream.IntStream.rangeClosed(1, text.split("\n", -1).length)
			.mapToObj(i -> new SourceLine("test.csh", i)).toList();
	}

	/** A compute program whose only buffer block the request binds at slot 0. */
	private static ProgramTranslation compute(String glsl) {
		List<SourceLine> lines = lines(glsl);
		ProgramRequest request = new ProgramRequest("test", ProgramRequest.Family.COMPUTE,
			List.of(new ProgramRequest.StageSource(Stage.COMPUTE, glsl, lines)), null, List.of(), List.of(), List.of(),
			List.of(new ProgramRequest.BufferBinding("B", 0)), ProgramRequest.UniformSchema.none(), null, false);
		return Translator.translate(request);
	}

	/** A sized array's length is a constant: it keeps the value, not a Metal call on a type that has no size method. */
	@Test
	void sizedArrayLengthStillFoldsToItsSize() {
		ProgramTranslation t = compute("""
			#version 430
			layout(local_size_x = 4) in;
			layout(std430, binding = 0) buffer B { float d[]; };
			float table[4];
			void main() {
				int n = table.length();
				d[gl_GlobalInvocationID.x] = float(n);
			}
			""");
		assertTrue(t.ok(), t.diagnostics().toString());
		assertTrue(t.msl().contains("int l_n_0 = 4;"), t.msl());
	}

	/**
	 * A buffer member declared {@code float d[]} is mirrored as a plain C array ({@code float u_d[1]}), which has no
	 * {@code .size()}: the length of a runtime-sized array is refused rather than written as MSL that cannot compile
	 * (GLSL 4.60 section 7.6.2: the last member's size comes from the buffer, not the shader).
	 */
	@Test
	void unsizedBufferLengthByNameIsRefused() {
		ProgramTranslation t = compute("""
			#version 430
			layout(local_size_x = 4) in;
			layout(std430, binding = 0) buffer B { float d[]; };
			void main() {
				int n = d.length();
				d[gl_GlobalInvocationID.x] = float(n);
			}
			""");
		assertFalse(t.ok(), "the length of an unsized array has no value to translate: " + t.msl());
		assertTrue(t.diagnostics().stream().anyMatch(d -> d.code().equals("unsized-length")), t.diagnostics().toString());
		assertTrue(t.diagnostics().stream().anyMatch(d -> d.message().contains("'d'")), t.diagnostics().toString());
	}

	/** The same member reached through the block's instance name takes the same refusal. */
	@Test
	void unsizedBufferLengthThroughAnInstanceIsRefused() {
		ProgramTranslation t = compute("""
			#version 430
			layout(local_size_x = 4) in;
			layout(std430, binding = 0) buffer B { float d[]; } b;
			void main() {
				int n = b.d.length();
				b.d[gl_GlobalInvocationID.x] = float(n);
			}
			""");
		assertFalse(t.ok(), "the length of an unsized member has no value to translate: " + t.msl());
		assertTrue(t.diagnostics().stream().anyMatch(d -> d.code().equals("unsized-length")), t.diagnostics().toString());
	}

	/** The refusal names the buffer as the missing size, since that is where the length would come from. */
	@Test
	void unsizedBufferLengthNamesTheBufferSize() {
		ProgramTranslation t = compute("""
			#version 430
			layout(local_size_x = 4) in;
			layout(std430, binding = 0) buffer B { float d[]; };
			void main() {
				d[0] = float(d.length());
			}
			""");
		assertTrue(t.diagnostics().stream().anyMatch(d -> d.code().equals("unsized-length")
			&& d.message().contains("buffer's size")), t.diagnostics().toString());
	}

	/**
	 * A built-in unsized array ({@code gl_SampleMaskIn}, {@code gl_ClipDistance}, ...) takes its size from the game, not
	 * from a buffer: its refusal must not blame a buffer size.
	 */
	@Test
	void builtinUnsizedArrayLengthIsRefusedWithoutTheBufferWording() {
		String vs = "#version 330\nvoid main() { gl_Position = vec4(0.0); }\n";
		String fs = """
			#version 400
			out vec4 c;
			void main() { c = vec4(float(gl_SampleMaskIn.length())); }
			""";
		ProgramTranslation t = Translator.translate(new ProgramRequest("test", ProgramRequest.Family.FULL_SCREEN,
			List.of(new ProgramRequest.StageSource(Stage.VERTEX, vs, lines(vs)),
				new ProgramRequest.StageSource(Stage.FRAGMENT, fs, lines(fs))),
			ProgramRequest.VertexLayout.fullScreenQuad(), List.of(new ProgramRequest.ColorTarget(0, 0, 4)), List.of(),
			List.of(), List.of(), ProgramRequest.UniformSchema.none(), null, false));
		assertFalse(t.ok(), "a built-in unsized array has no length to translate: " + t.msl());
		assertTrue(t.diagnostics().stream().anyMatch(d -> d.code().equals("unsized-length")
			&& d.message().contains("'gl_SampleMaskIn'") && !d.message().contains("buffer's size")),
			t.diagnostics().toString());
	}

	/**
	 * A block both stages declare is one struct: its row_major refusal is reported once for the program, not once per
	 * stage (the other block errors are keyed the same way, blockNames).
	 */
	@Test
	void aRowMajorMemberTwoStagesDeclareIsRefusedOnce() {
		String vs = """
			#version 430
			layout(std140, row_major) uniform U { mat4 m; };
			void main() { gl_Position = m * vec4(1.0); }
			""";
		String fs = """
			#version 430
			layout(std140, row_major) uniform U { mat4 m; };
			out vec4 c;
			void main() { c = m[0]; }
			""";
		ProgramTranslation t = Translator.translate(new ProgramRequest("test", ProgramRequest.Family.FULL_SCREEN,
			List.of(new ProgramRequest.StageSource(Stage.VERTEX, vs, lines(vs)),
				new ProgramRequest.StageSource(Stage.FRAGMENT, fs, lines(fs))),
			ProgramRequest.VertexLayout.fullScreenQuad(), List.of(new ProgramRequest.ColorTarget(0, 0, 4)), List.of(),
			List.of(), List.of(new ProgramRequest.BufferBinding("U", 0)), ProgramRequest.UniformSchema.none(), null,
			false));
		assertFalse(t.ok(), "a row-major block is transposed in the mirror: " + t.msl());
		assertEquals(1, t.diagnostics().stream().filter(d -> d.code().equals("block-layout")).count(),
			t.diagnostics().toString());
	}

	@Test
	void computeEmissionNamesTheEntryAndPrefixesUserNames() {
		String glsl = """
			#version 430
			layout(local_size_x = 4) in;
			layout(std430, binding = 0) buffer B { float data[]; };
			void main() { data[gl_GlobalInvocationID.x] = 1.0; }
			""";
		List<SourceLine> lines = java.util.stream.IntStream.rangeClosed(1, 5)
			.mapToObj(i -> new SourceLine("test.csh", i)).toList();
		ProgramRequest request = new ProgramRequest("test", ProgramRequest.Family.COMPUTE,
			List.of(new ProgramRequest.StageSource(Stage.COMPUTE, glsl, lines)), null, List.of(), List.of(), List.of(),
			List.of(new ProgramRequest.BufferBinding("B", 0)), ProgramRequest.UniformSchema.none(), null, false);
		ProgramTranslation t = Translator.translate(request);
		assertTrue(t.ok(), t.diagnostics().toString());
		assertEquals("qs_cs", t.computeEntry());
		assertTrue(t.msl().contains("kernel void qs_cs("), t.msl());
		assertTrue(t.msl().contains("u_data"), t.msl());
		assertTrue(t.msl().contains("[[buffer(0)]]"), t.msl());
		assertEquals(4, t.reflection().workGroupSize()[0]);
	}
}
