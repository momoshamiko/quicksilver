// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.gbuffers;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
 * ADR 0010's switch at the request, on the rule's one no-test case: a compatibility program with no directive on planned
 * terrain that names no cut (Sodium's solid terrain, in production). With the switch on the draw asks for the test, with
 * it off the rule leaves it out, and the two requests differ by exactly the test's {@code AlphaTest}: the switch arm's
 * request is the one the engine built before the decision (a compatibility program with no directive gets {@code GEQUAL}
 * against {@code alphaTestRef}), so its text is that text, and the other arm's text is the same minus the test's three
 * lines. On a pipeline that is no planned terrain the rule keeps the test in both arms. What this class does not assert:
 * a reference value, and the Builder's wiring of the switch (both are {@code AlphaTestKeyGpuTest}'s).
 */
final class AlphaTestSwitchTest {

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
		Files.writeString(shaders.resolve("shaders.properties"), "");
		Files.writeString(shaders.resolve("gbuffers_terrain.vsh"), VERTEX);
		Files.writeString(shaders.resolve("gbuffers_terrain.fsh"), FRAGMENT);
		try (PackSource source = PackSource.open(dir)) {
			model = PackModel.load(source, StandardMacros.engine(), "en_us", new Properties());
			assertTrue(model.problems().isEmpty(), "the pack must load clean: " + model.problems());
		}
	}

	@Test
	void theSwitchArmIsTodaysTextAndTheDefaultArmDropsItsLinesAlone() {
		ResolvedProgram program = model.rootFolder().programs().stream()
			.filter(p -> p.name().equals("gbuffers_terrain")).findFirst().orElseThrow();
		var configured = model.properties().alphaTestOf(program).orElse(null);
		// The rule's one no-test case: no directive, no cut, planned terrain (Sodium's solid terrain in production).
		boolean gameCuts = false;
		boolean plannedTerrain = true;
		boolean today = GbufferPlans.hasAlphaTest(configured, gameCuts, plannedTerrain, true, true);
		boolean now = GbufferPlans.hasAlphaTest(configured, gameCuts, plannedTerrain, true, false);
		assertTrue(today, "with the switch on, the draw keeps the test");
		assertTrue(!now, "without it, planned terrain without a cut and a directive has none");
		// Every other pipeline without a cut keeps the test in both arms: the switch changes nothing there.
		assertTrue(GbufferPlans.hasAlphaTest(configured, gameCuts, false, true, false),
			"a pipeline that is no planned terrain keeps the test without the switch");

		// Today's request for a compatibility program with no directive is exactly this record: the text is a function
		// of the request, so the switch arm's text is today's.
		assertEquals(new ProgramRequest.AlphaTest("GEQUAL", "alphaTestRef"), request(program, today).alphaTest(),
			"the switch arm's request is today's request");
		ProgramTranslation with = Translator.translate(request(program, today));
		ProgramTranslation without = Translator.translate(request(program, now));
		assertTrue(with.ok() && without.ok(), "both requests translate: " + with.diagnostics() + without.diagnostics());
		assertTrue(with.msl().contains("if (!(") && with.msl().contains("discard_fragment();"),
			"the switch arm emits the test's lines:\n" + with.msl());
		assertTrue(!without.msl().contains("discard_fragment"), "the default arm has no engine test:\n" + without.msl());
		assertArrayEquals(without.msl().split("\n"), linesMinusTest(with.msl()).toArray(String[]::new),
			"the arms differ by the test's lines alone: the switch arm is today's text");
	}

	private static ProgramRequest request(ResolvedProgram program, boolean hasAlphaTest) {
		return ProgramRequests.gbuffers(program, model, CustomUniforms.of(model), model.rootFolder().union().colorFormats(),
			Map.of(), ProgramRequest.VertexLayout.fullScreenQuad(), unused -> 0, false, hasAlphaTest,
			ShadowTargets.of(model.rootFolder()));
	}

	/** The MSL's lines without the engine's three test lines: the condition, its discard and the closing brace. */
	private static List<String> linesMinusTest(String msl) {
		String[] lines = msl.split("\n");
		List<String> out = new ArrayList<>();
		for (int i = 0; i < lines.length; i++) {
			// The engine test's first line is its condition; the pack's own reads of the uniform are left alone.
			if (lines[i].contains("if (!(") && lines[i].contains("alphaTestRef")) {
				i += 2;
				continue;
			}
			out.add(lines[i]);
		}
		return out;
	}
}
