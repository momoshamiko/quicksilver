// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.terrain;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.storage.SectionStorage;
import dev.mcms.shaders.pack.ConstValue;
import dev.mcms.shaders.runtime.shadow.ShadowCamera;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * ADR 0011 rule 6's failure isolation, through the real {@link ShadowTerrain#buildOcclusion}: a throwing section storage (the
 * cull's own lookup) must not escape the light's build, must latch the cull off for the rest of the set without detaching the
 * light's lists (which is what a failed shadow step would do), and {@code attach}/{@code detach} must reset the latch.
 *
 * <p>{@code buildOcclusion} is the package-private seam {@code build} calls; the full {@code build} needs a GPU renderer and
 * a Sodium traversal, so the test drives the guard itself with a real camera and real storages.
 */
class ShadowTerrainOcclusionFailureTest {

	@AfterEach
	void restore() {
		System.clearProperty("mcms.shaders.shadowCasterCull");
		ShadowTerrain.get().detach();
	}

	@Test
	void aThrowingStorageLatchesTheCullOffAndLeavesTheLightAttached() {
		ShadowTerrain light = ShadowTerrain.get();
		light.detach();
		light.attach(camera(), true);
		assertFalse(light.occlusionFailed(), "a fresh attach has no failure");

		assertDoesNotThrow(() -> light.buildOcclusion(camera(), new ThrowingStorage(), null, -4, 4, 0.0, 0.0, 0.0),
			"the fill's throw must not escape the light's build");
		assertTrue(light.occlusionFailed(), "the cull is latched off for the rest of the set");
		assertFalse(light.occlusionActive(), "and it answers no section");
		assertTrue(light.attached(), "the light's lists stay attached: the shadow step did not fail");
	}

	@Test
	void aValidStorageAfterTheFailureStaysLatchedOff() {
		ShadowTerrain light = ShadowTerrain.get();
		light.detach();
		light.attach(camera(), true);
		light.buildOcclusion(camera(), new ThrowingStorage(), null, -4, 4, 0.0, 0.0, 0.0);

		light.buildOcclusion(camera(), validStorage(), null, -4, 4, 0.0, 0.0, 0.0);
		assertTrue(light.occlusionFailed(), "the latch stays set for the rest of the set");
		assertFalse(light.occlusionActive(), "a later valid build does not retry the cull");
	}

	@Test
	void attachingAgainResetsTheLatchAndTheCullRuns() {
		ShadowTerrain light = ShadowTerrain.get();
		light.detach();
		light.attach(camera(), true);
		light.buildOcclusion(camera(), new ThrowingStorage(), null, -4, 4, 0.0, 0.0, 0.0);
		assertTrue(light.occlusionFailed());

		light.attach(camera(), true);  // a new set: the latch resets
		assertFalse(light.occlusionFailed(), "attach clears the failure latch");
		light.buildOcclusion(camera(), validStorage(), null, -4, 4, 0.0, 0.0, 0.0);
		assertFalse(light.occlusionFailed(), "the valid build did not fail");
		assertTrue(light.occlusionActive(), "the cull runs again on the new set");
	}

	@Test
	void detachingClearsTheLatchAndTheCull() {
		ShadowTerrain light = ShadowTerrain.get();
		light.detach();
		light.attach(camera(), true);
		light.buildOcclusion(camera(), new ThrowingStorage(), null, -4, 4, 0.0, 0.0, 0.0);
		assertTrue(light.occlusionFailed());

		light.detach();
		assertFalse(light.occlusionFailed(), "detach clears the failure latch");
		assertFalse(light.occlusionActive(), "and the cull with it");
		assertFalse(light.attached(), "the light is detached");
	}

	@Test
	void theCasterCullSwitchIsReadFromItsProperty() {
		assertTrue(ShadowTerrain.casterCullEnabled(), "on by default");
		System.setProperty("mcms.shaders.shadowCasterCull", "false");
		assertFalse(ShadowTerrain.casterCullEnabled(), "the map-view switch turns the caster cull off");
		System.setProperty("mcms.shaders.shadowCasterCull", "true");
		assertTrue(ShadowTerrain.casterCullEnabled());
	}

	private static ShadowCamera camera() {
		Map<String, ConstValue> constants = new HashMap<>();
		constants.put("shadowDistance", ConstValue.parse("float", "140").orElseThrow());
		ShadowCamera camera = new ShadowCamera();
		camera.configure(ShadowCamera.Settings.of(constants, 0f));
		camera.update(0.0, 0.0, 0.0, 0.05f, 0.9987f, 0f);
		return camera;
	}

	/** A storage of pure-air sections, so a valid build lights the boundary cells and turns the cull on. */
	private static SectionStorage validStorage() {
		ShadowFixture world = new ShadowFixture(-4, 4, -4, 4, -1, 1);
		world.fill(ShadowFixture.air());
		return world.storage();
	}

	/** A storage whose consistent lookup always throws, as a broken Sodium state would. */
	private static final class ThrowingStorage implements SectionStorage {
		@Override
		public RenderSection getConsistent(long key) {
			throw new IllegalStateException("the storage refused");
		}

		@Override
		public RenderSection getCurrent(long key) {
			throw new IllegalStateException("the storage refused");
		}

		@Override
		public boolean hasSectionConsistent(long key) {
			return false;
		}

		@Override
		public void queuePut(long key, RenderSection section) {
			throw new UnsupportedOperationException();
		}

		@Override
		public RenderSection queueRemove(long key) {
			throw new UnsupportedOperationException();
		}

		@Override
		public void deleteAll() {
			throw new UnsupportedOperationException();
		}

		@Override
		public int size() {
			return 0;
		}

		@Override
		public void startSafeReadPhase() {
		}

		@Override
		public void endSafeReadPhase() {
		}

		@Override
		public String getDebugInfo() {
			return "throwing";
		}
	}
}
