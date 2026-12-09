// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.gbuffers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import dev.mcms.metal.BackendPassHarness;
import dev.mcms.shaders.metal.HeadlessGpu;
import dev.mcms.shaders.pack.DimensionPrograms;
import dev.mcms.shaders.pack.PackModel;
import dev.mcms.shaders.pack.PackSource;
import dev.mcms.shaders.pack.StandardMacros;
import dev.mcms.shaders.runtime.uniforms.CustomUniforms;
import dev.mcms.shaders.runtime.terrain.TerrainLayout;
import dev.mcms.shaders.runtime.terrain.TerrainVertexType;
import dev.mcms.shaders.runtime.gbuffers.GbufferPlans.PackVariant;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ADR 0010's rule and decision 3 at the pipeline state's key. The rule leaves the test out on planned terrain alone —
 * Sodium's terrain pipelines and Distant Horizons' two — when the pack sets no directive and the pipeline names no cut.
 * Every other pipeline without a cut keeps the test, with the reference 0, as before the decision: the chest and the mob
 * of the measurement. The gbuffers program is {@code gbuffers_entities}, which the {@code entity_solid} and
 * {@code entity_cutout} rows both resolve (GbufferMapping: the {@code entities} chain); the shadow programs are
 * {@code shadow_solid}, {@code shadow_entities} and {@code shadow}.
 *
 * <p>The fact stays in the key, so a state is never shared by a draw with the test and one without. No terrain program
 * splits while a pack's own terrain programs build: a terrain program that runs a fallback's files keeps its own name
 * ({@code gbuffers_terrain_solid}, {@code shadow_solid}), Distant Horizons' programs draw on its two pipelines alone, and
 * Sodium's vertex format is in the key. Two cases do split. The hand's two programs
 * ({@link #theHandsTwoProgramsSplitOnSodiumsSolidAndCutoutTerrain}): the plan gives the hand a row on every location
 * but Distant Horizons' ({@code GbufferMapping.phases} returns none for those), Sodium's terrain pipelines too, so
 * {@code gbuffers_hand} and {@code gbuffers_hand_water} each have two states there, as the load line of 2026-11-28
 * showed. And a fallen-back terrain name
 * ({@link #oneFallenBackTerrainNameSplitsBetweenSodiumsUncutAndCutTerrain}): when the pack's own
 * {@code gbuffers_terrain_solid} and {@code gbuffers_terrain_cutout} do not build, both rows fall past them to
 * {@code gbuffers_terrain}, which then draws on a pipeline with no test and one with a test under one format; the
 * shadow pass has the same case ({@link #oneFallenBackShadowNameSplitsBetweenSodiumsUncutAndCutTerrain},
 * through {@code shadow_solid}, {@code shadow_cutout} and {@code shadow}).
 *
 * <p>On every build that ran the pre-build, {@link GbufferPlans.Stats#lateBuilds} is 0: the pre-build named every state,
 * the fact included.
 */
@Tag("gpu")
class AlphaTestKeyGpuTest {

	private static final String ENTITY_SOLID = "minecraft:pipeline/entity_solid";
	private static final String ENTITY_CUTOUT = "minecraft:pipeline/entity_cutout";

	private static final String VERTEX = """
		#version 130
		varying vec2 uv;
		void main() {
			gl_Position = ftransform();
			uv = gl_MultiTexCoord0.xy;
		}
		""";

	/** A compatibility-profile fragment stage: its only discard, if any, is the engine's test. */
	private static final String COMPAT_FRAGMENT = """
		#version 130
		uniform sampler2D gtexture;
		varying vec2 uv;
		/* DRAWBUFFERS:0 */
		void main() {
			gl_FragData[0] = texture2D(gtexture, uv);
		}
		""";

	/** A stage the translator refuses (it is no GLSL), so the program of that name does not build and its row falls on. */
	private static final String BROKEN_FRAGMENT = """
		#version 130
		void main() {
			this is not glsl;
		}
		""";

	/** The same program in modern syntax, which gets only {@code alphaTestRef} and no engine test. */
	private static final String MODERN_FRAGMENT = """
		#version 130
		uniform sampler2D gtexture;
		in vec2 uv;
		/* DRAWBUFFERS:0 */
		out vec4 fragColor;
		void main() {
			fragColor = texture(gtexture, uv);
		}
		""";

	@Test
	void theEntityPipelinesShareOneStateWithTheTestOnBoth(@TempDir Path dir) throws Exception {
		device();
		// The game's own entity pipelines: one names a cut, one does not, and neither is planned terrain, so the rule
		// keeps the test on both and the fact cannot differ.
		assertTrue(!GbufferPlans.gameCuts(GbufferFixtures.gamePipeline(ENTITY_SOLID)),
			ENTITY_SOLID + " cuts nothing: no ALPHA_CUTOUT, no fixed cut");
		assertTrue(GbufferPlans.gameCuts(GbufferFixtures.gamePipeline(ENTITY_CUTOUT)),
			ENTITY_CUTOUT + " names a cut");
		assertTrue(!GbufferPlans.plannedTerrain(GbufferFixtures.gamePipeline(ENTITY_SOLID)),
			ENTITY_SOLID + " is no planned terrain");

		try (HeadlessGpu gpu = new HeadlessGpu()) {
			List<RenderPipeline> geometry = List.of(GbufferFixtures.gamePipeline(ENTITY_SOLID),
				GbufferFixtures.gamePipeline(ENTITY_CUTOUT));
			GbufferPlans plans = plans(gpu, dir.resolve("entity"), programs(COMPAT_FRAGMENT), geometry);
			PackVariant solid = variant(plans, ENTITY_SOLID, GbufferPhase.OPAQUE);
			PackVariant cut = variant(plans, ENTITY_CUTOUT, GbufferPhase.OPAQUE);
			assertTrue(solid.alphaTest(), "the uncut entity pipeline keeps the test: it is no planned terrain");
			assertTrue(cut.alphaTest(), "the cut entity pipeline keeps the test");
			assertEquals(solid.pipeline(true), cut.pipeline(true), "one fact for both: one built state");
			assertEquals(solid.pipeline(false), cut.pipeline(false), "and the depth-less state is shared too");
			assertEquals(0f, solid.alphaTestRef(), "the per-draw reference is unchanged: 0 where nothing names a cut");
			assertEquals(0.1f, cut.alphaTestRef(), "the per-draw reference is the game's cut for entities (0.1)");
			assertEquals(0, plans.stats().lateBuilds(), "the pre-build made every state the plan pass asked for");

			// A pack directive at reference 0: 0 is also off's and no test's value, so a build that read the fact off the
			// reference would answer false here. The fact stays true on both pipelines, one state.
			GbufferPlans directive = plans(gpu, dir.resolve("directive"), programs(COMPAT_FRAGMENT),
				"alphaTest.gbuffers_entities=GREATER 0\n", geometry);
			PackVariant directiveSolid = variant(directive, ENTITY_SOLID, GbufferPhase.OPAQUE);
			PackVariant directiveCut = variant(directive, ENTITY_CUTOUT, GbufferPhase.OPAQUE);
			assertTrue(directiveSolid.alphaTest(), "the directive at reference 0 asks for a test on the uncut pipeline");
			assertTrue(directiveCut.alphaTest(), "the directive at reference 0 asks for a test on the cut pipeline");
			assertEquals(directiveSolid.pipeline(true), directiveCut.pipeline(true),
				"a directive leaves one fact for the program, so one built state");
			assertEquals(0, directive.stats().lateBuilds(), "the pre-build made every state the plan pass asked for");

			// Modern syntax never gets the test: one fact, one state.
			GbufferPlans modern = plans(gpu, dir.resolve("modern"), programs(MODERN_FRAGMENT), geometry);
			assertTrue(!variant(modern, ENTITY_SOLID, GbufferPhase.OPAQUE).alphaTest(),
				"modern syntax has no engine test on the uncut pipeline");
			assertTrue(!variant(modern, ENTITY_CUTOUT, GbufferPhase.OPAQUE).alphaTest(),
				"modern syntax has no engine test on the cut pipeline");
			assertEquals(variant(modern, ENTITY_SOLID, GbufferPhase.OPAQUE).pipeline(true),
				variant(modern, ENTITY_CUTOUT, GbufferPhase.OPAQUE).pipeline(true),
				"modern syntax leaves one built state for the program");

			// off names no test on either: one fact, one state.
			GbufferPlans off = plans(gpu, dir.resolve("off"), programs(COMPAT_FRAGMENT),
				"alphaTest.gbuffers_entities=off\n", geometry);
			assertTrue(!variant(off, ENTITY_SOLID, GbufferPhase.OPAQUE).alphaTest(),
				"off has no test on the uncut pipeline");
			assertTrue(!variant(off, ENTITY_CUTOUT, GbufferPhase.OPAQUE).alphaTest(),
				"off has no test on the cut pipeline");
			assertEquals(variant(off, ENTITY_SOLID, GbufferPhase.OPAQUE).pipeline(true),
				variant(off, ENTITY_CUTOUT, GbufferPhase.OPAQUE).pipeline(true),
				"off leaves one built state for the program");
		}
	}

	/**
	 * The rule's one no-test case, on real pipelines: Sodium's solid terrain names no cut and is planned terrain, so a
	 * compatibility-profile program with no directive has no test there; the game's own solid terrain names no cut but
	 * is no planned terrain (the chunks do not draw through it with Sodium), so the test stays there with the reference 0.
	 */
	@Test
	void sodiumsSolidTerrainHasNoTestAndTheGamesOwnKeepsIt(@TempDir Path dir) throws Exception {
		device();
		RenderPipeline sodiumSolid = sodiumSolidTerrain();
		// MC 26.4 vanilla minecraft:pipeline/terrain_solid pulls baked faces from a texel buffer with no vertex format,
		// so block_solid is the game's own uncut non-planned-terrain pipeline with a vertex format.
		RenderPipeline gameSolid = GbufferFixtures.gamePipeline("minecraft:pipeline/block_solid");
		assertFalse(GbufferPlans.gameCuts(sodiumSolid), "Sodium's solid terrain names no cut");
		assertTrue(GbufferPlans.plannedTerrain(sodiumSolid), "Sodium's solid terrain is planned terrain");
		assertFalse(GbufferPlans.gameCuts(gameSolid), "the game's own solid block names no cut");
		assertFalse(GbufferPlans.plannedTerrain(gameSolid), "the game's own solid block is no planned terrain");
		// The two pipelines differ in their vertex format besides the fact, so two states is what any rule gives them;
		// the facts above are what this test guards.
		assertEquals(TerrainVertexType.STRIDE, sodiumSolid.getVertexFormatBinding(0).getVertexSize(),
			"Sodium's terrain pipelines bind the extended terrain format");
		assertTrue(gameSolid.getVertexFormatBinding(0).getVertexSize() != TerrainVertexType.STRIDE,
			"the game's own solid block binds its own format");

		registerTerrainFormat();
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			// The pack's program runs on both pipelines because the sodium pipeline shares its location row.
			List<RenderPipeline> both = List.of(sodiumSolid, gameSolid);
			GbufferPlans plans = plans(gpu, dir.resolve("solid"), programs(COMPAT_FRAGMENT), both);
			PackVariant sodium = variant(plans, sodiumSolid.getLocation().toString(), GbufferPhase.OPAQUE);
			PackVariant game = variant(plans, "minecraft:pipeline/block_solid", GbufferPhase.OPAQUE);
			assertTrue(!sodium.alphaTest(), "Sodium's solid terrain: no directive, no cut, planned terrain — no test");
			assertEquals(0f, sodium.alphaTestRef(), "its per-draw reference stays 0");
			assertTrue(game.alphaTest(), "the game's own solid block keeps the test: it is no planned terrain");
			assertEquals(0f, game.alphaTestRef(), "its per-draw reference stays 0, where nothing names a cut");
			assertTrue(sodium.pipeline(true) != game.pipeline(true),
				"the two pipelines differ in format and fact, so they keep two states");
			assertEquals(0, plans.stats().lateBuilds(), "the pre-build made every state the plan pass asked for");

			// A plan with Sodium's solid terrain alone: one state, no test. This is the state the chunk terrain draws.
			GbufferPlans sodiumOnly = plans(gpu, dir.resolve("sodium-only"), programs(COMPAT_FRAGMENT),
				List.of(sodiumSolid));
			assertTrue(!variant(sodiumOnly, sodiumSolid.getLocation().toString(), GbufferPhase.OPAQUE).alphaTest(),
				"Sodium's solid terrain alone: no test");
			assertEquals(0, sodiumOnly.stats().lateBuilds(), "the pre-build made every state the plan pass asked for");

			// The switch brings the test back on planned terrain too (the behaviour before the decision).
			GbufferPlans switched = plans(gpu, dir.resolve("sodium-switch"), programs(COMPAT_FRAGMENT), "",
				List.of(sodiumSolid), GbufferPlans.Options.foreground(() -> false).withAlphaTestAtZero(true));
			PackVariant back = variant(switched, sodiumSolid.getLocation().toString(), GbufferPhase.OPAQUE);
			assertTrue(back.alphaTest(), "with the switch on, Sodium's solid terrain asks for the test again");
			assertEquals(0f, back.alphaTestRef(), "and its per-draw reference is still 0");
		}
	}

	/**
	 * The shadow pass, in code: the light's chunk terrain draws through Sodium's terrain pipelines
	 * ({@code ShadowTerrain.drawSolid} calls Sodium's {@code ChunkRenderer.render} with
	 * {@code DefaultTerrainRenderPasses.SOLID}), so {@code shadow_solid} sees {@code sodium:pipeline/terrain_solid} and
	 * gets no test there; {@code shadow_entities} on the game's own uncut entity pipeline keeps it.
	 */
	@Test
	void theShadowProgramsFollowTheirPipelinesFact(@TempDir Path dir) throws Exception {
		device();
		RenderPipeline sodiumSolid = sodiumSolidTerrain();
		RenderPipeline gameSolid = GbufferFixtures.gamePipeline("minecraft:pipeline/block_solid");
		RenderPipeline entitySolid = GbufferFixtures.gamePipeline(ENTITY_SOLID);
		assertFalse(GbufferPlans.gameCuts(sodiumSolid), "Sodium's solid terrain names no cut");
		assertTrue(GbufferPlans.plannedTerrain(sodiumSolid), "Sodium's solid terrain is planned terrain");
		assertFalse(GbufferPlans.gameCuts(entitySolid), ENTITY_SOLID + " names no cut");
		assertFalse(GbufferPlans.plannedTerrain(entitySolid), ENTITY_SOLID + " is no planned terrain");

		registerTerrainFormat();
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			List<RenderPipeline> pipelines = List.of(sodiumSolid, gameSolid, entitySolid);
			// The shadow rows name shadow_solid for the terrain pipelines and shadow_entities for the entity one.
			GbufferPlans plans = plans(gpu, dir.resolve("shadow"), withShadow(programs(COMPAT_FRAGMENT)), pipelines);
			PackVariant shadowSolidSodium = variant(plans, sodiumSolid.getLocation().toString(), GbufferPhase.OPAQUE,
				PassKind.SHADOW);
			PackVariant shadowSolidGame = variant(plans, "minecraft:pipeline/block_solid", GbufferPhase.OPAQUE,
				PassKind.SHADOW);
			PackVariant shadowEntities = variant(plans, ENTITY_SOLID, GbufferPhase.OPAQUE, PassKind.SHADOW);
			assertEquals("shadow_solid", shadowSolidSodium.program(), "Sodium's solid terrain draws shadow_solid");
			assertTrue(!shadowSolidSodium.alphaTest(), "shadow_solid on Sodium's solid terrain has no test");
			assertEquals(0f, shadowSolidSodium.alphaTestRef(), "its per-draw reference stays 0");
			assertEquals("shadow_block", shadowSolidGame.program(), "the game's solid block draws shadow_block");
			assertTrue(shadowSolidGame.alphaTest(),
				"shadow_block on the game's own solid block keeps the test: it is no planned terrain");
			assertEquals("shadow_entities", shadowEntities.program(), "the entity pipeline draws shadow_entities");
			assertTrue(shadowEntities.alphaTest(), "shadow_entities on a pipeline without a cut keeps the test");
			assertEquals(0f, shadowEntities.alphaTestRef(), "its per-draw reference stays 0, where nothing names a cut");
			assertEquals(0, plans.stats().lateBuilds(), "the pre-build made every state the plan pass asked for");
		}
	}

	/**
	 * Distant Horizons' two pipelines name no cut and are planned terrain, so a compatibility-profile {@code dh_terrain}
	 * and {@code dh_water} with no directive have no test on either. The pack is loaded with the
	 * {@code DISTANT_HORIZONS} define, which is what makes the build plan DH's pipelines at all.
	 */
	@Test
	void theDistantHorizonsProgramsHaveNoTestOnEitherPipeline(@TempDir Path dir) throws Exception {
		device();
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			GbufferPlans planned = plans(gpu, dir.resolve("dh"),
				Map.of("dh_terrain", COMPAT_FRAGMENT, "dh_water", COMPAT_FRAGMENT), "",
				List.of(), GbufferPlans.Options.foreground(() -> false), true);
			PackVariant opaque = dhVariant(planned, "distanthorizons:opaque_terrain");
			PackVariant transparent = dhVariant(planned, "distanthorizons:transparent_terrain");
			// The two pipelines serve two programs ({@code dh_terrain} and {@code dh_water}), so their states cannot be
			// one: the assertions are each variant's fact and its reference.
			assertTrue(!opaque.alphaTest(), "DH's opaque terrain names no cut: no engine test");
			assertTrue(!transparent.alphaTest(), "DH's transparent terrain names no cut: no engine test");
			assertEquals(0f, opaque.alphaTestRef(), "the per-draw reference of DH's opaque terrain stays 0");
			assertEquals(0f, transparent.alphaTestRef(), "the per-draw reference of DH's transparent terrain stays 0");
			assertEquals(0, planned.stats().lateBuilds(), "the pre-build made every state the plan pass asked for");
		}
	}

	/**
	 * The switch travels through {@link GbufferPlans.Options}: on Sodium's solid terrain — the rule's one no-test case —
	 * with it on the draw asks for the test, with it off the rule leaves it out, and the reference does not move. This is
	 * the wiring a literal boolean in the rule's test cannot show (a wrong property name, or a Builder that ignores the
	 * switch).
	 */
	@Test
	void theSwitchInTheOptionsRestoresTheTestOnPlannedTerrain(@TempDir Path dir) throws Exception {
		device();
		registerTerrainFormat();
		RenderPipeline sodiumSolid = sodiumSolidTerrain();
		String name = sodiumSolid.getLocation().toString();
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			List<RenderPipeline> only = List.of(sodiumSolid);
			GbufferPlans switched = plans(gpu, dir.resolve("switch-on"), programs(COMPAT_FRAGMENT), "", only,
				GbufferPlans.Options.foreground(() -> false).withAlphaTestAtZero(true));
			PackVariant on = variant(switched, name, GbufferPhase.OPAQUE);
			assertTrue(on.alphaTest(), "with the switch on, Sodium's solid terrain asks for the test");
			assertEquals(0f, on.alphaTestRef(), "the reference is unchanged: 0 where nothing names a cut");
			assertEquals(0, switched.stats().lateBuilds(), "the pre-build named the switch's one fact");

			// The other arm of the same build path, so the switch is the only input that changed.
			GbufferPlans off = plans(gpu, dir.resolve("switch-off"), programs(COMPAT_FRAGMENT), "", only,
				GbufferPlans.Options.foreground(() -> false).withAlphaTestAtZero(false));
			PackVariant none = variant(off, name, GbufferPhase.OPAQUE);
			assertTrue(!none.alphaTest(), "with the switch off, the rule leaves the test out on planned terrain");
			assertEquals(0f, none.alphaTestRef(), "the reference is the same in both arms");
			assertEquals(0, off.stats().lateBuilds(), "the pre-build made every state the plan pass asked for");
		}
	}

	/**
	 * The one case that still splits, and must: the pack's {@code gbuffers_terrain_solid} and
	 * {@code gbuffers_terrain_cutout} ship text the translator refuses, so both terrain rows fall past them to
	 * {@code gbuffers_terrain} — one name on a pipeline with no test and on one with the cut's test, with one vertex
	 * format. (A program that only falls back keeps its own name, so it cannot serve both rows as one name.) The key's
	 * fact keeps the two states apart, and the pre-build names both.
	 */
	@Test
	void oneFallenBackTerrainNameSplitsBetweenSodiumsUncutAndCutTerrain(@TempDir Path dir) throws Exception {
		device();
		registerTerrainFormat();
		List<RenderPipeline> sodium = GbufferPlans.sodiumTerrainPipelines(GbufferFixtures.gamePipelines(),
			TerrainVertexType.INSTANCE.getVertexFormat());
		RenderPipeline solid = sodium.stream()
			.filter(p -> p.getLocation().toString().equals("sodium:pipeline/terrain_solid")).findFirst().orElseThrow();
		RenderPipeline cutout = sodium.stream()
			.filter(p -> p.getLocation().toString().equals("sodium:pipeline/terrain_cutout")).findFirst().orElseThrow();
		assertTrue(solid.getVertexFormatBinding(0) == cutout.getVertexFormatBinding(0), "one vertex format");

		try (HeadlessGpu gpu = new HeadlessGpu()) {
			// The two specific programs carry text the translator refuses, so both rows fall past them to gbuffers_terrain.
			Map<String, String> fragments = new java.util.LinkedHashMap<>();
			fragments.put("gbuffers_terrain", COMPAT_FRAGMENT);
			fragments.put("gbuffers_terrain_solid", BROKEN_FRAGMENT);
			fragments.put("gbuffers_terrain_cutout", BROKEN_FRAGMENT);
			GbufferPlans plans = plans(gpu, dir.resolve("fallen"), fragments, List.of(solid, cutout));
			PackVariant uncut = variant(plans, solid.getLocation().toString(), GbufferPhase.OPAQUE);
			PackVariant cut = variant(plans, cutout.getLocation().toString(), GbufferPhase.OPAQUE);
			assertEquals("gbuffers_terrain", uncut.program(), "the solid row fell past its own program to gbuffers_terrain");
			assertEquals("gbuffers_terrain", cut.program(), "the cutout row fell past its own program too");
			assertTrue(!uncut.alphaTest(), "one name on Sodium's solid terrain: no test");
			assertTrue(cut.alphaTest(), "the same name on Sodium's cutout terrain keeps the cut's test");
			assertEquals(0f, uncut.alphaTestRef(), "its reference is 0, where nothing names a cut");
			assertEquals(0.5f, cut.alphaTestRef(), "the cut pipeline's reference is the game's 0.5");
			assertTrue(uncut.pipeline(true) != cut.pipeline(true),
				"one name, one format, one phase: the key's fact keeps the two states apart");
			assertEquals(0, plans.stats().lateBuilds(), "the pre-build named both facts");
		}
	}

	/**
	 * The hand's rows on Sodium's terrain pipelines: the plan gives the hand kind a row on every location but Distant
	 * Horizons' (which draws no hand), Sodium's terrain pipelines too, so {@code gbuffers_hand} (OPAQUE) and
	 * {@code gbuffers_hand_water} (TRANSLUCENT) have states on both. With the rule the solid pipeline's rows have no
	 * test and the cutout pipeline's have one, so each program keeps two states; with the switch on both pipelines share
	 * one state per program, as before the decision. The pack ships {@code gbuffers_hand} alone, so
	 * {@code gbuffers_hand_water} runs its files under its own name.
	 */
	@Test
	void theHandsTwoProgramsSplitOnSodiumsSolidAndCutoutTerrain(@TempDir Path dir) throws Exception {
		device();
		registerTerrainFormat();
		List<RenderPipeline> sodium = GbufferPlans.sodiumTerrainPipelines(GbufferFixtures.gamePipelines(),
			TerrainVertexType.INSTANCE.getVertexFormat());
		RenderPipeline solid = sodium.stream()
			.filter(p -> p.getLocation().toString().equals("sodium:pipeline/terrain_solid")).findFirst().orElseThrow();
		RenderPipeline cutout = sodium.stream()
			.filter(p -> p.getLocation().toString().equals("sodium:pipeline/terrain_cutout")).findFirst().orElseThrow();
		assertFalse(GbufferPlans.gameCuts(solid), "Sodium's solid terrain names no cut");
		assertEquals(0.5f, GbufferPlans.gameCut(cutout), "Sodium's cutout terrain carries ALPHA_CUTOUT 0.5");
		assertTrue(solid.getVertexFormatBinding(0) == cutout.getVertexFormatBinding(0), "one vertex format");
		List<RenderPipeline> both = List.of(solid, cutout);
		String solidName = solid.getLocation().toString(), cutoutName = cutout.getLocation().toString();
		Map<String, String> pack = Map.of("gbuffers_hand", COMPAT_FRAGMENT);

		try (HeadlessGpu gpu = new HeadlessGpu()) {
			// The rule: each hand program's solid-terrain row has no test, its cutout-terrain row has the cut's test.
			GbufferPlans rule = plans(gpu, dir.resolve("hand-rule"), pack, both);
			for (GbufferPhase phase : new GbufferPhase[] {GbufferPhase.OPAQUE, GbufferPhase.TRANSLUCENT}) {
				PackVariant onSolid = variant(rule, solidName, phase, PassKind.HAND);
				PackVariant onCutout = variant(rule, cutoutName, phase, PassKind.HAND);
				boolean water = phase == GbufferPhase.TRANSLUCENT;
				String name = water ? "gbuffers_hand_water" : "gbuffers_hand";
				assertEquals(name, onSolid.program(), name + " serves the hand's " + phase + " row");
				assertEquals(name, onCutout.program(), name + " serves it on the cutout pipeline too");
				assertTrue(!onSolid.alphaTest(), name + " on Sodium's solid terrain: no test");
				assertTrue(onCutout.alphaTest(), name + " on Sodium's cutout terrain: the cut's test");
				assertEquals(0f, onSolid.alphaTestRef(), name + "'s reference on the solid pipeline is 0");
				assertEquals(0.5f, onCutout.alphaTestRef(), name + "'s reference on the cutout pipeline is 0.5");
				assertTrue(onSolid.pipeline(true) != onCutout.pipeline(true),
					name + ": one format, one phase, two facts — two states");
			}
			assertEquals(0, rule.stats().lateBuilds(), "the pre-build named the hand's states too");

			// The switch: one fact for every pipeline, so one state per hand program, as before the decision.
			GbufferPlans switched = plans(gpu, dir.resolve("hand-switch"), pack, "", both,
				GbufferPlans.Options.foreground(() -> false).withAlphaTestAtZero(true));
			for (GbufferPhase phase : new GbufferPhase[] {GbufferPhase.OPAQUE, GbufferPhase.TRANSLUCENT}) {
				PackVariant onSolid = variant(switched, solidName, phase, PassKind.HAND);
				PackVariant onCutout = variant(switched, cutoutName, phase, PassKind.HAND);
				String name = phase == GbufferPhase.TRANSLUCENT ? "gbuffers_hand_water" : "gbuffers_hand";
				assertTrue(onSolid.alphaTest(), name + " with the switch on: the test on the solid pipeline");
				assertTrue(onCutout.alphaTest(), name + " with the switch on: the test on the cutout pipeline");
				assertEquals(onSolid.pipeline(true), onCutout.pipeline(true),
					name + " with the switch on: one state for both pipelines");
				assertEquals(0f, onSolid.alphaTestRef(), name + "'s reference on the solid pipeline is still 0");
				assertEquals(0.5f, onCutout.alphaTestRef(), name + "'s reference is still the game's cut");
			}
			assertEquals(0, switched.stats().lateBuilds(), "the pre-build named the switch's states too");

			// What the load line shows: the rule's two hand states and two translations more than the switch's.
			assertEquals(switched.stats().pipelines() + 2, rule.stats().pipelines(),
				"the hand costs two states: " + switched.stats().pipelines() + " -> " + rule.stats().pipelines());
			assertEquals(switched.stats().translations() + 2, rule.stats().translations(),
				"the hand costs two translations: " + switched.stats().translations() + " -> "
					+ rule.stats().translations());
		}
	}

	/**
	 * The shadow twin of {@link #oneFallenBackTerrainNameSplitsBetweenSodiumsUncutAndCutTerrain}: the shadow rows name
	 * {@code shadow_solid} for the solid terrain and {@code shadow_cutout} for the cutout terrain, both fall back to
	 * {@code shadow} ({@code GbufferMapping}'s shadow rows), and the pack's own two programs carry text the translator
	 * refuses. So one name, {@code shadow}, serves Sodium's solid terrain (planned, no cut: no test) and its cutout
	 * terrain ({@code ALPHA_CUTOUT} 0.5: the test) under one format — two shadow states, and one with the switch on.
	 */
	@Test
	void oneFallenBackShadowNameSplitsBetweenSodiumsUncutAndCutTerrain(@TempDir Path dir) throws Exception {
		device();
		registerTerrainFormat();
		List<RenderPipeline> sodium = GbufferPlans.sodiumTerrainPipelines(GbufferFixtures.gamePipelines(),
			TerrainVertexType.INSTANCE.getVertexFormat());
		RenderPipeline solid = sodium.stream()
			.filter(p -> p.getLocation().toString().equals("sodium:pipeline/terrain_solid")).findFirst().orElseThrow();
		RenderPipeline cutout = sodium.stream()
			.filter(p -> p.getLocation().toString().equals("sodium:pipeline/terrain_cutout")).findFirst().orElseThrow();
		assertFalse(GbufferPlans.gameCuts(solid), "Sodium's solid terrain names no cut");
		assertEquals(0.5f, GbufferPlans.gameCut(cutout), "Sodium's cutout terrain carries ALPHA_CUTOUT 0.5");
		assertTrue(solid.getVertexFormatBinding(0) == cutout.getVertexFormatBinding(0), "one vertex format");
		List<RenderPipeline> both = List.of(solid, cutout);
		String solidName = solid.getLocation().toString(), cutoutName = cutout.getLocation().toString();
		Map<String, String> pack = new java.util.LinkedHashMap<>();
		pack.put("shadow", COMPAT_FRAGMENT);
		pack.put("shadow_solid", BROKEN_FRAGMENT);
		pack.put("shadow_cutout", BROKEN_FRAGMENT);

		try (HeadlessGpu gpu = new HeadlessGpu()) {
			// The rule: both rows fall past their own programs to shadow, which has no test on the solid pipeline and the
			// cut's test on the cutout pipeline, under one format.
			GbufferPlans rule = plans(gpu, dir.resolve("shadow-fallen"), pack, both);
			PackVariant onSolid = variant(rule, solidName, GbufferPhase.OPAQUE, PassKind.SHADOW);
			PackVariant onCutout = variant(rule, cutoutName, GbufferPhase.OPAQUE, PassKind.SHADOW);
			assertEquals("shadow", onSolid.program(), "the solid row fell past shadow_solid to shadow");
			assertEquals("shadow", onCutout.program(), "the cutout row fell past shadow_cutout to shadow too");
			assertTrue(!onSolid.alphaTest(), "one name on Sodium's solid terrain: no test");
			assertTrue(onCutout.alphaTest(), "the same name on Sodium's cutout terrain keeps the cut's test");
			assertEquals(0f, onSolid.alphaTestRef(), "its reference is 0, where nothing names a cut");
			assertEquals(0.5f, onCutout.alphaTestRef(), "the cut pipeline's reference is the game's 0.5");
			assertTrue(onSolid.pipeline(true) != onCutout.pipeline(true),
				"one name, one format, no blend: the key's fact keeps the two shadow states apart");
			assertEquals(0, rule.stats().lateBuilds(), "the pre-build named both shadow states");

			// The switch: one fact for both pipelines, so one shadow state, as before the decision.
			GbufferPlans switched = plans(gpu, dir.resolve("shadow-switch"), pack, "", both,
				GbufferPlans.Options.foreground(() -> false).withAlphaTestAtZero(true));
			PackVariant switchedSolid = variant(switched, solidName, GbufferPhase.OPAQUE, PassKind.SHADOW);
			PackVariant switchedCutout = variant(switched, cutoutName, GbufferPhase.OPAQUE, PassKind.SHADOW);
			assertTrue(switchedSolid.alphaTest(), "with the switch on, the solid pipeline's shadow draw has the test");
			assertTrue(switchedCutout.alphaTest(), "with the switch on, the cutout pipeline's has it too");
			assertEquals(switchedSolid.pipeline(true), switchedCutout.pipeline(true),
				"with the switch on, one shadow state for both pipelines");
			assertEquals(0, switched.stats().lateBuilds(), "the pre-build named the switch's shadow state");
		}
	}

	private static void device() throws Exception {
		System.setProperty("mcms.metal.mslCache", "false");
		if (RenderSystem.tryGetDevice() == null) {
			RenderSystem.initRenderThread();
			RenderSystem.initRenderer(BackendPassHarness.newDevice());
		}
	}

	/**
	 * Registers the engine's extended terrain format, as production does, so the build resolves Sodium's terrain
	 * pipelines' programs to the terrain layout instead of failing on "no engine layout".
	 */
	private static void registerTerrainFormat() {
		VertexLayoutRegistry.register(TerrainVertexType.INSTANCE.getVertexFormat(), TerrainLayout.layout(0), TERRAIN_FACTS);
	}

	private static final PrologueFacts TERRAIN_FACTS = new PrologueFacts(26, 0, 21, 0, -1);

	/**
	 * Decision 3's "no terrain program splits while a pack's own terrain programs build", checked on Sodium's two
	 * terrain pipelines with a pack that ships no terrain program: each row resolves the program of its own name
	 * ({@code gbuffers_terrain_solid}, {@code gbuffers_terrain_cutout}), which runs the files of {@code gbuffers_basic}
	 * through the fallback chain ({@code terrain}, {@code textured_lit}, {@code textured}, {@code basic}), so the two
	 * states differ in the program name as well as in the fact, and the fact never decides between two draws of one name
	 * here. The facts are still what the rule says: no test on the uncut terrain, the test under the cut.
	 */
	@Test
	void sodiumsTwoTerrainRowsResolveTheirOwnProgramsSoNoProgramSplits(@TempDir Path dir) throws Exception {
		device();
		registerTerrainFormat();
		List<RenderPipeline> sodium = GbufferPlans.sodiumTerrainPipelines(GbufferFixtures.gamePipelines(),
			TerrainVertexType.INSTANCE.getVertexFormat());
		RenderPipeline solid = sodium.stream()
			.filter(p -> p.getLocation().toString().equals("sodium:pipeline/terrain_solid")).findFirst().orElseThrow();
		RenderPipeline cutout = sodium.stream()
			.filter(p -> p.getLocation().toString().equals("sodium:pipeline/terrain_cutout")).findFirst().orElseThrow();
		assertFalse(GbufferPlans.gameCuts(solid), "Sodium's solid terrain names no cut");
		assertEquals(0.5f, GbufferPlans.gameCut(cutout), "Sodium's cutout terrain carries ALPHA_CUTOUT 0.5");
		assertEquals(solid.getPrimitiveTopology(), cutout.getPrimitiveTopology(), "same topology");
		assertTrue(solid.getVertexFormatBinding(0) == cutout.getVertexFormatBinding(0), "same vertex format");

		try (HeadlessGpu gpu = new HeadlessGpu()) {
			// No terrain program in the pack: each row keeps its own name and runs the files of gbuffers_basic.
			GbufferPlans plans = plans(gpu, dir.resolve("terrain-rows"), programs(COMPAT_FRAGMENT),
				List.of(solid, cutout));
			PackVariant uncut = variant(plans, solid.getLocation().toString(), GbufferPhase.OPAQUE);
			PackVariant cut = variant(plans, cutout.getLocation().toString(), GbufferPhase.OPAQUE);
			assertEquals("gbuffers_terrain_solid", uncut.program(), "the solid row keeps its own program name");
			assertEquals("gbuffers_terrain_cutout", cut.program(), "the cutout row keeps its own program name");
			assertTrue(!uncut.alphaTest(), "on Sodium's solid terrain the rule leaves the test out");
			assertTrue(cut.alphaTest(), "on Sodium's cutout terrain the cut keeps it");
			assertEquals(0f, uncut.alphaTestRef(), "its reference is 0, where nothing names a cut");
			assertEquals(0.5f, cut.alphaTestRef(), "the cut pipeline's reference is the game's 0.5");
			assertEquals(0, plans.stats().lateBuilds(), "the pre-build named both");
		}
	}

	/** Sodium's solid terrain pipeline, as the build makes it for the game's own ({@code sodium:pipeline/terrain_solid}). */
	private static RenderPipeline sodiumSolidTerrain() {
		return GbufferPlans.sodiumTerrainPipelines(GbufferFixtures.gamePipelines(),
			TerrainVertexType.INSTANCE.getVertexFormat()).stream()
			.filter(p -> p.getLocation().toString().equals("sodium:pipeline/terrain_solid")).findFirst().orElseThrow();
	}

	/** The pack's two programs: the gbuffers one the entity rows resolve, and the last fallback of every gbuffers chain. */
	private static Map<String, String> programs(String fragment) {
		return Map.of("gbuffers_entities", fragment, "gbuffers_basic", fragment);
	}

	/** The same pack plus the two shadow programs the shadow rows resolve ({@code shadow_entities}, then {@code shadow}). */
	private static Map<String, String> withShadow(Map<String, String> programs) {
		Map<String, String> all = new java.util.LinkedHashMap<>(programs);
		all.put("shadow_entities", programs.get("gbuffers_entities"));
		all.put("shadow", programs.get("gbuffers_entities"));
		return all;
	}

	private static GbufferPlans plans(HeadlessGpu gpu, Path pack, Map<String, String> fragments, List<RenderPipeline> pipelines)
			throws Exception {
		return plans(gpu, pack, fragments, "", pipelines, GbufferPlans.Options.foreground(() -> false));
	}

	private static GbufferPlans plans(HeadlessGpu gpu, Path pack, Map<String, String> fragments, String properties,
			List<RenderPipeline> pipelines) throws Exception {
		return plans(gpu, pack, fragments, properties, pipelines, GbufferPlans.Options.foreground(() -> false));
	}

	private static GbufferPlans plans(HeadlessGpu gpu, Path pack, Map<String, String> fragments, String properties,
			List<RenderPipeline> pipelines, GbufferPlans.Options options) throws Exception {
		return plans(gpu, pack, fragments, properties, pipelines, options, false);
	}

	private static GbufferPlans plans(HeadlessGpu gpu, Path pack, Map<String, String> fragments, String properties,
			List<RenderPipeline> pipelines, GbufferPlans.Options options, boolean distantHorizons) throws Exception {
		Path shaders = Files.createDirectories(pack.resolve("shaders"));
		Files.writeString(shaders.resolve("shaders.properties"), properties);
		for (Map.Entry<String, String> program : fragments.entrySet()) {
			Files.writeString(shaders.resolve(program.getKey() + ".vsh"), VERTEX);
			Files.writeString(shaders.resolve(program.getKey() + ".fsh"), program.getValue());
		}
		PackModel model;
		try (PackSource source = PackSource.open(pack)) {
			model = PackModel.load(source, StandardMacros.engine(distantHorizons), "en_us", new Properties());
		}
		assertTrue(model.problems().isEmpty(), "the pack must load clean: " + model.problems());
		DimensionPrograms dimension = model.rootFolder();
		// Only the two pipelines under test, so the states counted are theirs alone.
		return GbufferPlans.build(gpu.context(), model, dimension, CustomUniforms.of(model), dimension.union().colorFormats(),
			pipelines, copy -> null, options);
	}

	/** A {@code dh_} pack variant: DH's pipelines sit in the DISTANT phase and the TRANSLUCENT phase. */
	private static PackVariant dhVariant(GbufferPlans plans, String pipeline) {
		GbufferPhase phase = pipeline.endsWith(DistantPipelines.OPAQUE) ? GbufferPhase.DISTANT : GbufferPhase.TRANSLUCENT;
		GbufferPlans.Variant variant = plans.planOf(pipeline).variant(PassKind.GBUFFERS, phase,
			GbufferMapping.Domain.ENTITY);
		assertTrue(variant instanceof PackVariant, pipeline + " draws no pack program: " + variant);
		return (PackVariant) variant;
	}

	private static PackVariant variant(GbufferPlans plans, String pipeline, GbufferPhase phase) {
		return variant(plans, pipeline, phase, PassKind.GBUFFERS);
	}

	private static PackVariant variant(GbufferPlans plans, String pipeline, GbufferPhase phase, PassKind kind) {
		GbufferPlans.Variant variant = plans.planOf(pipeline).variant(kind, phase, GbufferMapping.Domain.ENTITY);
		assertTrue(variant instanceof PackVariant, pipeline + " draws no pack program: " + variant);
		return (PackVariant) variant;
	}
}
