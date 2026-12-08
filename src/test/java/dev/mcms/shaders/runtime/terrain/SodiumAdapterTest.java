// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.terrain;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.URL;
import java.net.URLClassLoader;
import org.junit.jupiter.api.Test;

/**
 * The per-release adapter's two halves (ADR 0007): the version gate (the build part after {@code +} is stripped, the
 * two allowed releases pass, everything else fails), and the member lookup per release — {@code update} and
 * {@code traverse} exist with the release's own shape. Each jar the build sets ({@code mcms.test.sodium.beta1} and
 * {@code mcms.test.sodium.beta5}) loads through its own child-first loader: the two releases never share a classpath.
 */
class SodiumAdapterTest {

	@Test
	void theVersionGateStripsTheBuildPartAndAllowsTheCheckedReleases() {
		assertTrue(SodiumAdapter.allowedRelease("0.9.3-beta.1+mc26.3"));
		assertTrue(SodiumAdapter.allowedRelease("0.9.3-beta.5+mc26.3"));
		assertTrue(SodiumAdapter.allowedRelease("0.9.3-beta.5"));
		assertTrue(SodiumAdapter.allowedRelease("0.9.3+mc26.3"));
		assertTrue(SodiumAdapter.allowedRelease("0.9.3"));
		assertTrue(SodiumAdapter.allowedRelease("0.9.4-beta.3+mc26.3"));
		assertTrue(SodiumAdapter.allowedRelease("0.9.4-beta.3"));
		assertTrue(SodiumAdapter.allowedRelease("0.9.4+mc26.3"));
		assertTrue(SodiumAdapter.allowedRelease("0.9.4"));
		assertTrue(SodiumAdapter.usesCameraOffsetShape("0.9.4+mc26.3"));
		assertTrue(SodiumAdapter.usesCameraOffsetShape("0.9.4"));
		assertTrue(SodiumAdapter.usesCameraOffsetShape("0.9.4-beta.3+mc26.3"));
		assertTrue(SodiumAdapter.usesCameraOffsetShape("0.9.4-beta.3"));
		assertTrue(SodiumAdapter.usesCameraOffsetShape("0.9.3+mc26.3"));
		assertTrue(SodiumAdapter.usesCameraOffsetShape("0.9.3-beta.5"));
		assertFalse(SodiumAdapter.usesCameraOffsetShape("0.9.3-beta.1"));
		assertTrue(SodiumAdapter.needsArenaLeakWorkaround("0.9.3-beta.1"));
		assertTrue(SodiumAdapter.needsArenaLeakWorkaround("0.9.3-beta.5+mc26.3"));
		assertFalse(SodiumAdapter.needsArenaLeakWorkaround("0.9.3+mc26.3"));
		assertFalse(SodiumAdapter.needsArenaLeakWorkaround("0.9.4-beta.3+mc26.3"));
		assertFalse(SodiumAdapter.needsArenaLeakWorkaround("0.9.4-beta.3"));
		assertFalse(SodiumAdapter.needsArenaLeakWorkaround("0.9.4+mc26.3"));
		assertFalse(SodiumAdapter.needsArenaLeakWorkaround("0.9.4"));
		assertFalse(SodiumAdapter.allowedRelease("0.9.4-beta.2+mc26.3"));
		assertFalse(SodiumAdapter.allowedRelease("0.9.3-beta.2+mc26.3"));
		assertFalse(SodiumAdapter.allowedRelease("0.9.3-beta.4"));
		assertFalse(SodiumAdapter.allowedRelease("0.9.5+mc26.3"));
		assertFalse(SodiumAdapter.allowedRelease("0.10.0"));
		assertFalse(SodiumAdapter.allowedRelease(null));
	}

	@Test
	void theArenaLeakWorkaroundCoversOnlyTheCheckedBuilds() {
		// javap -p -c, 2026-11-23 (results/2026-11-23-arena-bytecode): 0.9.2 and every 0.9.3 prerelease share the arena bytecode.
		for (String release : new String[] {"0.9.2", "0.9.2+mc26.3", "0.9.3-alpha.1", "0.9.3-beta.1", "0.9.3-beta.2", "0.9.3-beta.3",
			"0.9.3-beta.4", "0.9.3-beta.5", "0.9.3-alpha.1+mc26.3", "0.9.3-beta.2+mc26.3"}) {
			assertTrue(SodiumAdapter.needsArenaLeakWorkaround(release), release);
		}
		// Stable 0.9.3 and later share the fixed code; the older lines and the 0.9.2 prereleases were not checked.
		for (String release : new String[] {"0.9.1", "0.8.0", "0.9.2-beta.1", "0.9.3", "0.9.3+mc26.3", "0.9.4", "0.9.4+mc26.3",
			"0.9.4-beta.1", "0.9.4-beta.3", "0.9.4-beta.3+mc26.3", "0.10.0", "0.10.0-alpha.1"}) {
			assertFalse(SodiumAdapter.needsArenaLeakWorkaround(release), release);
		}
		assertFalse(SodiumAdapter.needsArenaLeakWorkaround(null));
		assertFalse(SodiumAdapter.needsArenaLeakWorkaround("beta"), "a word that is not a release gets no workaround");
	}

	@Test
	void the094MembersResolveFromItsJar() throws Exception {
		String jar = System.getProperty("mcms.test.sodium.094");
		assumeTrue(jar != null, "the 0.9.4 jar path was not set");
		try (ChildFirst loader = new ChildFirst("sodium-094", new URL[] { new java.io.File(jar).toURI().toURL() })) {
			SodiumAdapter.Lookup rel = SodiumAdapter.members("0.9.4", loader);
			assertTrue(rel.present(), () -> "lookup failed: " + rel.failure());
			assertFalse(SodiumAdapter.members("0.9.3-beta.1", loader).present());
		}
	}

	@Test
	void the094Beta3MembersResolveFromItsJar() throws Exception {
		String jar = System.getProperty("mcms.test.sodium.094beta3");
		assumeTrue(jar != null, "the 0.9.4-beta.3 jar path was not set");
		try (ChildFirst loader = new ChildFirst("sodium-094beta3", new URL[] { new java.io.File(jar).toURI().toURL() })) {
			SodiumAdapter.Lookup rel = SodiumAdapter.members("0.9.4-beta.3", loader);
			assertTrue(rel.present(), () -> "lookup failed: " + rel.failure());
			assertFalse(SodiumAdapter.members("0.9.3-beta.1", loader).present());
		}
	}

	@Test
	void the093MembersResolveFromItsJar() throws Exception {
		String jar = System.getProperty("mcms.test.sodium.093");
		assumeTrue(jar != null, "the 0.9.3 jar path was not set");
		try (ChildFirst loader = new ChildFirst("sodium-093", new URL[] { new java.io.File(jar).toURI().toURL() })) {
			SodiumAdapter.Lookup rel = SodiumAdapter.members("0.9.3", loader);
			assertTrue(rel.present(), () -> "lookup failed: " + rel.failure());
			assertFalse(SodiumAdapter.members("0.9.3-beta.1", loader).present());
		}
	}

	@Test
	void theBeta5MembersResolveFromItsJar() throws Exception {
		String jar = System.getProperty("mcms.test.sodium.beta5");
		assumeTrue(jar != null, "the beta.5 jar path was not set");
		try (ChildFirst loader = new ChildFirst("sodium-beta5", new URL[] { new java.io.File(jar).toURI().toURL() })) {
			SodiumAdapter.Lookup beta5 = SodiumAdapter.members("0.9.3-beta.5", loader);
			assertTrue(beta5.present(), () -> "lookup failed: " + beta5.failure());
			// The beta.1 shape must NOT resolve on beta.5 classes: that is the NoSuchMethodError the adapter avoids.
			assertFalse(SodiumAdapter.members("0.9.3-beta.1", loader).present());
		}
	}

	@Test
	void theBeta1MembersResolveFromItsJar() throws Exception {
		String jar = System.getProperty("mcms.test.sodium.beta1");
		assumeTrue(jar != null, "the beta.1 jar path was not set");
		try (ChildFirst loader = new ChildFirst("sodium-beta1", new URL[] { new java.io.File(jar).toURI().toURL() })) {
			SodiumAdapter.Lookup beta1 = SodiumAdapter.members("0.9.3-beta.1", loader);
			assertTrue(beta1.present(), () -> "lookup failed: " + beta1.failure());
			assertFalse(SodiumAdapter.members("0.9.3-beta.5", loader).present());
		}
	}

	/** A loader whose own jar answers before the parent classpath, so the jar's Sodium classes are the ones looked up. */
	private static final class ChildFirst extends URLClassLoader {
		ChildFirst(String name, URL[] urls) {
			super(name, urls, ClassLoader.getSystemClassLoader());
		}

		@Override
		protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
			synchronized (getClassLoadingLock(name)) {
				Class<?> loaded = findLoadedClass(name);
				if (loaded == null && name.startsWith("net.caffeinemc.mods.sodium.")) {
					try {
						loaded = findClass(name);
					} catch (ClassNotFoundException e) {
						loaded = null;
					}
				}
				if (loaded == null) {
					loaded = super.loadClass(name, false);
				}
				if (resolve) {
					resolveClass(loaded);
				}
				return loaded;
			}
		}
	}
}
