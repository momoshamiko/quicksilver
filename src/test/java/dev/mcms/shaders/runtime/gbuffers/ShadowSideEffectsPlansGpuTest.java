// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.gbuffers;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import dev.mcms.metal.BackendPassHarness;
import dev.mcms.shaders.metal.HeadlessGpu;
import dev.mcms.shaders.pack.DimensionPrograms;
import dev.mcms.shaders.pack.PackModel;
import dev.mcms.shaders.pack.PackSource;
import dev.mcms.shaders.pack.StandardMacros;
import dev.mcms.shaders.runtime.terrain.TerrainLayout;
import dev.mcms.shaders.runtime.terrain.TerrainVertexType;
import dev.mcms.shaders.runtime.uniforms.CustomUniforms;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link GbufferPlans#shadowWritesSideEffects()} through the real plan build (ADR 0011 rule 1): the flag is computed from the
 * built shadow pipelines' reflections, under {@code shadowLevelReads}' guard ({@code shadowKeys}, {@code pso != 0},
 * {@code reflection != null}). A plain shadow shader with only uniform blocks leaves it {@code false}; one whose
 * {@code shadow} fragment writes a declared custom image turns it {@code true}. Both packs are loaded and built exactly as a
 * world set is, so the guard the flag relies on is the one under test.
 */
@Tag("gpu")
class ShadowSideEffectsPlansGpuTest {

	private static final String VERTEX =
		"#version 120\nvarying vec2 uv;\nvoid main() { uv = gl_MultiTexCoord0.xy; gl_Position = ftransform(); }\n";

	private static final String PLAIN = """
		#version 120
		uniform sampler2D colortex0;
		varying vec2 uv;
		/* DRAWBUFFERS:0 */
		void main() { gl_FragData[0] = texture2D(colortex0, uv); }
		""";

	/** A shadow fragment that writes a custom image (GLSL 4.30, the version image load/store needs). */
	private static final String IMAGE_WRITE = """
		#version 430 compatibility
		layout(rgba16f) uniform image2D voxels;
		/* DRAWBUFFERS:0 */
		void main() { imageStore(voxels, ivec2(0), vec4(1.0)); gl_FragData[0] = vec4(0.0); }
		""";

	@Test
	void aPlainShadowProgramLeavesTheFlagFalse(@TempDir Path dir) throws Exception {
		GbufferPlans plans = build(dir, PLAIN, "");
		// A shadow program that failed to build would leave the flag false for the wrong reason: the gate must have read at
		// least one built shadow pipeline.
		assertTrue(plans.shadowPipelineCount() > 0, "the plain shadow program built no pipeline to read");
		assertFalse(plans.shadowWritesSideEffects(), "a shadow program with only uniform blocks has no side effects");
	}

	@Test
	void aShadowProgramWritingACustomImageTurnsTheFlagTrue(@TempDir Path dir) throws Exception {
		GbufferPlans plans = build(dir, IMAGE_WRITE, "image.voxels=voxels RGBA16F RGBA16F FLOAT true true 4 4\n");
		assertTrue(plans.shadowPipelineCount() > 0, "the image-writing shadow program built no pipeline to read");
		assertTrue(plans.shadowWritesSideEffects(), "a shadow program that writes a custom image keeps every caster");
	}

	/** Builds a one-shadow-program pack and returns its plans; the build must have produced a shadow pipeline. */
	private static GbufferPlans build(Path dir, String fragment, String properties) throws Exception {
		System.setProperty("mcms.metal.mslCache", "false");
		if (RenderSystem.tryGetDevice() == null) {
			RenderSystem.initRenderThread();
			RenderSystem.initRenderer(BackendPassHarness.newDevice());
		}
		Path shaders = Files.createDirectories(dir.resolve("shaders"));
		Files.writeString(shaders.resolve("shadow_solid.vsh"), VERTEX);
		Files.writeString(shaders.resolve("shadow_solid.fsh"), fragment);
		Files.writeString(shaders.resolve("shaders.properties"), properties);
		PackModel model;
		try (PackSource source = PackSource.open(dir)) {
			model = PackModel.load(source, StandardMacros.engine(), "en_us", new Properties());
		}
		VertexLayoutRegistry.register(TerrainVertexType.INSTANCE.getVertexFormat(), TerrainLayout.layout(0),
			new PrologueFacts(26, 0, 21, 0, -1));
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			DimensionPrograms dimension = model.rootFolder();
			return GbufferPlans.build(gpu.context(), model, dimension, CustomUniforms.of(model),
				dimension.union().colorFormats(), terrainPipelines(), copy -> null);
		} finally {
			VertexLayoutRegistry.unregister(TerrainVertexType.INSTANCE.getVertexFormat());
		}
	}

	/** Sodium's three terrain pipelines (the plans key the shadow program to the opaque phase through these). */
	private static List<RenderPipeline> terrainPipelines() {
		List<RenderPipeline> pipelines = new ArrayList<>();
		for (String path : List.of("pipeline/solid_terrain", "pipeline/cutout_terrain", "pipeline/translucent_terrain")) {
			pipelines.add(RenderPipeline.builder()
				.withLocation(Identifier.fromNamespaceAndPath("minecraft", path))
				.withVertexShader(Identifier.fromNamespaceAndPath("minecraft", "core/terrain"))
				.withFragmentShader(Identifier.fromNamespaceAndPath("minecraft", "core/terrain"))
				.withCull(true)
				.withDepthStencilState(DepthStencilState.DEFAULT)
				.withPrimitiveTopology(PrimitiveTopology.QUADS)
				.build());
		}
		return pipelines;
	}
}
