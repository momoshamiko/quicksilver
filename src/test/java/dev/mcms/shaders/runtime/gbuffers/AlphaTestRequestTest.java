// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.gbuffers;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.mcms.glsl.Translator;
import dev.mcms.glsl.msl.ProgramRequest;
import dev.mcms.glsl.msl.ProgramTranslation;
import dev.mcms.shaders.pack.PackModel;
import dev.mcms.shaders.pack.PackSource;
import dev.mcms.shaders.pack.ResolvedProgram;
import dev.mcms.shaders.pack.StandardMacros;
import dev.mcms.shaders.runtime.ProgramRequests;
import dev.mcms.shaders.runtime.shadow.ShadowTargets;
import dev.mcms.shaders.runtime.uniforms.CustomUniforms;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ADR 0010 at the request: {@link ProgramRequests#gbuffers} carries whether the rule asks for the engine's compatibility
 * alpha test on the draw, and {@link ProgramRequests#request} leaves the {@code AlphaTest} out when it is not asked for. A small original
 * program writes {@code gl_FragData[0]} in the compatibility profile, so the request with the test yields a fragment
 * function whose engine test is a {@code discard_fragment}, and the request without it yields the same text minus those
 * three lines. The program's own text has no discard of its own, so every {@code discard_fragment} in the MSL is the
 * engine's, and it reads {@code alphaTestRef} itself so the block that serves the uniform binds in both requests.
 */
final class AlphaTestRequestTest {

	private static final String VERTEX = """
		#version 130
		varying vec2 uv;
		void main() {
			gl_Position = ftransform();
			uv = gl_MultiTexCoord0.xy;
		}
		""";

	/** The compatibility fragment stage: it reads {@code alphaTestRef} itself (as packs do), so the block that serves it
	 * binds with and without the engine's test, and no discard of its own is in the text. */
	private static final String FRAGMENT = """
		#version 130
		uniform sampler2D gtexture;
		uniform float alphaTestRef;
		varying vec2 uv;
		/* DRAWBUFFERS:0 */
		void main() {
			vec4 albedo = texture2D(gtexture, uv);
			albedo.a = max(albedo.a, alphaTestRef);
			gl_FragData[0] = albedo;
		}
		""";

	private static PackModel model;

	@BeforeAll
	static void makePack(@TempDir Path dir) throws Exception {
		Path shaders = Files.createDirectories(dir.resolve("shaders"));
		Files.writeString(shaders.resolve("shaders.properties"), "alphaTest.gbuffers_terrain=GREATER 0.4\n");
		Files.writeString(shaders.resolve("gbuffers_terrain.vsh"), VERTEX);
		Files.writeString(shaders.resolve("gbuffers_terrain.fsh"), FRAGMENT);
		try (PackSource source = PackSource.open(dir)) {
			model = PackModel.load(source, StandardMacros.engine(), "en_us", new Properties());
			assertTrue(model.problems().isEmpty(), "the pack must load clean: " + model.problems());
		}
	}

	private static ProgramRequest request(boolean hasAlphaTest) {
		ResolvedProgram program = model.rootFolder().programs().stream()
			.filter(p -> p.name().equals("gbuffers_terrain")).findFirst().orElseThrow();
		ProgramRequest request = ProgramRequests.gbuffers(program, model, CustomUniforms.of(model),
			model.rootFolder().union().colorFormats(), Map.of(), ProgramRequest.VertexLayout.fullScreenQuad(),
			unused -> 0, false, hasAlphaTest, ShadowTargets.of(model.rootFolder()));
		assertNotNull(request, "the program has a gbuffers request");
		return request;
	}

	@Test
	void theRequestWithoutTheTestCarriesNoAlphaTest() {
		assertEquals(null, request(false).alphaTest(), "ADR 0010: no fact, no test in the request");
		assertNotNull(request(true).alphaTest(), "the fact asks for the pack's test");
		// Today's request for this program is exactly this record (its own directive's function against alphaTestRef):
		// the text is a function of the request, so the emitted text is today's.
		assertEquals(new ProgramRequest.AlphaTest("GREATER", "alphaTestRef"), request(true).alphaTest(),
			"the switch arm's request is today's request");
	}

	@Test
	void theFunctionWithoutTheTestDropsTheTestsLinesAlone() {
		ProgramTranslation with = Translator.translate(request(true));
		ProgramTranslation without = Translator.translate(request(false));
		assertTrue(with.ok(), "the request with the test translates: " + with.diagnostics());
		assertTrue(without.ok(), "the request without the test translates: " + without.diagnostics());
		assertTrue(with.msl().contains("discard_fragment();"), "the test discards:\n" + with.msl());
		assertFalse(without.msl().contains("discard_fragment"), "no engine test, no discard:\n" + without.msl());
		assertTrue(with.reflection().flags().discards(), "the test marks the fragment stage as discarding");
		assertFalse(without.reflection().flags().discards(), "without the test nothing discards");
		// The two texts differ by the test's lines alone: the same lines in order, the one with the test also carrying
		// the engine's three test lines.
		assertArrayEquals(without.msl().split("\n"), linesMinusTest(with.msl()).toArray(String[]::new),
			"the texts differ by the test's lines alone");
	}

	/** The MSL's lines without the engine's three test lines: the condition, its discard and the closing brace. */
	private static List<String> linesMinusTest(String msl) {
		String[] lines = msl.split("\n");
		List<String> out = new ArrayList<>();
		for (int i = 0; i < lines.length; i++) {
			// The engine test's first line is its condition; the pack's own reads of the uniform are left alone.
			if (lines[i].contains("if (!(") && lines[i].contains("alphaTestRef")) {
				i += 2;  // the test is three lines: if (...) {, discard_fragment();, }
				continue;
			}
			out.add(lines[i]);
		}
		return out;
	}
}
