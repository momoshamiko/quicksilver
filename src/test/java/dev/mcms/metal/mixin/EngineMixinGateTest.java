// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.mixin;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The gate of the shader engine's own mixins ({@link McmsMetalMixinPlugin#engineMixinApplies}, plan.md E4): every
 * {@code Engine*} hook applies, and the Sodium hooks only on ADR 0007's allow-list. The plugin asks Sodium's release word;
 * these cases pass the answer in.
 */
class EngineMixinGateTest {

	@Test
	void theEnginesOwnHooksApplyWithOrWithoutSodium() {
		for (String name : new String[] {"EngineLevelClearMixin", "EngineLevelPhaseMixin", "EngineLevelTransparencyMixin",
			"EngineHandGameRendererMixin", "EngineGameRendererMixin", "EngineResourceReloadMixin",
			"EngineSubmitItemFeatureRendererMixin", "EngineSubmitNodeCollectionMixin", "EngineSubmitStagedVertexBufferMixin"}) {
			assertTrue(McmsMetalMixinPlugin.engineMixinApplies(name, null), name + " without Sodium");
			assertTrue(McmsMetalMixinPlugin.engineMixinApplies(name, "0.9.3-beta.5"), name + " with Sodium");
		}
	}

	@Test
	void theSodiumHooksApplyOnlyOnTheAllowList() {
		assertTrue(McmsMetalMixinPlugin.engineMixinApplies("SodiumEngineStartMixin", "0.9.3-beta.1"));
		assertTrue(McmsMetalMixinPlugin.engineMixinApplies("SodiumEngineGlobalUniformsMixin", "0.9.3-beta.5"));
		assertTrue(McmsMetalMixinPlugin.engineMixinApplies("SodiumEngineGlobalUniformsMixin", "0.9.3+mc26.3"));
		assertTrue(McmsMetalMixinPlugin.engineMixinApplies("SodiumEngineStartMixin", "0.9.4-beta.3"));
		assertTrue(McmsMetalMixinPlugin.engineMixinApplies("SodiumEngineGlobalUniformsMixin", "0.9.4-beta.3+mc26.3"));
		assertTrue(McmsMetalMixinPlugin.engineMixinApplies("SodiumEngineStartMixin", "0.9.4"));
		assertTrue(McmsMetalMixinPlugin.engineMixinApplies("SodiumEngineGlobalUniformsMixin", "0.9.4+mc26.3"));
		assertTrue(McmsMetalMixinPlugin.engineMixinApplies("SodiumEngineStartMixin", "0.9.3-beta.1+mc26.3"),
			"the build part after + does not decide");
		assertTrue(McmsMetalMixinPlugin.engineMixinApplies("SodiumEngineSectionGraphVersionMixin", "0.9.3"),
			"the section graph version hook follows the Sodium allow-list");
		assertTrue(McmsMetalMixinPlugin.engineMixinApplies("SodiumEngineSectionGraphVersionMixin", "0.9.4-beta.3"));
		assertTrue(McmsMetalMixinPlugin.engineMixinApplies("SodiumEngineSectionGraphVersionMixin", "0.9.4"));
		assertTrue(McmsMetalMixinPlugin.engineMixinApplies("SodiumEngineSectionGraphVersionMixin", "0.9.3-beta.1"));
		assertFalse(McmsMetalMixinPlugin.engineMixinApplies("SodiumEngineSectionGraphVersionMixin", "0.9.4-beta.2"),
			"an unchecked 0.9.4 prerelease keeps the engine's Sodium hooks off");
		assertFalse(McmsMetalMixinPlugin.engineMixinApplies("SodiumEngineSectionGraphVersionMixin", "0.10.0"),
			"an unchecked release keeps the section graph version hook off");
		assertFalse(McmsMetalMixinPlugin.engineMixinApplies("SodiumEngineStartMixin", "0.9.3-beta.2"),
			"an unchecked release keeps the engine's Sodium hooks off");
		assertFalse(McmsMetalMixinPlugin.engineMixinApplies("SodiumEngineStartMixin", null),
			"without Sodium there is nothing to hook");
		for (String allowed : new String[] {"0.9.3-beta.1", "0.9.3-beta.1+mc26.3", "0.9.3-beta.5", "0.9.3-beta.5+mc26.3",
				"0.9.3", "0.9.3+mc26.3", "0.9.4-beta.3", "0.9.4-beta.3+mc26.3", "0.9.4", "0.9.4+mc26.3"}) {
			assertTrue(McmsMetalMixinPlugin.engineMixinApplies("SodiumEngineShaderChunkRendererMixin", allowed),
				"ShaderChunkRenderer cache reset hook applies on allowed Sodium " + allowed);
			assertTrue(McmsMetalMixinPlugin.mixinApplies("SodiumEngineShaderChunkRendererMixin", allowed, null, true, false, true),
				"ShaderChunkRenderer cache reset hook applies through mixinApplies on allowed Sodium " + allowed);
		}
		for (String disallowed : new String[] {"0.9.3-beta.2", "0.9.4-beta.2", "0.10.0", null}) {
			assertFalse(McmsMetalMixinPlugin.engineMixinApplies("SodiumEngineShaderChunkRendererMixin", disallowed),
				"ShaderChunkRenderer cache reset hook stays off on disallowed Sodium " + disallowed);
			assertFalse(McmsMetalMixinPlugin.mixinApplies("SodiumEngineShaderChunkRendererMixin", disallowed, null, true, false, true),
				"ShaderChunkRenderer cache reset hook stays off through mixinApplies on disallowed Sodium " + disallowed);
		}
	}

	@Test
	void namesThatAreNotTheEnginesOwnGetFalse() {
		assertFalse(McmsMetalMixinPlugin.engineMixinApplies("SodiumDrawBackendMixin", "0.9.3-beta.1"));
		assertFalse(McmsMetalMixinPlugin.engineMixinApplies("DistantHorizonsShadeMixin", "0.9.3-beta.1"));
	}

	@Test
	void allMixinsStayOffWhenMetalIsUnavailableOrDisabled() {
		for (String name : new String[] {
			"PreferredGraphicsApiMixin", "SodiumDrawBackendMixin", "SodiumSharedArenaMixin",
			"EngineGameRendererMixin", "SodiumEngineStartMixin", "SodiumEngineShaderChunkRendererMixin",
			"DistantHorizonsRenderApiMixin", "DistantHorizonsShadeMixin",
			"DistantHorizonsTerrainRenderMixin", "DistantHorizons34TerrainRenderMixin"
		}) {
			assertFalse(McmsMetalMixinPlugin.mixinApplies(name, "0.9.3-beta.1", "3.3.4", true, true, false),
				name + " must not apply when Metal is blocked or disabled (DH 3.3.4)");
			assertFalse(McmsMetalMixinPlugin.mixinApplies(name, "0.9.3", "3.4.0", true, true, false),
				name + " must not apply when Metal is blocked or disabled (DH 3.4.0)");
			assertFalse(McmsMetalMixinPlugin.mixinApplies(name, "0.9.3", "3.4.1", true, true, false),
				name + " must not apply when Metal is blocked or disabled (DH 3.4.1)");
		}
	}

	@Test
	void distantHorizonsRenderApiDecoupledFromEngineVersionPin() {
		assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsRenderApiMixin", "0.9.3-beta.1", "3.3.5", true, true, true));
		assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsRenderApiMixin", "0.9.3", "3.5.0", true, true, true));
		assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsRenderApiMixin", "0.9.3-beta.1", null, true, false, true));
		assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsRenderApiMixin", "0.9.3", "3.4.0", true, false, true));
		assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsShadeMixin", "0.9.3-beta.1", "3.3.4+mc26.3", true, true, true));
		assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsShadeMixin", "0.9.3-beta.1", "3.3.5", true, true, true));
	}

	@Test
	void distantHorizonsEngineMixinsSelectVersionSpecificTerrainRenderHook() {
		for (String dh334 : new String[] {"3.3.4", "3.3.4+mc26.3"}) {
			assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsTerrainRenderMixin", "0.9.3", dh334, true, true, true));
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizons34TerrainRenderMixin", "0.9.3", dh334, true, true, true));
			assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsShadeMixin", "0.9.3", dh334, true, true, true));
			assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsRenderApiMixin", "0.9.3", dh334, true, true, true));
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsTerrainRenderMixin", "0.9.3", dh334, true, false, true));
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsShadeMixin", "0.9.3", dh334, true, false, true));
		}
		for (String dh34 : new String[] {"3.4.0", "3.4.0+mc26.3", "3.4.1", "3.4.1+mc26.3"}) {
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsTerrainRenderMixin", "0.9.3", dh34, true, true, true));
			assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizons34TerrainRenderMixin", "0.9.3", dh34, true, true, true));
			assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsShadeMixin", "0.9.3", dh34, true, true, true));
			assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsRenderApiMixin", "0.9.3", dh34, true, true, true));
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizons34TerrainRenderMixin", "0.9.3", dh34, true, false, true));
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsShadeMixin", "0.9.3", dh34, true, false, true));
		}
		for (String dh35 : new String[] {"3.5.0", "3.5.0+mc26.3"}) {
			assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizons35TerrainRenderMixin", "0.9.3", dh35, true, true, true));
			for (String older : new String[] {"DistantHorizonsTerrainRenderMixin", "DistantHorizons34TerrainRenderMixin",
					"DistantHorizonsDrawOffsetMixin"}) {
				assertFalse(McmsMetalMixinPlugin.mixinApplies(older, "0.9.3", dh35, true, true, true), older + " on " + dh35);
			}
			for (String shared : new String[] {"DistantHorizonsShadeMixin", "DistantHorizonsClientApiMixin", "DistantHorizonsNearClipMixin",
					"DistantHorizonsFarClipMixin", "DistantHorizonsRenderApiMixin"}) {
				assertTrue(McmsMetalMixinPlugin.mixinApplies(shared, "0.9.3", dh35, true, true, true), shared + " on " + dh35);
			}
		}
		for (String older : new String[] {"3.3.4", "3.4.0", "3.4.1+mc26.3"}) {
			assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsDrawOffsetMixin", "0.9.3", older, true, true, true), older);
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizons35TerrainRenderMixin", "0.9.3", older, true, true, true), older);
		}
		for (String unsupported : new String[] {"3.3.5", "3.4.2", "3.5.1"}) {
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizons35TerrainRenderMixin", "0.9.3", unsupported, true, true, true));
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsDrawOffsetMixin", "0.9.3", unsupported, true, true, true));
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsTerrainRenderMixin", "0.9.3", unsupported, true, true, true));
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizons34TerrainRenderMixin", "0.9.3", unsupported, true, true, true));
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsShadeMixin", "0.9.3", unsupported, true, true, true));
			assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsRenderApiMixin", "0.9.3", unsupported, true, true, true));
		}
	}

	@Test
	void optionalSodiumArenaLeakMixinsAreGatedToCheckedReleases() {
		assertTrue(McmsMetalMixinPlugin.mixinApplies("SodiumSharedArenaMixin", "0.9.3-beta.1", null, true, false, true));
		assertTrue(McmsMetalMixinPlugin.mixinApplies("SodiumSingleOwnerArenaMixin", "0.9.3-beta.5", null, true, false, true));
		assertFalse(McmsMetalMixinPlugin.mixinApplies("SodiumSharedArenaMixin", "0.9.3+mc26.3", null, true, false, true),
			"Sodium 0.9.3 fixed the BufferArena debug texture leak upstream (ADR 0009)");
		assertFalse(McmsMetalMixinPlugin.mixinApplies("SodiumSingleOwnerArenaMixin", "0.9.3", null, true, false, true));
		assertFalse(McmsMetalMixinPlugin.mixinApplies("SodiumBufferArenaAccessor", "0.9.3", null, true, false, true));
		assertTrue(McmsMetalMixinPlugin.mixinApplies("SodiumSharedArenaMixin", "0.9.3-alpha.1", null, true, false, true));
		assertTrue(McmsMetalMixinPlugin.mixinApplies("SodiumBufferArenaAccessor", "0.9.3-beta.2", null, true, false, true));
		assertTrue(McmsMetalMixinPlugin.mixinApplies("SodiumSingleOwnerArenaMixin", "0.9.3-beta.3", null, true, false, true));
		assertTrue(McmsMetalMixinPlugin.mixinApplies("SodiumSharedArenaMixin", "0.9.3-beta.4+mc26.3", null, true, false, true));
		assertFalse(McmsMetalMixinPlugin.mixinApplies("SodiumSharedArenaMixin", "0.9.3-beta.1", null, false, false, true),
			"without Sodium loaded there is no BufferArena to release");
		assertFalse(McmsMetalMixinPlugin.mixinApplies("SodiumSharedArenaMixin", "0.9.4+mc26.3", null, true, false, true));
		assertFalse(McmsMetalMixinPlugin.mixinApplies("SodiumSingleOwnerArenaMixin", "0.9.4", null, true, false, true));
		assertFalse(McmsMetalMixinPlugin.mixinApplies("SodiumBufferArenaAccessor", "0.9.4", null, true, false, true));
		assertFalse(McmsMetalMixinPlugin.mixinApplies("SodiumSharedArenaMixin", "0.9.4-beta.3+mc26.3", null, true, false, true));
		assertFalse(McmsMetalMixinPlugin.mixinApplies("SodiumSingleOwnerArenaMixin", "0.9.4-beta.3", null, true, false, true));
		assertFalse(McmsMetalMixinPlugin.mixinApplies("SodiumBufferArenaAccessor", "0.9.4-beta.3", null, true, false, true));
		assertTrue(McmsMetalMixinPlugin.mixinApplies("SodiumDrawBackendMixin", "0.9.3", null, true, false, true));
		assertTrue(McmsMetalMixinPlugin.mixinApplies("SodiumDrawBackendMixin", "0.9.4-beta.3+mc26.3", null, true, false, true));
		assertTrue(McmsMetalMixinPlugin.mixinApplies("SodiumDrawBackendMixin", "0.9.4+mc26.3", null, true, false, true));
		assertTrue(McmsMetalMixinPlugin.mixinApplies("SodiumDrawBackendMixin", "0.9.4", null, true, false, true));
	}
}
