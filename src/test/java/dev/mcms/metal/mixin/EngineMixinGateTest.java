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
			"EngineGameRendererMixin", "SodiumEngineStartMixin",
			"DistantHorizonsRenderApiMixin", "DistantHorizonsShadeMixin",
			"DistantHorizons34TerrainRenderMixin"
		}) {
			assertFalse(McmsMetalMixinPlugin.mixinApplies(name, "0.9.4", "3.4.0", true, true, false),
				name + " must not apply when Metal is blocked or disabled (DH 3.4.0)");
			assertFalse(McmsMetalMixinPlugin.mixinApplies(name, "0.9.4", "3.4.1", true, true, false),
				name + " must not apply when Metal is blocked or disabled (DH 3.4.1)");
		}
	}

	@Test
	void distantHorizonsRenderApiDecoupledFromEngineVersionPin() {
		assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsRenderApiMixin", "0.9.4", "3.3.5", true, true, true));
		assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsRenderApiMixin", "0.9.4", "3.5.0", true, true, true));
		assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsRenderApiMixin", "0.9.4", null, true, false, true));
		assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsRenderApiMixin", "0.9.4", "3.4.1", true, false, true));
		assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsShadeMixin", "0.9.4", "3.4.1+mc26.4", true, true, true));
		assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsShadeMixin", "0.9.4", "3.3.5", true, true, true));
	}

	@Test
	void distantHorizonsEngineMixinsSelectVersionSpecificTerrainRenderHook() {
		for (String dh34 : new String[] {"3.4.0", "3.4.0+mc26.3", "3.4.1", "3.4.1+mc26.4"}) {
			assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizons34TerrainRenderMixin", "0.9.4", dh34, true, true, true));
			assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsShadeMixin", "0.9.4", dh34, true, true, true));
			assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsRenderApiMixin", "0.9.4", dh34, true, true, true));
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizons34TerrainRenderMixin", "0.9.4", dh34, true, false, true));
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsShadeMixin", "0.9.4", dh34, true, false, true));
		}
		for (String dh35 : new String[] {"3.5.0", "3.5.0+mc26.4.1"}) {
			assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizons35TerrainRenderMixin", "0.9.4", dh35, true, true, true));
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizons34TerrainRenderMixin", "0.9.4", dh35, true, true, true));
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsDrawOffsetMixin", "0.9.4", dh35, true, true, true));
			for (String shared : new String[] {"DistantHorizonsShadeMixin", "DistantHorizonsClientApiMixin", "DistantHorizonsNearClipMixin",
					"DistantHorizonsFarClipMixin", "DistantHorizonsRenderApiMixin"}) {
				assertTrue(McmsMetalMixinPlugin.mixinApplies(shared, "0.9.4", dh35, true, true, true), shared + " on " + dh35);
			}
		}
		for (String other : new String[] {"3.3.4", "3.4.0", "3.4.1+mc26.4", "3.4.2", "3.5.1"}) {
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizons35TerrainRenderMixin", "0.9.4", other, true, true, true), other);
		}
		for (String unsupported : new String[] {"3.3.4", "3.3.5", "3.4.2", "3.5.1"}) {
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizons34TerrainRenderMixin", "0.9.4", unsupported, true, true, true));
			assertFalse(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsShadeMixin", "0.9.4", unsupported, true, true, true));
			assertTrue(McmsMetalMixinPlugin.mixinApplies("DistantHorizonsRenderApiMixin", "0.9.4", unsupported, true, true, true));
		}
	}

	@Test
	void theHiddenEffectHooksApplyOnlyToTheReleasesTheyWereCheckedOn() {
		for (String name : new String[] {"DistantHorizonsHiddenSsaoMixin", "DistantHorizonsHiddenFogMixin",
			"DistantHorizonsHiddenAntiAliasMixin", "DistantHorizonsHiddenFadeMixin"}) {
			assertTrue(McmsMetalMixinPlugin.mixinApplies(name, "0.9.4", "3.4.1", true, true, true), name);
			assertTrue(McmsMetalMixinPlugin.mixinApplies(name, "0.9.4", "3.4.1+mc26.4", true, true, true), name);
			assertTrue(McmsMetalMixinPlugin.mixinApplies(name, "0.9.4", "3.5.0", true, true, true), name);
			for (String other : new String[] {"3.3.4", "3.4.0", "3.4.0+mc26.3", "3.4.2", "3.5.1"}) {
				assertFalse(McmsMetalMixinPlugin.mixinApplies(name, "0.9.4", other, true, true, true), name + " on " + other);
			}
			assertFalse(McmsMetalMixinPlugin.mixinApplies(name, "0.9.4", null, true, false, true), name + " without DH");
			assertFalse(McmsMetalMixinPlugin.mixinApplies(name, "0.9.4", "3.4.1", true, true, false), name + " without Metal");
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
