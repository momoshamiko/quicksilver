// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.pack;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Verifies how {@code shaders.properties} resolves {@code shadow.culling} and {@code voxelizeLightBlocks} across the
 * corpus packs (ADR 0011). Packs with coloured-light / voxelization options default to {@code shadow.culling=true}
 * (allowing shadow occlusion) and flip to {@code shadow.culling=reversed} when their coloured-light option is enabled.
 * Runs with {@code -Pcorpus=<folder with the zips>}.
 */
@Tag("corpus")
class ShadowCullingCorpusTest {

	private record ColouredLightCase(
		String zipName,
		String optionKey,
		String optionValue,
		boolean expectVoxelizeLightBlocks) {
	}

	private static final List<ColouredLightCase> COLOURED_LIGHT_CASES = List.of(
		new ColouredLightCase("BSL_v10.1.8.zip", "MULTICOLORED_BLOCKLIGHT", "true", false),
		new ColouredLightCase("Bliss_v2.1.2_(Chocapic13_Shaders_edit).zip", "LPV_ENABLED", "true", true),
		new ColouredLightCase("Mellow v3.4.1a.zip", "COLORED_LIGHTS", "true", true),
		new ColouredLightCase("photon_v1.4.zip", "COLORED_LIGHTS", "true", false),
		new ColouredLightCase("ComplementaryReimagined_r5.9.3.zip", "COLORED_LIGHTING", "192", false)
	);

	private static final List<String> DEFAULT_TRUE_PACKS = List.of(
		"ComplementaryUnbound_r5.9.3.zip",
		"MakeUp-UltraFast-9.5g.zip"
	);

	@Test
	void colouredLightOptionsFlipShadowCullingToReversed() throws IOException {
		Map<String, Path> zipsByName = corpusByName();
		for (ColouredLightCase c : COLOURED_LIGHT_CASES) {
			assertNotNull(zipsByName.get(c.zipName()),
				"missing expected corpus pack " + c.zipName() + " (found: " + zipsByName.keySet() + ")");
		}

		for (ColouredLightCase c : COLOURED_LIGHT_CASES) {
			Path zip = zipsByName.get(c.zipName());
			try (PackSource pack = PackSource.open(zip)) {
				PackModel defaults = PackModel.load(pack, StandardMacros.engine(), "en_us", new Properties());
				ShaderProperties.ShadowCulling defaultCulling = effectiveShadowCulling(defaults.properties());
				boolean defaultVoxelize = voxelizeLightBlocks(defaults.properties());
				System.out.println("[corpus] " + c.zipName() + " (defaults): shadow.culling="
					+ defaults.properties().shadowCulling() + " -> " + defaultCulling
					+ ", voxelizeLightBlocks=" + defaults.properties().booleans().get("voxelizeLightBlocks"));
				assertEquals(ShaderProperties.ShadowCulling.TRUE, defaultCulling,
					c.zipName() + " at defaults should resolve shadow.culling to TRUE");
				assertFalse(defaultVoxelize,
					c.zipName() + " at defaults should not enable voxelizeLightBlocks");

				Properties overrides = new Properties();
				overrides.setProperty(c.optionKey(), c.optionValue());
				PackModel enabled = PackModel.load(pack, StandardMacros.engine(), "en_us", overrides);
				assertEquals(c.optionValue(), enabled.values().get(c.optionKey()),
					c.zipName() + " should accept option " + c.optionKey() + "=" + c.optionValue());
				ShaderProperties.ShadowCulling enabledCulling = effectiveShadowCulling(enabled.properties());
				boolean enabledVoxelize = voxelizeLightBlocks(enabled.properties());
				System.out.println("[corpus] " + c.zipName() + " (" + c.optionKey() + "=" + c.optionValue()
					+ "): shadow.culling=" + enabled.properties().shadowCulling() + " -> " + enabledCulling
					+ ", voxelizeLightBlocks=" + enabled.properties().booleans().get("voxelizeLightBlocks"));
				assertEquals(ShaderProperties.ShadowCulling.REVERSED, enabledCulling,
					c.zipName() + " with " + c.optionKey() + "=" + c.optionValue()
						+ " should resolve shadow.culling to REVERSED");
				if (c.expectVoxelizeLightBlocks()) {
					assertTrue(enabledVoxelize,
						c.zipName() + " with " + c.optionKey() + "=" + c.optionValue()
							+ " should enable voxelizeLightBlocks");
				}
			}
		}
	}

	@Test
	void defaultShadowCullingForRemainingCorpusPacks() throws IOException {
		Map<String, Path> zipsByName = corpusByName();
		for (String zipName : DEFAULT_TRUE_PACKS) {
			assertNotNull(zipsByName.get(zipName),
				"missing expected corpus pack " + zipName + " (found: " + zipsByName.keySet() + ")");
		}

		for (String zipName : DEFAULT_TRUE_PACKS) {
			Path zip = zipsByName.get(zipName);
			try (PackSource pack = PackSource.open(zip)) {
				PackModel defaults = PackModel.load(pack, StandardMacros.engine(), "en_us", new Properties());
				ShaderProperties.ShadowCulling defaultCulling = effectiveShadowCulling(defaults.properties());
				boolean defaultVoxelize = voxelizeLightBlocks(defaults.properties());
				System.out.println("[corpus] " + zipName + " (defaults): shadow.culling="
					+ defaults.properties().shadowCulling() + " -> " + defaultCulling
					+ ", voxelizeLightBlocks=" + defaults.properties().booleans().get("voxelizeLightBlocks"));
				assertEquals(ShaderProperties.ShadowCulling.TRUE, defaultCulling,
					zipName + " at defaults should resolve shadow.culling to TRUE");
				assertFalse(defaultVoxelize,
					zipName + " at defaults should not enable voxelizeLightBlocks");
			}
		}

		List<Path> solasZips = zipsByName.entrySet().stream()
			.filter(e -> e.getKey().startsWith("Solas"))
			.map(Map.Entry::getValue)
			.toList();
		if (solasZips.isEmpty()) {
			System.out.println("[corpus] Solas: absent from corpus folder (skipped)");
			return;
		}
		for (Path zip : solasZips) {
			String zipName = zip.getFileName().toString();
			try (PackSource pack = PackSource.open(zip)) {
				PackModel defaults = PackModel.load(pack, StandardMacros.engine(), "en_us", new Properties());
				ShaderProperties.ShadowCulling defaultCulling = effectiveShadowCulling(defaults.properties());
				System.out.println("[corpus] " + zipName + " (defaults): shadow.culling="
					+ defaults.properties().shadowCulling() + " -> " + defaultCulling
					+ ", voxelizeLightBlocks=" + defaults.properties().booleans().get("voxelizeLightBlocks"));
				assertEquals(ShaderProperties.ShadowCulling.REVERSED, defaultCulling,
					zipName + " at defaults should resolve shadow.culling to REVERSED");
			}
		}
	}

	private static Map<String, Path> corpusByName() throws IOException {
		Map<String, Path> out = new LinkedHashMap<>();
		for (Path zip : CorpusTest.corpusZips()) {
			out.put(zip.getFileName().toString(), zip);
		}
		return out;
	}

	private static ShaderProperties.ShadowCulling effectiveShadowCulling(ShaderProperties properties) {
		return properties.shadowCulling().orElse(ShaderProperties.ShadowCulling.TRUE);
	}

	private static boolean voxelizeLightBlocks(ShaderProperties properties) {
		return Boolean.TRUE.equals(properties.booleans().get("voxelizeLightBlocks"));
	}
}
