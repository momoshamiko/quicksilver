// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.terrain;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import org.junit.jupiter.api.Test;

/**
 * The Sodium surface the shadow occlusion grid reads (ADR 0011) is the same on every release ADR 0007 allows: the four
 * opposite-octant direction sets, {@code RenderSectionFlags.isInvisible}, {@code RenderSection.getVisibilityData}, and
 * {@code RenderSectionManager.level}. Each jar loads through its own child-first loader, so the three releases never share a
 * classpath (the pattern {@code SodiumAdapterTest} and {@code MixinAuditTest} use for their lookups).
 *
 * <p>Values are read reflectively through each jar's own child-first loader (the game's classes come from the parent, as in
 * {@code SodiumAdapterTest}); the secondary jars' Sodium classes never link against the test classpath's 0.9.3.
 */
class SodiumVisibilityParityTest {

	@Test
	void thePinnedReleaseCarriesTheSameSurface() throws Exception {
		assertSurface(ClassLoader.getSystemClassLoader(), "0.9.3");
	}

	@Test
	void release094CarriesTheSameSurface() throws Exception {
		String jar = System.getProperty("mcms.test.sodium.094");
		assumeTrue(jar != null, "the 0.9.4 jar path was not set");
		try (ChildFirst loader = new ChildFirst("sodium-094", new URL[] {new File(jar).toURI().toURL()})) {
			assertSurface(loader, "0.9.4");
		}
	}

	@Test
	void release094Beta3CarriesTheSameSurface() throws Exception {
		String jar = System.getProperty("mcms.test.sodium.094beta3");
		assumeTrue(jar != null, "the 0.9.4-beta.3 jar path was not set");
		try (ChildFirst loader = new ChildFirst("sodium-094beta3", new URL[] {new File(jar).toURI().toURL()})) {
			assertSurface(loader, "0.9.4-beta.3");
		}
	}

	@Test
	void beta5CarriesTheSameSurface() throws Exception {
		String jar = System.getProperty("mcms.test.sodium.beta5");
		assumeTrue(jar != null, "the beta.5 jar path was not set");
		try (ChildFirst loader = new ChildFirst("sodium-beta5", new URL[] {new File(jar).toURI().toURL()})) {
			assertSurface(loader, "0.9.3-beta.5");
		}
	}

	@Test
	void beta1CarriesTheSameSurface() throws Exception {
		String jar = System.getProperty("mcms.test.sodium.beta1");
		assumeTrue(jar != null, "the beta.1 jar path was not set");
		try (ChildFirst loader = new ChildFirst("sodium-beta1", new URL[] {new File(jar).toURI().toURL()})) {
			assertSurface(loader, "0.9.3-beta.1");
		}
	}

	private static void assertSurface(ClassLoader loader, String label) throws Exception {
		Class<?> graph = Class.forName("net.caffeinemc.mods.sodium.client.render.chunk.occlusion.DirectionalVisGraph", false, loader);
		Field sets = graph.getDeclaredField("DIRECTION_SETS");
		sets.setAccessible(true);
		int[] values = (int[]) sets.get(null);
		// The order matters: selectVisibility pairs data[i] with DIRECTION_SETS[i], so a reordered Sodium array would pick
		// the wrong entries silently.
		assertArrayEquals(new int[] {21, 22, 25, 37}, values, label + ": DIRECTION_SETS, in order");

		Class<?> flags = Class.forName("net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionFlags", false, loader);
		Method isInvisible = flags.getMethod("isInvisible", int.class);
		assertEquals(true, isInvisible.invoke(null, 0), label + ": no block geometry, entities or sprites reads invisible");
		assertEquals(false, isInvisible.invoke(null, 1), label + ": block geometry is visible");

		Class<?> section = Class.forName("net.caffeinemc.mods.sodium.client.render.chunk.RenderSection", false, loader);
		section.getMethod("getVisibilityData");
		// Revision 2's column walk reads these two public fields; a rename or a type change would break it at load time. The
		// visibility data is private to RenderSection and read through its method above.
		assertEquals(section, section.getField("adjacentDown").getType(), label + ": RenderSection.adjacentDown");
		assertEquals(section, section.getField("adjacentUp").getType(), label + ": RenderSection.adjacentUp");

		Class<?> info = Class.forName("net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionInfo", false,
			loader);
		assertEquals(int.class, info.getField("flags").getType(), label + ": BuiltSectionInfo.flags");
		assertEquals("[J", info.getField("visibilityData").getType().getName(), label + ": BuiltSectionInfo.visibilityData");

		Class<?> manager = Class.forName("net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager", false, loader);
		Field level = manager.getDeclaredField("level");
		assertTrue(java.lang.reflect.Modifier.isFinal(level.getModifiers())
				&& level.getType().getName().equals("net.minecraft.client.multiplayer.ClientLevel"),
			label + ": RenderSectionManager.level is a final ClientLevel");
		// The four methods SodiumEngineSectionGraphVersionMixin injects into, by exact descriptor (Revision 2 rule 5).
		java.lang.reflect.Method added = manager.getMethod("onSectionAdded", int.class, int.class, int.class);
		assertEquals(void.class, added.getReturnType(), label + ": onSectionAdded(int, int, int)");
		java.lang.reflect.Method removed = manager.getMethod("onSectionRemoved", int.class, int.class, int.class);
		assertEquals(void.class, removed.getReturnType(), label + ": onSectionRemoved(int, int, int)");
		java.lang.reflect.Method update = manager.getDeclaredMethod("updateSectionInfo", section, info);
		assertEquals(int.class, update.getReturnType(), label + ": updateSectionInfo returns an int");
		assertEquals(void.class, manager.getMethod("destroy").getReturnType(), label + ": destroy()");
		// The mixin's updateSectionInfo handler calls this inside Sodium's method, where a missing method is not caught.
		assertEquals(boolean.class, section.getMethod("isBuilt").getReturnType(), label + ": RenderSection.isBuilt()");
		// Revision 3's grid-bounded version reads the mutated section's chunk coordinates inside Sodium's method.
		assertEquals(int.class, section.getMethod("getChunkX").getReturnType(), label + ": RenderSection.getChunkX()");
		assertEquals(int.class, section.getMethod("getChunkY").getReturnType(), label + ": RenderSection.getChunkY()");
		assertEquals(int.class, section.getMethod("getChunkZ").getReturnType(), label + ": RenderSection.getChunkZ()");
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
