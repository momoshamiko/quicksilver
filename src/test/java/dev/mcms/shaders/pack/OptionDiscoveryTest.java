// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.pack;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Focused discovery checks for documented shader constants, including {@code entityShadowDistanceMul}. */
final class OptionDiscoveryTest {

	@TempDir
	Path dir;

	private void file(String rel, String text) throws IOException {
		Path p = dir.resolve("shaders").resolve(rel);
		Files.createDirectories(p.getParent());
		Files.writeString(p, text);
	}

	@Test
	void entityShadowDistanceMulIsDocumentedAndDiscoveredWithoutValueList() throws IOException {
		assertTrue(OptionDiscovery.DOCUMENTED_CONSTS.contains("entityShadowDistanceMul"));
		file("shadow.fsh", """
			const float shadowDistance = 128.0;
			const float entityShadowDistanceMul = 0.125;
			const float unrelatedConst = 0.5;
			void main() {}
			""");
		try (PackSource pack = PackSource.open(dir)) {
			OptionCatalog catalog = OptionDiscovery.scan(pack, List.of(""));
			PackOption option = catalog.get("entityShadowDistanceMul").orElseThrow();
			assertEquals(OptionKind.CONST, option.kind());
			assertEquals("0.125", option.defaultValue());
			assertEquals("float", option.type());
			assertTrue(option.hiddenConst(), "a documented const without a value list is a hidden const option");
			assertTrue(catalog.get("unrelatedConst").isEmpty());
		}
	}

	@Test
	void entityShadowDistanceMulWithValueListKeepsItsChoices() throws IOException {
		file("composite.fsh", """
			const float entityShadowDistanceMul = 0.125; // [0.05 0.125 0.5 1.0]
			void main() {}
			""");
		try (PackSource pack = PackSource.open(dir)) {
			OptionCatalog catalog = OptionDiscovery.scan(pack, List.of(""));
			PackOption option = catalog.get("entityShadowDistanceMul").orElseThrow();
			assertEquals(OptionKind.CONST, option.kind());
			assertFalse(option.hiddenConst());
			assertEquals(List.of("0.05", "0.125", "0.5", "1.0"), option.values());
		}
	}
}
