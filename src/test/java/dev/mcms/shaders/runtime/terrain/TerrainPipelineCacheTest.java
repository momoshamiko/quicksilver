// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.terrain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;

/**
 * Tests {@link TerrainEngine#clearStaleTerrainPipelines} and verifies the {@code ShaderChunkRenderer} static cache
 * contract across all allowed Sodium 26.3 jars.
 */
class TerrainPipelineCacheTest {

	private static final String SHADER_CHUNK_RENDERER =
		"net/caffeinemc/mods/sodium/client/render/chunk/ShaderChunkRenderer.class";
	private static final String INIT_DESC =
		"(Lnet/caffeinemc/mods/sodium/client/render/chunk/vertex/format/ChunkVertexType;)V";

	@Test
	void initialNullLeavesCachesIntact() {
		Object extended = new Object();
		Map<String, String> programs = new HashMap<>(Map.of("solid", "p1"));
		Map<String, String> oitPrograms = new HashMap<>(Map.of("translucent", "o1"));

		assertFalse(TerrainEngine.clearStaleTerrainPipelines(null, extended, programs, oitPrograms));
		assertEquals(Map.of("solid", "p1"), programs);
		assertEquals(Map.of("translucent", "o1"), oitPrograms);
	}

	@Test
	void sameVertexTypeLeavesCachesIntact() {
		Object compact = new Object();
		Map<String, String> programs = new HashMap<>(Map.of("solid", "p1", "cutout", "p2"));
		Map<String, String> oitPrograms = new HashMap<>(Map.of("translucent", "o1"));

		assertFalse(TerrainEngine.clearStaleTerrainPipelines(compact, compact, programs, oitPrograms));
		assertEquals(Map.of("solid", "p1", "cutout", "p2"), programs);
		assertEquals(Map.of("translucent", "o1"), oitPrograms);
	}

	@Test
	void switchExtendedToCompactClearsBothMaps() {
		Object extended = new Object();
		Object compact = new Object();
		Map<String, String> programs = new HashMap<>(Map.of("solid", "extended-solid"));
		Map<String, String> oitPrograms = new HashMap<>(Map.of("translucent", "extended-oit"));

		assertTrue(TerrainEngine.clearStaleTerrainPipelines(extended, compact, programs, oitPrograms));
		assertTrue(programs.isEmpty());
		assertTrue(oitPrograms.isEmpty());
	}

	@Test
	void switchCompactToExtendedClearsBothMaps() {
		Object compact = new Object();
		Object extended = new Object();
		Map<String, String> programs = new HashMap<>(Map.of("solid", "compact-solid"));
		Map<String, String> oitPrograms = new HashMap<>(Map.of("translucent", "compact-oit"));

		assertTrue(TerrainEngine.clearStaleTerrainPipelines(compact, extended, programs, oitPrograms));
		assertTrue(programs.isEmpty());
		assertTrue(oitPrograms.isEmpty());
	}

	@Test
	void repeatedSwitchesClearOnlyOnTransitions() {
		Object extended = new Object();
		Object compact = new Object();
		Map<String, String> programs = new HashMap<>();
		Map<String, String> oitPrograms = new HashMap<>();
		Object cached = null;

		// First renderer starts with extended shaders ON: no previous type, nothing to clear.
		assertFalse(TerrainEngine.clearStaleTerrainPipelines(cached, extended, programs, oitPrograms));
		cached = extended;
		programs.put("solid", "ext-1");
		oitPrograms.put("translucent", "ext-oit-1");

		// Reload keeping shaders ON: same vertex type keeps cached pipelines.
		assertFalse(TerrainEngine.clearStaleTerrainPipelines(cached, extended, programs, oitPrograms));
		cached = extended;
		assertEquals(1, programs.size());
		assertEquals(1, oitPrograms.size());

		// Toggle shaders OFF (extended -> compact): clears both maps.
		assertTrue(TerrainEngine.clearStaleTerrainPipelines(cached, compact, programs, oitPrograms));
		cached = compact;
		assertTrue(programs.isEmpty());
		assertTrue(oitPrograms.isEmpty());
		programs.put("solid", "cmp-1");
		oitPrograms.put("translucent", "cmp-oit-1");

		// Reload keeping shaders OFF: same vertex type keeps cached pipelines.
		assertFalse(TerrainEngine.clearStaleTerrainPipelines(cached, compact, programs, oitPrograms));
		cached = compact;
		assertEquals(Map.of("solid", "cmp-1"), programs);
		assertEquals(Map.of("translucent", "cmp-oit-1"), oitPrograms);

		// Toggle shaders ON (compact -> extended): clears both maps again.
		assertTrue(TerrainEngine.clearStaleTerrainPipelines(cached, extended, programs, oitPrograms));
		cached = extended;
		assertTrue(programs.isEmpty());
		assertTrue(oitPrograms.isEmpty());

		// Immediate switch back with already-empty maps still reports a transition.
		assertTrue(TerrainEngine.clearStaleTerrainPipelines(cached, compact, programs, oitPrograms));
		assertTrue(programs.isEmpty());
		assertTrue(oitPrograms.isEmpty());
	}

	@Test
	void shaderChunkRendererStaticCachesExistAcrossAllAllowedSodiumJars() throws IOException {
		String[] props = {
			"mcms.test.sodium.093",
			"mcms.test.sodium.094",
			"mcms.test.sodium.094beta3",
			"mcms.test.sodium.beta5",
			"mcms.test.sodium.beta1"
		};
		int checked = 0;
		for (String prop : props) {
			String jarPath = System.getProperty(prop);
			if (jarPath == null) {
				continue;
			}
			checked++;
			ClassNode node = readClass(Path.of(jarPath), SHADER_CHUNK_RENDERER);
			assertNotNull(node, prop + " is missing ShaderChunkRenderer");
			assertStaticFinalMapField(node, "programs", prop);
			assertStaticFinalMapField(node, "oitPrograms", prop);
			long ctors = node.methods.stream()
				.filter(m -> "<init>".equals(m.name) && INIT_DESC.equals(m.desc))
				.count();
			assertEquals(1, ctors, prop + ": expected single ShaderChunkRenderer(ChunkVertexType) constructor");
		}
		assumeTrue(checked > 0, "no Sodium jar system properties were set (run with Gradle)");
		assertEquals(props.length, checked, "expected all five allowed Sodium 26.3 jars to be checked");
	}

	private static void assertStaticFinalMapField(ClassNode node, String fieldName, String label) {
		FieldNode found = node.fields.stream().filter(f -> fieldName.equals(f.name)).findFirst().orElse(null);
		assertNotNull(found, label + ": ShaderChunkRenderer is missing field " + fieldName);
		assertEquals("Ljava/util/Map;", found.desc, label + ": " + fieldName + " descriptor");
		assertTrue((found.access & Opcodes.ACC_STATIC) != 0, label + ": " + fieldName + " must be static");
		assertTrue((found.access & Opcodes.ACC_FINAL) != 0, label + ": " + fieldName + " must be final");
	}

	private static ClassNode readClass(Path jarPath, String entryName) throws IOException {
		try (JarFile jar = new JarFile(jarPath.toFile())) {
			JarEntry entry = jar.getJarEntry(entryName);
			if (entry == null) {
				return null;
			}
			try (InputStream in = jar.getInputStream(entry)) {
				ClassNode node = new ClassNode();
				new ClassReader(in).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
				return node;
			}
		}
	}
}
