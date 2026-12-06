// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Failure toast readiness, message shortening and deferred display through {@link Engine#frameStart}: a startup failure
 * must wait until the game finishes loading its language files and closes the loading overlay, then show once, and be
 * cleared if shaders turn off or the selected pack changes before it can appear.
 */
class FailureToastTest {

	private record Shown(String pack, String reason) {
	}

	@AfterEach
	void cleanUp() {
		System.clearProperty("mcms.shaders");
		System.clearProperty("mcms.shaders.pack");
	}

	@Test
	void readyRequiresGameLoadFinishedAndNoOverlay() {
		assertFalse(FailureToast.ready(false, true));
		assertFalse(FailureToast.ready(false, false));
		assertFalse(FailureToast.ready(true, true));
		assertTrue(FailureToast.ready(true, false));
		assertFalse(FailureToast.ready(null));
	}

	@Test
	void shortenedKeepsStrippedFirstLineAndCapsAt160Characters() {
		assertEquals("Sodium 0.9.4 is not allowed", FailureToast.shortened("  Sodium 0.9.4 is not allowed  "));
		assertEquals("first line", FailureToast.shortened("  first line  \nsecond line\nthird line"));
		String exact = "a".repeat(160);
		assertEquals(exact, FailureToast.shortened(exact));
		String longReason = "b".repeat(200) + "\nsecond line";
		String shortened = FailureToast.shortened(longReason);
		assertEquals(160, shortened.length());
		assertEquals("b".repeat(157) + "...", shortened);
	}

	@Test
	void deferredFailureToastWaitsAcrossFramesThenShowsOnce() {
		System.setProperty("mcms.shaders", "on");
		System.setProperty("mcms.shaders.pack", "ExamplePack.zip");
		Engine engine = new Engine();
		AtomicBoolean ready = new AtomicBoolean(false);
		List<Shown> shown = new ArrayList<>();
		String reason = "Sodium 0.9.4-beta.9 is not on the engine's allow-list (ADR 0007)";
		engine.setDeviceReadyForTest(() -> true);
		engine.setSodiumRefusalForTest(() -> reason);
		engine.setToastForTest((mc, pack, why) -> shown.add(new Shown(pack, why)), mc -> ready.get());
		try {
			// Initial failure during startup loading screen: state turns FAILED, no toast yet.
			engine.frameStart(null, null, 0f);
			assertEquals(Engine.State.FAILED, engine.state());
			assertEquals("ExamplePack.zip", engine.packName());
			assertEquals(reason, engine.failureReason());
			assertEquals(0, shown.size());

			// Multiple frames while the loading overlay is still up: releaseAfterFailure keeps state/reason intact, still no toast.
			for (int i = 0; i < 4; i++) {
				engine.frameStart(null, null, 0f);
			}
			assertEquals(Engine.State.FAILED, engine.state());
			assertEquals("ExamplePack.zip", engine.packName());
			assertEquals(reason, engine.failureReason());
			assertEquals(0, shown.size());

			// Loading finishes and overlay closes: the next frame shows the toast once with pack name and reason.
			ready.set(true);
			engine.frameStart(null, null, 0f);
			assertEquals(List.of(new Shown("ExamplePack.zip", reason)), shown);

			// Subsequent frames do not show it again.
			engine.frameStart(null, null, 0f);
			engine.frameStart(null, null, 0f);
			assertEquals(1, shown.size());
		} finally {
			engine.shutdown();
			engine.restoreToastForTest();
			engine.restoreSodiumRefusalForTest();
			engine.restoreDeviceReadyForTest();
		}
	}

	@Test
	void turningShadersOffWhileWaitingClearsTheDeferredToast() {
		System.setProperty("mcms.shaders", "on");
		System.setProperty("mcms.shaders.pack", "BrokenPack.zip");
		Engine engine = new Engine();
		AtomicBoolean ready = new AtomicBoolean(false);
		List<Shown> shown = new ArrayList<>();
		engine.setDeviceReadyForTest(() -> true);
		engine.setSodiumRefusalForTest(() -> "Sodium refused");
		engine.setToastForTest((mc, pack, why) -> shown.add(new Shown(pack, why)), mc -> ready.get());
		try {
			engine.frameStart(null, null, 0f);
			engine.frameStart(null, null, 0f);
			assertEquals(Engine.State.FAILED, engine.state());
			assertEquals(0, shown.size());

			// Player disables shaders before the loading overlay closes.
			System.setProperty("mcms.shaders", "off");
			engine.frameStart(null, null, 0f);
			assertEquals(Engine.State.OFF, engine.state());
			assertNull(engine.packName());
			assertNull(engine.failureReason());

			// Once ready, no stale toast appears for the old pack.
			ready.set(true);
			engine.frameStart(null, null, 0f);
			assertEquals(0, shown.size());
		} finally {
			engine.shutdown();
			engine.restoreToastForTest();
			engine.restoreSodiumRefusalForTest();
			engine.restoreDeviceReadyForTest();
		}
	}

	@Test
	void changingPackWhileWaitingClearsTheOldPacksDeferredToast() {
		System.setProperty("mcms.shaders", "on");
		System.setProperty("mcms.shaders.pack", "OldPack.zip");
		Engine engine = new Engine();
		AtomicBoolean ready = new AtomicBoolean(false);
		AtomicReference<String> refusal = new AtomicReference<>("old pack failure");
		List<Shown> shown = new ArrayList<>();
		engine.setDeviceReadyForTest(() -> true);
		engine.setSodiumRefusalForTest(refusal::get);
		engine.setToastForTest((mc, pack, why) -> shown.add(new Shown(pack, why)), mc -> ready.get());
		try {
			engine.frameStart(null, null, 0f);
			engine.frameStart(null, null, 0f);
			assertEquals(Engine.State.FAILED, engine.state());
			assertEquals(0, shown.size());

			// Selected pack changes before the old pack's deferred toast can appear.
			System.setProperty("mcms.shaders.pack", "NewPack.zip");
			refusal.set("new pack failure");
			ready.set(true);
			engine.frameStart(null, null, 0f);
			// Switching cleared OldPack's deferred failure and started NewPack instead of showing OldPack's toast.
			assertEquals(0, shown.size());
			assertEquals("NewPack.zip", engine.packName());
			assertEquals("new pack failure", engine.failureReason());

			// The next frame shows only NewPack's failure, never OldPack's.
			engine.frameStart(null, null, 0f);
			assertEquals(List.of(new Shown("NewPack.zip", "new pack failure")), shown);
		} finally {
			engine.shutdown();
			engine.restoreToastForTest();
			engine.restoreSodiumRefusalForTest();
			engine.restoreDeviceReadyForTest();
		}
	}
}
