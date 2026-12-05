// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.gbuffers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import dev.mcms.shaders.pack.PackModel;
import dev.mcms.shaders.pack.PackSource;
import dev.mcms.shaders.pack.ResolvedProgram;
import dev.mcms.shaders.pack.ShaderProperties;
import dev.mcms.shaders.pack.StandardMacros;
import dev.mcms.shaders.runtime.ProgramRequests;
import dev.mcms.shaders.runtime.terrain.TerrainVertexType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ADR 0010's rule as one pure function ({@link GbufferPlans#hasAlphaTest}): the rule asks for the engine's compatibility
 * alpha test on every compatibility-profile draw except the one case where all three conditions hold — the pack sets no
 * directive (its own or the serving program's, including a directive at reference 0), the game pipeline's own shader
 * names no cut ({@code ALPHA_CUTOUT} or a fixed cut), and the pipeline is terrain the engine plans itself (Sodium's
 * terrain pipelines or Distant Horizons' two). {@code off} names none anywhere. The switch
 * ({@code -Dmcms.shaders.alphaTestAtZero=true}) keeps the behaviour before the decision. The answer never comes from the
 * reference's value.
 */
final class AlphaTestRuleTest {

	private static final ShaderProperties.AlphaTest OFF = new ShaderProperties.AlphaTest(true, "", 0);
	private static final ShaderProperties.AlphaTest GREATER_HALF = new ShaderProperties.AlphaTest(false, "GREATER", 0.5);
	private static final ShaderProperties.AlphaTest GREATER_ZERO = new ShaderProperties.AlphaTest(false, "GREATER", 0);
	private static final ShaderProperties.AlphaTest GEQUAL_ONE = new ShaderProperties.AlphaTest(false, "GEQUAL", 1);

	/**
	 * One table row: the pack's directive, the game pipeline's cut, whether the pipeline is planned terrain, the
	 * program's syntax, the switch, the answer.
	 */
	private record Row(String name, ShaderProperties.@org.jspecify.annotations.Nullable AlphaTest configured,
			boolean gameCuts, boolean plannedTerrain, boolean compatibility, boolean atZero, boolean expected) {
		@Override
		public String toString() {
			return this.name;
		}
	}

	@Test
	void theRuleAsATable() {
		List<Row> rows = List.of(
			// The pack's own directive asks for a test, whatever its reference: 0.5, and 0 like off's value; planned
			// terrain or not.
			new Row("pack GREATER 0.5, no cut, planned terrain", GREATER_HALF, false, true, true, false, true),
			new Row("pack GREATER 0, no cut, planned terrain", GREATER_ZERO, false, true, true, false, true),
			new Row("pack GEQUAL 1, no cut, other pipeline", GEQUAL_ONE, false, false, true, false, true),
			// off asks for none, on every pipeline, with or without a cut, with or without the switch.
			new Row("pack off, no cut, planned terrain", OFF, false, true, true, false, false),
			new Row("pack off, cut, other pipeline", OFF, true, false, true, false, false),
			new Row("pack off, no cut, planned terrain, switch on", OFF, false, true, true, true, false),
			new Row("pack off, cut, other pipeline, switch on", OFF, true, false, true, true, false),
			// The game pipeline's own shader names a test; the pipeline being planned terrain does not take it back.
			new Row("no directive, cut, planned terrain", null, true, true, true, false, true),
			new Row("no directive, cut, other pipeline", null, true, false, true, false, true),
			// The rule's one no-test case: no directive, no cut, planned terrain.
			new Row("no directive, no cut, planned terrain", null, false, true, true, false, false),
			// Every other pipeline without a cut keeps the test it had (the chest and the mob of the measurement).
			new Row("no directive, no cut, other pipeline", null, false, false, true, false, true),
			new Row("no directive, no cut, the game's own solid terrain", null, false, false, true, false, true),
			// The switch keeps the test where the rule would leave it out.
			new Row("no directive, no cut, planned terrain, switch on", null, false, true, true, true, true),
			new Row("no directive, cut, planned terrain, switch on", null, true, true, true, true, true),
			new Row("no directive, no cut, other pipeline, switch on", null, false, false, true, true, true),
			// A modern-syntax program never gets the test (it discards on its own).
			new Row("modern syntax, no directive, no cut, planned terrain", null, false, true, false, false, false),
			new Row("modern syntax, no directive, no cut, other pipeline", null, false, false, false, false, false),
			new Row("modern syntax, cut, planned terrain", null, true, true, false, false, false),
			new Row("modern syntax, pack directive, planned terrain", GREATER_HALF, false, true, false, false, false),
			new Row("modern syntax, pack directive, switch on", GREATER_HALF, false, true, false, true, false),
			new Row("modern syntax, no directive, switch on", null, false, true, false, true, false));
		for (Row row : rows) {
			assertEquals(row.expected(),
				GbufferPlans.hasAlphaTest(row.configured(), row.gameCuts(), row.plannedTerrain(), row.compatibility(),
					row.atZero()),
				row.name());
		}
	}

	@Test
	void theGamePipelineNamesItsOwnCut() {
		// The rule's second source, read from the game's own pipelines: ALPHA_CUTOUT on the cutout and translucent
		// terrain, no cut on the solid one.
		assertTrue(GbufferPlans.gameCuts(GbufferFixtures.gamePipeline("minecraft:pipeline/cutout_terrain")),
			"cutout terrain names ALPHA_CUTOUT");
		assertTrue(GbufferPlans.gameCuts(GbufferFixtures.gamePipeline("minecraft:pipeline/translucent_terrain")),
			"translucent terrain names ALPHA_CUTOUT");
		assertFalse(GbufferPlans.gameCuts(GbufferFixtures.gamePipeline("minecraft:pipeline/solid_terrain")),
			"solid terrain names no cut: no ALPHA_CUTOUT, no fixed cut");
		// The fixed-cut half: these shaders cut without the define ({@link GbufferPlans} FIXED_CUTOUTS).
		assertEquals(0.1f, GbufferPlans.gameCut(GbufferFixtures.gamePipeline("minecraft:pipeline/opaque_particle")),
			"the particle shader's fixed cut");
		assertEquals(0.1f, GbufferPlans.gameCut(GbufferFixtures.gamePipeline("minecraft:pipeline/text")),
			"the text shader's fixed cut");
		// And the sources with neither: Distant Horizons' two pipelines and the clouds.
		List<RenderPipeline> dh = DistantPipelines.pipelines();
		assertEquals(2, dh.size(), "the engine plans DH's two terrain pipelines");
		for (RenderPipeline pipeline : dh) {
			assertEquals(null, GbufferPlans.gameCut(pipeline), pipeline.getLocation() + " names no cut");
			assertFalse(GbufferPlans.gameCuts(pipeline), pipeline.getLocation() + " names no cut");
		}
		RenderPipeline clouds = GbufferFixtures.gamePipeline("minecraft:pipeline/clouds");
		assertEquals(null, GbufferPlans.gameCut(clouds), "the clouds name no cut");
		assertFalse(GbufferPlans.gameCuts(clouds), "the clouds name no cut");
	}

	@Test
	void thePlannedTerrainIsSodiumsAndDistantHorizonsPipelinesAlone() {
		// The rule's third source, read from real pipelines: Sodium's terrain pipelines and DH's two say true; the game's
		// own pipelines, its solid terrain included (the chunks do not draw through it with Sodium), and the clouds say
		// false, so they keep the test.
		for (RenderPipeline pipeline : GbufferPlans.sodiumTerrainPipelines(GbufferFixtures.gamePipelines(),
				TerrainVertexType.INSTANCE.getVertexFormat())) {
			assertTrue(GbufferPlans.plannedTerrain(pipeline), pipeline.getLocation() + " is planned terrain");
		}
		for (RenderPipeline pipeline : DistantPipelines.pipelines()) {
			assertTrue(GbufferPlans.plannedTerrain(pipeline), pipeline.getLocation() + " is planned terrain");
		}
		assertFalse(GbufferPlans.plannedTerrain(GbufferFixtures.gamePipeline("minecraft:pipeline/solid_terrain")),
			"the game's own solid terrain is no planned terrain");
		assertFalse(GbufferPlans.plannedTerrain(GbufferFixtures.gamePipeline("minecraft:pipeline/entity_solid")),
			"the game's own entity pipeline is no planned terrain");
		assertFalse(GbufferPlans.plannedTerrain(GbufferFixtures.gamePipeline("minecraft:pipeline/clouds")),
			"the clouds are no planned terrain");
		// And the one no-test case on a real pipeline: Sodium's solid terrain names no cut, so the rule leaves the test out.
		RenderPipeline sodiumSolid = GbufferPlans.sodiumTerrainPipelines(GbufferFixtures.gamePipelines(),
			TerrainVertexType.INSTANCE.getVertexFormat()).stream()
			.filter(p -> p.getLocation().toString().equals("sodium:pipeline/solid_terrain")).findFirst().orElseThrow();
		assertFalse(GbufferPlans.gameCuts(sodiumSolid), "Sodium's solid terrain names no cut");
		assertFalse(GbufferPlans.hasAlphaTest(null, GbufferPlans.gameCuts(sodiumSolid),
			GbufferPlans.plannedTerrain(sodiumSolid), true, false),
			"no directive, no cut, planned terrain: no test");
	}

	@Test
	void theServingProgramsDirectiveCounts(@TempDir Path dir) throws Exception {
		// alphaTestOf reaches the fallback's directive: a program that runs another's files takes its test (ADR 0010's
		// first source), and the rule answers true for it on a pipeline that cuts nothing.
		Path shaders = Files.createDirectories(dir.resolve("shaders"));
		Files.writeString(shaders.resolve("shaders.properties"), "alphaTest.gbuffers_terrain=GREATER 0.3\n");
		Files.writeString(shaders.resolve("gbuffers_terrain.vsh"), """
			#version 130
			void main() { gl_Position = ftransform(); }
			""");
		Files.writeString(shaders.resolve("gbuffers_terrain.fsh"), """
			#version 130
			/* DRAWBUFFERS:0 */
			void main() { gl_FragData[0] = vec4(1.0); }
			""");
		PackModel model;
		try (PackSource source = PackSource.open(dir)) {
			model = PackModel.load(source, StandardMacros.engine(), "en_us", new Properties());
		}
		assertTrue(model.problems().isEmpty(), "the pack must load clean: " + model.problems());
		ResolvedProgram solid = model.rootFolder().programs().stream()
			.filter(p -> p.name().equals("gbuffers_terrain_solid")).findFirst().orElseThrow();
		ShaderProperties.@org.jspecify.annotations.Nullable AlphaTest fromFallback = model.properties().alphaTestOf(solid).orElse(null);
		assertTrue(fromFallback != null && "GREATER".equals(fromFallback.func()),
			"the fallback's directive reaches the served program");
		assertTrue(GbufferPlans.hasAlphaTest(fromFallback, false, true, true, false),
			"the serving program's directive names the test on a pipeline that cuts nothing");
	}

	@Test
	void theAnswerIsNeverReadFromTheReferenceValue() {
		// 0 is the value of off, of no test, and of a pack's own GREATER 0: the fact comes from the directive's presence,
		// which a reference of 0 alone cannot tell apart.
		assertFalse(GbufferPlans.hasAlphaTest(OFF, false, true, true, false));
		assertFalse(GbufferPlans.hasAlphaTest(null, false, true, true, false));
		assertTrue(GbufferPlans.hasAlphaTest(GREATER_ZERO, false, true, true, false));
	}

	@Test
	void theSwitchTakesTheWholeRuleBackToToday() {
		// With the switch on, the rule is the one before ADR 0010: compatibility profile and not off, whatever the game cuts.
		for (boolean gameCuts : new boolean[] {false, true}) {
			for (boolean plannedTerrain : new boolean[] {false, true}) {
				assertTrue(GbufferPlans.hasAlphaTest(null, gameCuts, plannedTerrain, true, true));
				assertTrue(GbufferPlans.hasAlphaTest(GREATER_ZERO, gameCuts, plannedTerrain, true, true));
				assertFalse(GbufferPlans.hasAlphaTest(OFF, gameCuts, plannedTerrain, true, true));
				assertFalse(GbufferPlans.hasAlphaTest(null, gameCuts, plannedTerrain, false, true));
			}
		}
	}

	@Test
	void theCompatibilityPredicateIsOneRule() {
		// The request and the rule read the same predicate: gl_FragData or gl_FragColor in the stage text.
		assertTrue(ProgramRequests.compatibilityProfile(new StringBuilder("void main() { gl_FragData[0] = v; }")));
		assertTrue(ProgramRequests.compatibilityProfile(new StringBuilder("void main() { gl_FragColor = v; }")));
		assertFalse(ProgramRequests.compatibilityProfile(new StringBuilder("out vec4 fragColor;")));
	}
}
