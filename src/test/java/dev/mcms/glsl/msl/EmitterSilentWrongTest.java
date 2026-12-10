// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.glsl.msl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.mcms.glsl.Translator;
import dev.mcms.glsl.msl.ProgramRequest.ColorTarget;
import dev.mcms.glsl.msl.ProgramRequest.SamplerState;
import dev.mcms.glsl.msl.ProgramRequest.StageSource;
import dev.mcms.glsl.msl.ProgramRequest.TextureBinding;
import dev.mcms.glsl.msl.ProgramRequest.TextureKind;
import dev.mcms.glsl.msl.ProgramRequest.UniformSchema;
import dev.mcms.glsl.sema.SourceLine;
import dev.mcms.glsl.sema.Stage;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** Emission facts the GPU suite cannot see directly: program-scope names, unserved built-ins, the sampler form. */
final class EmitterSilentWrongTest {

	private static final String VS_ID = """
		#version 130
		out vec2 uv;
		void main() {
			vec2 corner = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
			gl_Position = vec4(corner * 2.0 - 1.0, 0.5, 1.0);
			uv = corner;
		}
		""";

	private static List<SourceLine> lines(String text) {
		int n = text.split("\n", -1).length;
		return java.util.stream.IntStream.rangeClosed(1, n).mapToObj(i -> new SourceLine("silent", i)).toList();
	}

	private static StageSource stage(Stage stage, String text) {
		return new StageSource(stage, text, lines(text));
	}

	private static ProgramRequest quad(String vs, String fs, List<TextureBinding> textures, UniformSchema schema) {
		return new ProgramRequest("silent", ProgramRequest.Family.FULL_SCREEN,
			List.of(stage(Stage.VERTEX, vs), stage(Stage.FRAGMENT, fs)), ProgramRequest.VertexLayout.fullScreenQuad(),
			List.of(new ColorTarget(0, 0, 4)), textures, List.of(), List.of(), schema, null, false);
	}

	/** A compute program whose only buffer block the request binds at slot 0. */
	private static ProgramTranslation compute(String cs) {
		return Translator.translate(new ProgramRequest("silent", ProgramRequest.Family.COMPUTE,
			List.of(stage(Stage.COMPUTE, cs)), null, List.of(), List.of(), List.of(),
			List.of(new ProgramRequest.BufferBinding("B", 0)), UniformSchema.none(), null, false));
	}

	/** A full-screen program whose fragment stage declares the uniform block the request binds at slot 0. */
	private static ProgramTranslation blockFragment(String fs) {
		return Translator.translate(new ProgramRequest("silent", ProgramRequest.Family.FULL_SCREEN,
			List.of(stage(Stage.VERTEX, VS_ID), stage(Stage.FRAGMENT, fs)),
			ProgramRequest.VertexLayout.fullScreenQuad(), List.of(new ColorTarget(0, 0, 4)), List.of(), List.of(),
			List.of(new ProgramRequest.BufferBinding("U", 0)), UniformSchema.none(), null, false));
	}

	/** True when a block member's layout refusal names exactly that member ({@code u_B.f:}). */
	private static boolean hasBlockError(ProgramTranslation t, String qualifiedMember) {
		return t.diagnostics().stream().anyMatch(d -> d.code().equals("block-layout")
			&& d.message().startsWith(qualifiedMember + ":"));
	}

	/**
	 * A bool array member under std430 has four bytes an element in GLSL and one in Metal: the mirrored member would
	 * shift every later member, so the block is refused. std140 already refuses it through its 16-byte stride.
	 */
	@Test
	void aBoolArrayBlockMemberIsRefusedUnderStd430() {
		ProgramTranslation t = compute("""
			#version 430
			layout(local_size_x = 4) in;
			layout(std430, binding = 0) buffer B { bool f[4]; float x; };
			void main() {
				f[0] = true;
				x = 1.0;
			}
			""");
		assertFalse(t.ok(), "a bool array member's bytes differ between GLSL and Metal: " + t.msl());
		assertTrue(hasBlockError(t, "u_B.f"), t.diagnostics().toString());
	}

	/** A bool vector member has a one-byte component in Metal and a four-byte one in GLSL: refused for the same reason. */
	@Test
	void aBoolVectorBlockMemberIsRefused() {
		ProgramTranslation t = compute("""
			#version 430
			layout(local_size_x = 4) in;
			layout(std430, binding = 0) buffer B { bvec2 v; float x; };
			void main() {
				v = bvec2(true);
				x = 1.0;
			}
			""");
		assertFalse(t.ok(), "a bool vector member's bytes differ between GLSL and Metal: " + t.msl());
		assertTrue(hasBlockError(t, "u_B.v"), t.diagnostics().toString());
	}

	/** A three-component bool vector takes twelve bytes in GLSL and three in Metal. */
	@Test
	void aBvec3BlockMemberIsRefused() {
		ProgramTranslation t = compute("""
			#version 430
			layout(local_size_x = 4) in;
			layout(std430, binding = 0) buffer B { bvec3 v; float x; };
			void main() {
				v = bvec3(true);
				x = 1.0;
			}
			""");
		assertFalse(t.ok(), "a bvec3 member's bytes differ between GLSL and Metal: " + t.msl());
		assertTrue(hasBlockError(t, "u_B.v"), t.diagnostics().toString());
	}

	/**
	 * A struct declared inside a block gets its own struct definition, laid out by the block's rule, so its bool
	 * vector is refused with the nested struct's own name.
	 */
	@Test
	void aBoolVectorInAStructInsideABlockIsRefused() {
		ProgramTranslation t = compute("""
			#version 430
			layout(local_size_x = 4) in;
			struct Flags { bvec3 on; float w; };
			layout(std430, binding = 0) buffer B { Flags flags; float x; };
			void main() {
				flags.on = bvec3(true);
				x = flags.w;
			}
			""");
		assertFalse(t.ok(), "a bool vector inside a block's struct differs between GLSL and Metal: " + t.msl());
		assertTrue(hasBlockError(t, "u_Flags.on"), t.diagnostics().toString());
	}

	/** A scalar bool member keeps its four-byte int: both rules give a bool four bytes. */
	@Test
	void aScalarBoolBlockMemberStaysAFourByteInt() {
		ProgramTranslation t = compute("""
			#version 430
			layout(local_size_x = 4) in;
			layout(std430, binding = 0) buffer B { bool flag; float x; };
			void main() {
				flag = true;
				x = flag ? 1.0 : 0.0;
			}
			""");
		assertTrue(t.ok(), t.diagnostics().toString());
		assertTrue(t.msl().matches("(?s).*\\bint\\s+u_flag\\b.*"), t.msl());
	}

	/** Under std140 a float array element takes 16 bytes and Metal's takes 4: the runtime-sized member is refused. */
	@Test
	void aStd140UnsizedFloatArrayIsRefused() {
		ProgramTranslation t = compute("""
			#version 430
			layout(local_size_x = 4) in;
			layout(std140, binding = 0) buffer B { float v[]; };
			void main() {
				v[gl_GlobalInvocationID.x] = 1.0;
			}
			""");
		assertFalse(t.ok(), "a std140 float array's stride differs from Metal's: " + t.msl());
		assertTrue(hasBlockError(t, "u_B.v"), t.diagnostics().toString());
	}

	/** Under std430 a float array element takes four bytes on both sides: the runtime-sized member is mirrored. */
	@Test
	void aStd430UnsizedFloatArrayIsMirrored() {
		ProgramTranslation t = compute("""
			#version 430
			layout(local_size_x = 4) in;
			layout(std430, binding = 0) buffer B { float v[]; };
			void main() {
				v[gl_GlobalInvocationID.x] = 1.0;
			}
			""");
		assertTrue(t.ok(), t.diagnostics().toString());
		assertTrue(t.msl().contains("float u_v[1];"), t.msl());
	}

	/** A row-major block reads every matrix transposed in the column-major mirror: refused. */
	@Test
	void aRowMajorBlockIsRefused() {
		ProgramTranslation t = blockFragment("""
			#version 330
			layout(std140, row_major) uniform U { mat4 m; };
			out vec4 color;
			void main() {
				color = vec4(m[0][0]);
			}
			""");
		assertFalse(t.ok(), "a row-major block's matrices are transposed in the mirror: " + t.msl());
		assertTrue(hasRowMajorError(t), t.diagnostics().toString());
	}

	/** A member-level row_major has the same effect: refused. */
	@Test
	void aMemberLevelRowMajorIsRefused() {
		ProgramTranslation t = blockFragment("""
			#version 330
			layout(std140) uniform U { layout(row_major) mat4 m; };
			out vec4 color;
			void main() {
				color = vec4(m[0][0]);
			}
			""");
		assertFalse(t.ok(), "a row-major member is transposed in the mirror: " + t.msl());
		assertTrue(hasRowMajorError(t), t.diagnostics().toString());
	}

	/** A default layout declaration makes every later block's matrices row-major: refused. */
	@Test
	void aDefaultRowMajorForLaterBlocksIsRefused() {
		ProgramTranslation t = blockFragment("""
			#version 330
			layout(row_major) uniform;
			layout(std140) uniform U { mat4 m; };
			out vec4 color;
			void main() {
				color = vec4(m[0][0]);
			}
			""");
		assertFalse(t.ok(), "a default row_major is transposed in the mirror: " + t.msl());
		assertTrue(hasRowMajorError(t), t.diagnostics().toString());
	}

	/** A buffer block's default row_major (its own default declaration form) is refused the same way. */
	@Test
	void aDefaultRowMajorForLaterBufferBlocksIsRefused() {
		ProgramTranslation t = compute("""
			#version 430
			layout(local_size_x = 4) in;
			layout(std430, row_major) buffer;
			layout(std430, binding = 0) buffer B { mat4 m; float x; };
			void main() {
				x = m[0][0];
			}
			""");
		assertFalse(t.ok(), "a default row_major buffer block is transposed in the mirror: " + t.msl());
		assertTrue(t.diagnostics().stream().anyMatch(d -> d.code().equals("block-layout")
			&& d.message().startsWith("u_B.m:") && d.message().contains("row_major")),
			t.diagnostics().toString());
	}

	/** column_major is the mirror's own rule: accepted. */
	@Test
	void aColumnMajorBlockIsAccepted() {
		ProgramTranslation t = blockFragment("""
			#version 330
			layout(std140, column_major) uniform U { mat4 m; };
			out vec4 color;
			void main() {
				color = vec4(m[0][0]);
			}
			""");
		assertTrue(t.ok(), t.diagnostics().toString());
		assertTrue(t.msl().contains("float4x4 u_m;"), t.msl());
	}

	/** The refusal names the block member, so a test can tell which one was refused. */
	private static boolean hasRowMajorError(ProgramTranslation t) {
		return t.diagnostics().stream().anyMatch(d -> d.code().equals("block-layout")
			&& d.message().startsWith("u_U.m:") && d.message().contains("row_major"));
	}

	/** row_major only matters for matrices (GLSL 4.60 section 4.4.5): a block of scalars and vectors is mirrored. */
	@Test
	void aRowMajorBlockWithoutAMatrixIsAccepted() {
		ProgramTranslation t = blockFragment("""
			#version 330
			layout(std140, row_major) uniform U { vec4 v; float f; };
			out vec4 color;
			void main() {
				color = v * f;
			}
			""");
		assertTrue(t.ok(), t.diagnostics().toString());
		assertFalse(hasRowMajorError(t), t.diagnostics().toString());
		assertTrue(t.msl().contains("float4 u_v;"), t.msl());
	}

	/** A block's own qualifier overrides the default one, so its matrix stays column-major here. */
	@Test
	void aBlockColumnMajorBeatsTheDefaultRowMajor() {
		ProgramTranslation t = blockFragment("""
			#version 330
			layout(row_major) uniform;
			layout(std140, column_major) uniform U { mat4 m; };
			out vec4 color;
			void main() {
				color = vec4(m[0][0]);
			}
			""");
		assertTrue(t.ok(), t.diagnostics().toString());
		assertFalse(hasRowMajorError(t), t.diagnostics().toString());
		assertTrue(t.msl().contains("float4x4 u_m;"), t.msl());
	}

	/** A member's own qualifier overrides the block's, so its matrix stays column-major here. */
	@Test
	void aMemberColumnMajorBeatsARowMajorBlock() {
		ProgramTranslation t = blockFragment("""
			#version 330
			layout(std140, row_major) uniform U { layout(column_major) mat4 m; };
			out vec4 color;
			void main() {
				color = vec4(m[0][0]);
			}
			""");
		assertTrue(t.ok(), t.diagnostics().toString());
		assertFalse(hasRowMajorError(t), t.diagnostics().toString());
		assertTrue(t.msl().contains("float4x4 u_m;"), t.msl());
	}

	/** Two names in one layout apply in order, so the last one wins (GLSL 4.60 section 4.4.5): column-major here. */
	@Test
	void theLastOfTwoStorageOrderNamesInOneLayoutWins() {
		ProgramTranslation t = blockFragment("""
			#version 330
			layout(std140, row_major, column_major) uniform U { mat4 m; };
			out vec4 color;
			void main() {
				color = vec4(m[0][0]);
			}
			""");
		assertTrue(t.ok(), t.diagnostics().toString());
		assertFalse(hasRowMajorError(t), t.diagnostics().toString());
		assertTrue(t.msl().contains("float4x4 u_m;"), t.msl());
	}

	/** The row-major rule reaches a matrix inside an array of structs (GLSL 4.60 section 4.4.5, all depths). */
	@Test
	void aRowMajorMatrixInsideAnArrayOfStructsIsRefused() {
		ProgramTranslation t = blockFragment("""
			#version 330
			struct S { mat4 m; };
			layout(std140, row_major) uniform U { S s[2]; };
			out vec4 color;
			void main() {
				color = vec4(s[0].m[0][0]);
			}
			""");
		assertFalse(t.ok(), "a row-major matrix inside an array of structs is transposed: " + t.msl());
		assertTrue(t.diagnostics().stream().anyMatch(d -> d.code().equals("block-layout")
			&& d.message().startsWith("u_U.s:") && d.message().contains("row_major")),
			t.diagnostics().toString());
	}

	/** Under std430 a runtime-sized array of structs keeps the struct's own stride: the member is mirrored. */
	@Test
	void aStd430UnsizedStructArrayIsMirrored() {
		ProgramTranslation t = compute("""
			#version 430
			layout(local_size_x = 4) in;
			struct P { vec3 p; float r; };
			layout(std430, binding = 0) buffer B { P items[]; };
			void main() {
				items[gl_GlobalInvocationID.x].r = 1.0;
			}
			""");
		assertTrue(t.ok(), t.diagnostics().toString());
		assertTrue(t.msl().contains("u_P u_items[1];"), t.msl());
	}

	/**
	 * A program-scope constant is defined once per stage: two stages that declare constants of one name with different
	 * values each keep their own definition (the definitions were keyed by name alone).
	 */
	@Test
	void eachStageKeepsItsOwnProgramScopeConstant() {
		String vs = """
			#version 130
			const float tbl = 1.0;
			out float tv;
			void main() {
				vec2 corner = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
				gl_Position = vec4(corner * 2.0 - 1.0, 0.5, 1.0);
				tv = tbl;
			}
			""";
		String fs = """
			#version 130
			const float tbl = 5.0;
			in float tv;
			out vec4 color;
			void main() {
				color = vec4(tv, tbl, 0.0, 1.0);
			}
			""";
		ProgramTranslation t = Translator.translate(quad(vs, fs, List.of(), UniformSchema.none()));
		assertTrue(t.ok(), t.diagnostics().toString());
		Matcher m = Pattern.compile("constant float (\\w+) = ([0-9.]+)f;").matcher(t.msl());
		Map<String, String> defs = new HashMap<>();
		while (m.find()) {
			defs.put(m.group(1), m.group(2));
		}
		assertEquals(2, defs.size(), "one definition per stage: " + defs);
		assertTrue(defs.containsValue("1.0") && defs.containsValue("5.0"), "values: " + defs);
	}

	/**
	 * A compatibility uniform the schema does not serve is a translation error, not a silent zero: gl_NormalScale is a
	 * float the engine never supplies here.
	 */
	@Test
	void anUnservedCompatibilityUniformIsATranslationError() {
		String vs = """
			#version 130
			out vec2 uv;
			void main() {
				vec2 corner = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
				gl_Position = vec4(corner * 2.0 - 1.0, 0.5, 1.0) * gl_NormalScale;
				uv = corner;
			}
			""";
		String fs = """
			#version 130
			in vec2 uv;
			out vec4 color;
			void main() {
				color = vec4(uv, 0.0, 1.0);
			}
			""";
		ProgramTranslation t = Translator.translate(quad(vs, fs, List.of(), UniformSchema.none()));
		assertFalse(t.ok(), "an unserved compatibility uniform must fail the translation");
		assertTrue(t.diagnostics().stream().anyMatch(d -> d.code().equals("compat-unbound")), t.diagnostics().toString());
	}

	/** A rectangle texture's sampler takes pixel coordinates (coord::pixel) and is declared as such. */
	@Test
	void aPixelSamplerIsEmittedWithCoordPixel() {
		String fs = """
			#version 140
			uniform sampler2DRect tex;
			out vec4 color;
			void main() {
				color = texture(tex, vec2(1.5, 2.5));
			}
			""";
		SamplerState pixel = new SamplerState(ProgramRequest.Filter.NEAREST, null, ProgramRequest.Wrap.CLAMP_TO_EDGE,
			false, true);
		ProgramTranslation t = Translator.translate(quad(VS_ID, fs,
			List.of(new TextureBinding("tex", 0, TextureKind.COLOUR, -1, pixel, -1)), UniformSchema.none()));
		assertTrue(t.ok(), t.diagnostics().toString());
		assertTrue(t.msl().contains("coord::pixel"), "the sampler must take pixel coordinates:\n" + t.msl());
	}
}
