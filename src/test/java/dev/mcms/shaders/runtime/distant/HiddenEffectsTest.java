// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.distant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.mcms.shaders.runtime.distant.HiddenEffects.Effect;
import org.junit.jupiter.api.Test;

/** The per-frame decision to skip Distant Horizons' own screen effects ({@link HiddenEffects}, ADR 0018). */
class HiddenEffectsTest {

	private static final boolean ENGINE_CALL = true;
	private static final boolean DH_CALL = false;

	private static HiddenEffects started(boolean replacesPicture) {
		HiddenEffects effects = new HiddenEffects(true);
		effects.reset();
		effects.terrainStarted(ENGINE_CALL, replacesPicture);
		return effects;
	}

	@Test
	void everyEffectIsSkippedOnceTheTerrainDrawsUnderAReplacedPicture() {
		HiddenEffects effects = started(true);
		for (Effect effect : Effect.values()) {
			assertTrue(effects.skips(effect, ENGINE_CALL), effect.name());
		}
	}

	@Test
	void nothingIsSkippedWhenThePackMayKeepPartOfThePicture() {
		HiddenEffects effects = started(false);
		for (Effect effect : Effect.values()) {
			assertFalse(effects.skips(effect, ENGINE_CALL), effect.name());
			assertFalse(effects.skips(effect, DH_CALL), effect.name());
		}
	}

	@Test
	void nothingIsSkippedInAFrameWhoseTerrainNeverStarted() {
		HiddenEffects effects = started(true);
		effects.reset();  // the next frame: DH refuses, throws, or another mod cancels its draw
		for (Effect effect : Effect.values()) {
			assertFalse(effects.skips(effect, ENGINE_CALL), effect.name());
			assertFalse(effects.skips(effect, DH_CALL), effect.name());
		}
	}

	@Test
	void nothingIsSkippedOnceTheLevelIsDoneUntilTheNextFrame() {
		HiddenEffects effects = started(true);
		effects.levelDone();
		effects.terrainStarted(ENGINE_CALL, true);  // a second level in the same frame
		for (Effect effect : Effect.values()) {
			assertFalse(effects.skips(effect, ENGINE_CALL), effect.name());
			assertFalse(effects.skips(effect, DH_CALL), effect.name());
		}
		effects.reset();
		effects.terrainStarted(ENGINE_CALL, true);
		assertTrue(effects.skips(Effect.SSAO, ENGINE_CALL));
	}

	@Test
	void terrainThatDhDrawsByItselfSkipsNothing() {
		HiddenEffects effects = new HiddenEffects(true);
		effects.reset();
		effects.terrainStarted(DH_CALL, true);
		assertFalse(effects.skips(Effect.SSAO, DH_CALL));
		assertFalse(effects.skips(Effect.VANILLA_FADE, DH_CALL));
	}

	@Test
	void theFirstDecisionOfTheEngineHoldsForItsFrame() {
		// Another mod can have DH draw through its API (ClientApi.renderLodsFromApi) between the engine's opaque and water calls.
		HiddenEffects effects = started(true);
		effects.terrainStarted(DH_CALL, true);
		assertTrue(effects.skips(Effect.FOG, ENGINE_CALL), "after a draw that is not the engine's");
		effects.terrainStarted(ENGINE_CALL, false);
		assertTrue(effects.skips(Effect.VANILLA_FADE, DH_CALL), "after a second engine draw");

		HiddenEffects kept = started(false);
		kept.terrainStarted(ENGINE_CALL, true);
		assertFalse(kept.skips(Effect.VANILLA_FADE, DH_CALL), "effects that ran are not followed by a skipped fade");
	}

	@Test
	void onlyTheFadeIsSkippedOutsideTheEnginesOwnCall() {
		// DH calls the fade itself, from the level renderer; its other effects run inside the terrain call.
		HiddenEffects effects = started(true);
		assertTrue(effects.skips(Effect.VANILLA_FADE, DH_CALL));
		assertFalse(effects.skips(Effect.SSAO, DH_CALL));
		assertFalse(effects.skips(Effect.FOG, DH_CALL));
		assertFalse(effects.skips(Effect.ANTI_ALIAS, DH_CALL));
	}

	@Test
	void theSwitchKeepsEveryEffect() {
		HiddenEffects effects = new HiddenEffects(false);
		effects.reset();
		effects.terrainStarted(ENGINE_CALL, true);
		for (Effect effect : Effect.values()) {
			assertFalse(effects.skips(effect, ENGINE_CALL), effect.name());
		}
	}

	@Test
	void aFrameWhoseCompositeDidNotRunKeepsTheEffectsFromThenOn() {
		HiddenEffects effects = started(true);
		effects.compositeDidNotRun();
		assertTrue(effects.skips(Effect.VANILLA_FADE, DH_CALL), "the decision of a frame does not change inside it");
		effects.reset();
		effects.terrainStarted(ENGINE_CALL, true);
		assertFalse(effects.skips(Effect.SSAO, ENGINE_CALL));
	}

	@Test
	void theFirstAntiAliasThatRunsAgainClearsItsHistoryOnce() {
		HiddenEffects effects = started(true);
		int[] clears = {0};
		effects.beforeAntiAlias(() -> clears[0]++);
		assertEquals(0, clears[0], "nothing was skipped yet: the history is the last frame's");

		assertTrue(effects.skips(Effect.ANTI_ALIAS, ENGINE_CALL));
		effects.reset();  // the frames in between do not make the history fresh
		effects.reset();
		effects.beforeAntiAlias(() -> clears[0]++);
		assertEquals(1, clears[0], "the history is from before the skipped frames");
		effects.beforeAntiAlias(() -> clears[0]++);
		assertEquals(1, clears[0], "the second frame has the first one as its history");
	}

	@Test
	void aClearThatFailedIsTriedAgain() {
		HiddenEffects effects = started(true);
		effects.skips(Effect.ANTI_ALIAS, ENGINE_CALL);
		try {
			effects.beforeAntiAlias(() -> {
				throw new IllegalStateException("no encoder");
			});
		} catch (IllegalStateException expected) {
			// DH's caller handles it
		}
		effects.reset();
		int[] clears = {0};
		effects.beforeAntiAlias(() -> clears[0]++);
		assertEquals(1, clears[0]);
	}

	@Test
	void skippingAnotherEffectLeavesTheHistoryAlone() {
		HiddenEffects effects = started(true);
		effects.skips(Effect.SSAO, ENGINE_CALL);
		effects.skips(Effect.VANILLA_FADE, DH_CALL);
		int[] clears = {0};
		effects.beforeAntiAlias(() -> clears[0]++);
		assertEquals(0, clears[0]);
	}
}
