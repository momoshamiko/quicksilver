// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.gbuffers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout.UniformDescription;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.api.vertex.VertexFormatElement;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import dev.mcms.metal.BackendPassHarness;
import dev.mcms.metal.MetalBridge;
import dev.mcms.metal.MetalHooks;
import dev.mcms.shaders.metal.ShaderNative;
import dev.mcms.shaders.pack.PackModel;
import dev.mcms.shaders.pack.PackSource;
import dev.mcms.shaders.pack.StandardMacros;
import dev.mcms.shaders.runtime.DimensionSet;
import dev.mcms.shaders.runtime.ProgramRequests;
import dev.mcms.shaders.runtime.TargetFormats;
import dev.mcms.shaders.runtime.Targets;
import dev.mcms.shaders.runtime.uniforms.CustomUniforms;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalDouble;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.renderer.RenderPipelines;
import org.joml.Matrix4f;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.system.MemoryUtil;

/**
 * Combined entity/item+glint pipelines (MC 26.3): full base geometry draws with {@code Sampler0} as the base
 * texture and {@code GlintSampler} as the glint foil, where {@code DynamicTransforms.TextureMat} belongs ONLY
 * to the glint overlay and {@code Globals.GlintAlpha} scales the additive glint pass.
 */
@Tag("gpu")
class CombinedGlintGpuTest {

	private static final int RGBA8 = 70;
	private static final int W = 64, H = 64;
	private static final String ARMOR_GLINT = "minecraft:pipeline/armor_cutout_no_cull_glint";

	@BeforeAll
	static void disableMslCache() {
		System.setProperty("mcms.metal.mslCache", "false");
	}

	@AfterAll
	static void restoreMslCache() {
		System.clearProperty("mcms.metal.mslCache");
	}

	private static Path minimalPack(Path dir) throws IOException {
		Path shaders = Files.createDirectories(dir.resolve("shaders"));
		String baseVsh = """
			#version 120
			varying vec2 texcoord;
			void main() {
				texcoord = (gl_TextureMatrix[0] * gl_MultiTexCoord0).xy;
				gl_Position = ftransform();
			}
			""";
		String baseFsh = """
			#version 120
			uniform sampler2D tex;
			varying vec2 texcoord;
			/* DRAWBUFFERS:0 */
			void main() {
				vec4 c = texture2D(tex, texcoord);
				if (c.a < 0.1) discard;
				gl_FragData[0] = c;
			}
			""";
		String glintVsh = """
			#version 120
			varying vec2 texcoord;
			varying vec4 glcolor;
			void main() {
				texcoord = (gl_TextureMatrix[0] * gl_MultiTexCoord0).xy;
				glcolor = gl_Color;
				gl_Position = ftransform();
			}
			""";
		String glintFsh = """
			#version 120
			uniform sampler2D tex;
			varying vec2 texcoord;
			varying vec4 glcolor;
			/* DRAWBUFFERS:0 */
			void main() {
				vec4 g = texture2D(tex, texcoord);
				gl_FragData[0] = vec4(g.rgb * glcolor.rgb, 1.0);
			}
			""";
		Files.writeString(shaders.resolve("gbuffers_entities.vsh"), baseVsh);
		Files.writeString(shaders.resolve("gbuffers_entities.fsh"), baseFsh);
		Files.writeString(shaders.resolve("gbuffers_hand.vsh"), baseVsh);
		Files.writeString(shaders.resolve("gbuffers_hand.fsh"), baseFsh);
		Files.writeString(shaders.resolve("gbuffers_armor_glint.vsh"), glintVsh);
		Files.writeString(shaders.resolve("gbuffers_armor_glint.fsh"), glintFsh);
		Files.writeString(shaders.resolve("shadow_entities.vsh"), baseVsh);
		Files.writeString(shaders.resolve("shadow_entities.fsh"), baseFsh);
		return dir;
	}

	private static Path crossGroupPack(Path dir) throws IOException {
		Path shaders = Files.createDirectories(dir.resolve("shaders"));
		String baseVsh = """
			#version 120
			varying vec2 texcoord;
			void main() {
				texcoord = (gl_TextureMatrix[0] * gl_MultiTexCoord0).xy;
				gl_Position = ftransform();
			}
			""";
		String baseFsh = """
			#version 120
			uniform sampler2D tex;
			varying vec2 texcoord;
			/* DRAWBUFFERS:01234567 */
			void main() {
				vec4 c = texture2D(tex, texcoord);
				if (c.a < 0.1) discard;
				gl_FragData[0] = c;
				gl_FragData[1] = c;
				gl_FragData[2] = c;
				gl_FragData[3] = c;
				gl_FragData[4] = c;
				gl_FragData[5] = c;
				gl_FragData[6] = c;
				gl_FragData[7] = c;
			}
			""";
		String glintVsh = """
			#version 120
			varying vec2 texcoord;
			varying vec4 glcolor;
			void main() {
				texcoord = (gl_TextureMatrix[0] * gl_MultiTexCoord0).xy;
				glcolor = gl_Color;
				gl_Position = ftransform();
			}
			""";
		String glintFsh = """
			#version 120
			uniform sampler2D tex;
			varying vec2 texcoord;
			varying vec4 glcolor;
			/* DRAWBUFFERS:08 */
			void main() {
				vec4 g = texture2D(tex, texcoord);
				vec4 outColor = vec4(g.rgb * glcolor.rgb, 1.0);
				gl_FragData[0] = outColor;
				gl_FragData[1] = outColor;
			}
			""";
		Files.writeString(shaders.resolve("gbuffers_entities.vsh"), baseVsh);
		Files.writeString(shaders.resolve("gbuffers_entities.fsh"), baseFsh);
		Files.writeString(shaders.resolve("gbuffers_armor_glint.vsh"), glintVsh);
		Files.writeString(shaders.resolve("gbuffers_armor_glint.fsh"), glintFsh);
		return dir;
	}

	@Test
	void mappingSeparatesCombinedGlintFromStandaloneGlint() {
		List<String> entities = List.of("entities", "textured_lit", "textured", "basic");
		List<String> translucent = List.of("entities_translucent", "entities", "textured_lit", "textured", "basic");
		List<String> armorGlint = List.of("armor_glint", "textured", "basic");
		for (String loc : List.of("entity_solid_glint", "armor_cutout_no_cull_glint")) {
			assertTrue(GbufferMapping.isCombinedGlint(loc), loc);
			assertEquals(entities, GbufferMapping.row(PassKind.GBUFFERS, GbufferPhase.OPAQUE, loc).orElseThrow().chain(), loc);
			assertEquals(List.of("shadow_entities", "shadow"),
				GbufferMapping.row(PassKind.SHADOW, GbufferPhase.OPAQUE, loc, GbufferMapping.Domain.ENTITY, false)
					.orElseThrow().chain(), loc);
		}
		assertTrue(GbufferMapping.isCombinedGlint("item_translucent_glint"));
		assertEquals(translucent,
			GbufferMapping.row(PassKind.GBUFFERS, GbufferPhase.TRANSLUCENT, "item_translucent_glint").orElseThrow().chain());
		assertEquals(List.of("shadow_entities", "shadow"),
			GbufferMapping.row(PassKind.SHADOW, GbufferPhase.OPAQUE, "item_translucent_glint", GbufferMapping.Domain.ENTITY,
				false).orElseThrow().chain());
		for (String loc : List.of("glint", "glint_special")) {
			assertFalse(GbufferMapping.isCombinedGlint(loc), loc);
			assertEquals(armorGlint, GbufferMapping.row(PassKind.GBUFFERS, GbufferPhase.OPAQUE, loc).orElseThrow().chain(), loc);
			assertTrue(GbufferMapping.row(PassKind.SHADOW, GbufferPhase.OPAQUE, loc).isEmpty(), loc);
		}
		// MC 26.3's ITEM_CUTOUT_GLINT and ITEM_CUTOUT_GLINT_SPECIAL share pipeline/item_cutout with plain ITEM_CUTOUT,
		// so they are distinguished by GlintSampler on the RenderPipeline / uniform list rather than location alone.
		assertFalse(GbufferMapping.isCombinedGlint("item_cutout"));
		assertFalse(GbufferPlans.hasGlintSampler(RenderPipelines.ITEM_CUTOUT));
		assertTrue(GbufferPlans.hasGlintSampler(RenderPipelines.ITEM_CUTOUT_GLINT));
		assertTrue(GbufferPlans.hasGlintSampler(RenderPipelines.ITEM_CUTOUT_GLINT_SPECIAL));
		assertTrue(GbufferPlans.hasGlintSampler(RenderPipelines.ARMOR_CUTOUT_NO_CULL_GLINT));
		assertTrue(GbufferPlans.hasGlintSampler(RenderPipelines.ENTITY_SOLID_GLINT));
		assertTrue(GbufferPlans.hasGlintSampler(RenderPipelines.ITEM_TRANSLUCENT_GLINT));
		assertTrue(GbufferPlans.hasGlintSampler(RenderPipelines.ITEM_TRANSLUCENT_GLINT_SPECIAL));
		assertFalse(GbufferPlans.hasGlintSampler(RenderPipelines.GLINT));
	}

	@Test
	void glintOverlayDepthPreservesNullAndWriteSemantics() {
		assertNull(GbufferPlans.glintOverlayDepth(null));

		DepthStencilState writing = new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true, 1.5f, -2.0f);
		DepthStencilState writingOverlay = GbufferPlans.glintOverlayDepth(writing);
		assertNotNull(writingOverlay);
		assertEquals(CompareOp.EQUAL, writingOverlay.depthTest());
		assertFalse(writingOverlay.writeDepth());
		assertEquals(1.5f, writingOverlay.depthBiasScaleFactor());
		assertEquals(-2.0f, writingOverlay.depthBiasConstant());
		DepthStencilState flippedWriting = GameDepth.flipped(writingOverlay);
		assertEquals(CompareOp.EQUAL, flippedWriting.depthTest());
		assertFalse(flippedWriting.writeDepth());
		assertEquals(-1.5f, flippedWriting.depthBiasScaleFactor());
		assertEquals(2.0f, flippedWriting.depthBiasConstant());

		DepthStencilState nonWriting = new DepthStencilState(CompareOp.GREATER_THAN, false, 0.5f, -1.0f);
		DepthStencilState nonWritingOverlay = GbufferPlans.glintOverlayDepth(nonWriting);
		assertNotNull(nonWritingOverlay);
		assertEquals(CompareOp.GREATER_THAN, nonWritingOverlay.depthTest());
		assertFalse(nonWritingOverlay.writeDepth());
		assertEquals(0.5f, nonWritingOverlay.depthBiasScaleFactor());
		assertEquals(-1.0f, nonWritingOverlay.depthBiasConstant());
	}

	/**
	 * GPU test 1: combined entity/armor+glint draws base Sampler0 with identity TextureMat, replays gbuffers_armor_glint
	 * additively with GlintSampler + TextureMat + GlintAlpha + BlendFunction.GLINT, and restores base state so an
	 * immediate second draw on the same pipeline without setPipeline renders identically.
	 */
	@Test
	void combinedGlintDrawsBaseUnshiftedAddsGlintAndRestoresStateForNextDraw(@TempDir Path temp) throws Exception {
		int[][] twoQuads = drawCombinedGlint(temp, PassKind.GBUFFERS, RenderPipelines.ARMOR_CUTOUT_NO_CULL_GLINT, 0.8f, true);
		// Base red (128, 0, 0) + glint ((128/255 * 0.8)^2 * 255 ≈ 41) in R and B -> (169, 0, 41, 255).
		assertPixel("first draw", 169, 0, 41, 255, twoQuads[0], 3);
		assertPixel("second draw without setPipeline", 169, 0, 41, 255, twoQuads[1], 3);
	}

	/**
	 * GPU test 1b: partial GlintAlpha = 0.5f scales colorModulator.rgb so BlendFunction.GLINT blends (0.5 * g)^2,
	 * strictly between GlintAlpha = 0.0f and full strength GlintAlpha = 1.0f.
	 */
	@Test
	void partialGlintAlphaScalesBlendedContribution(@TempDir Path temp) throws Exception {
		int[] full = drawCombinedGlint(temp, PassKind.GBUFFERS, RenderPipelines.ARMOR_CUTOUT_NO_CULL_GLINT, 1.0f, false)[0];
		int[] half = drawCombinedGlint(temp, PassKind.GBUFFERS, RenderPipelines.ARMOR_CUTOUT_NO_CULL_GLINT, 0.5f, false)[0];
		int[] zero = drawCombinedGlint(temp, PassKind.GBUFFERS, RenderPipelines.ARMOR_CUTOUT_NO_CULL_GLINT, 0.0f, false)[0];
		// Base red (128, 0, 0) + glint ((a * 128/255)^2 * 255): a=1.0 -> +64, a=0.5 -> +16, a=0.0 -> +0.
		assertPixel("glintAlpha=1.0", 192, 0, 64, 255, full, 3);
		assertPixel("glintAlpha=0.5", 144, 0, 16, 255, half, 3);
		assertPixel("glintAlpha=0.0", 128, 0, 0, 255, zero, 2);
		assertTrue(half[2] > zero[2] && half[2] < full[2],
			"partial glintAlpha=0.5 blue channel must lie strictly between 0.0 and 1.0: zero="
				+ Arrays.toString(zero) + " half=" + Arrays.toString(half) + " full=" + Arrays.toString(full));
		assertTrue(half[0] > zero[0] && half[0] < full[0],
			"partial glintAlpha=0.5 red channel must lie strictly between 0.0 and 1.0: zero="
				+ Arrays.toString(zero) + " half=" + Arrays.toString(half) + " full=" + Arrays.toString(full));
	}

	/** GPU test 2: when Globals.GlintAlpha == 0.0f, only the base draw runs and zero glint is added. */
	@Test
	void zeroGlintAlphaSkipsGlintOverlay(@TempDir Path temp) throws Exception {
		int[][] pixels = drawCombinedGlint(temp, PassKind.GBUFFERS, RenderPipelines.ARMOR_CUTOUT_NO_CULL_GLINT, 0.0f, false);
		assertPixel("glintAlpha=0", 128, 0, 0, 255, pixels[0], 2);
	}

	/**
	 * GPU test 3: in PassKind.HAND with MC 26.3's {@code ITEM_CUTOUT_GLINT} (which shares location
	 * {@code pipeline/item_cutout} and 36-byte stride with plain {@code ITEM_CUTOUT}), base hand draw keeps identity
	 * TextureMat and replays glint through the companion overlay.
	 */
	@Test
	void handCombinedGlintKeepsBaseTextureUnshiftedAndAddsGlint(@TempDir Path temp) throws Exception {
		int[][] pixels = drawCombinedGlint(temp, PassKind.HAND, RenderPipelines.ITEM_CUTOUT_GLINT, 0.8f, false);
		assertPixel("hand ITEM_CUTOUT_GLINT", 169, 0, 41, 255, pixels[0], 3);
	}

	/**
	 * GPU test 3b: in PassKind.GBUFFERS with MC 26.3's {@code ITEM_CUTOUT_GLINT} (sharing location
	 * {@code pipeline/item_cutout} and 36-byte stride with plain {@code ITEM_CUTOUT}), base draw keeps identity
	 * TextureMat and replays glint through the companion overlay.
	 */
	@Test
	void gbuffersItemCutoutGlintKeepsBaseTextureUnshiftedAndAddsGlint(@TempDir Path temp) throws Exception {
		int[][] pixels = drawCombinedGlint(temp, PassKind.GBUFFERS, RenderPipelines.ITEM_CUTOUT_GLINT, 0.8f, false);
		assertPixel("gbuffers ITEM_CUTOUT_GLINT", 169, 0, 41, 255, pixels[0], 3);
	}

	/**
	 * GPU test 3c: plain {@code ITEM_CUTOUT} (same location {@code pipeline/item_cutout} and 36-byte stride, no
	 * {@code GlintSampler}) must NOT suppress TextureMat or run the glint overlay even when {@code ITEM_CUTOUT_GLINT}
	 * populated the shared 36-byte plan entry.
	 */
	@Test
	void plainItemCutoutWithoutGlintSamplerSkipsGlintOverlay(@TempDir Path temp) throws Exception {
		int[][] pixels = drawCombinedGlint(temp, PassKind.HAND, RenderPipelines.ITEM_CUTOUT, 0.8f, false);
		// Plain ITEM_CUTOUT does NOT suppress TextureMat (shift +0.5 -> right half of base texture = green 0,200,0)
		// and does NOT add any glint overlay.
		assertPixel("plain hand ITEM_CUTOUT", 0, 200, 0, 255, pixels[0], 2);
	}

	/** GPU test 4: in PassKind.SHADOW with armor_cutout_no_cull_glint, shadow_entities runs without glint overlay. */
	@Test
	void shadowCombinedGlintCastsBaseShadowWithoutGlintOverlay(@TempDir Path temp) throws Exception {
		int[][] pixels = drawCombinedGlint(temp, PassKind.SHADOW, RenderPipelines.ARMOR_CUTOUT_NO_CULL_GLINT, 0.8f, false);
		assertPixel("shadow armor_cutout_no_cull_glint", 128, 0, 0, 255, pixels[0], 2);
	}

	/**
	 * GPU test 5: alpha-cutout holes (discarded in Pass 1) leave deeper background depth in depthtex0 and MUST reject
	 * Pass 2's glint overlay via EQUAL depth compare — zero glint bleed onto transparent helmet/chainmail/item holes.
	 */
	@Test
	void cutoutHolesRejectGlintOverlay(@TempDir Path temp) throws Exception {
		Path packDir = minimalPack(temp.resolve("pack-cutout"));
		PackModel model;
		try (PackSource source = PackSource.open(packDir)) {
			model = PackModel.load(source, StandardMacros.engine(), "en_us", new Properties());
		}
		assertTrue(model.problems().isEmpty(), "test pack problems: " + model.problems());
		CustomUniforms custom = CustomUniforms.of(model);

		GpuDevice device = BackendPassHarness.newDevice();
		long ctx = BackendPassHarness.contextOf(device);
		Object encoder = BackendPassHarness.newEncoder(ctx);
		long enc = BackendPassHarness.encoderHandle(encoder);
		GbufferFixtures.Owned owned = new GbufferFixtures.Owned();

		GpuTexture cutoutTex = device.createTexture("cutout", GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.RGBA8_UNORM, 4, 4, 1, 1);
		GpuTexture glintTex = device.createTexture("glint", GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.RGBA8_UNORM, 4, 4, 1, 1);
		GpuSampler sampler = device.createSampler(AddressMode.REPEAT, AddressMode.REPEAT, FilterMode.NEAREST,
			FilterMode.NEAREST, 1, OptionalDouble.empty());
		GpuTextureView cutoutView = device.createTextureView(cutoutTex);
		GpuTextureView glintView = device.createTextureView(glintTex);

		// Left half (u < 0.5): opaque red (128, 0, 0, 255); right half (u >= 0.5): transparent cutout hole (0, 0, 0, 0).
		byte[] cutoutPixels = new byte[4 * 4 * 4];
		for (int y = 0; y < 4; y++) {
			for (int x = 0; x < 4; x++) {
				int off = (y * 4 + x) * 4;
				if (x < 2) {
					cutoutPixels[off] = (byte) 128;
					cutoutPixels[off + 3] = (byte) 255;
				}
			}
		}
		assertTrue(ShaderNative.textureUpload(ctx, MetalBridge.textureHandle(cutoutTex), cutoutPixels, 16, 0, 0, 0, 0, 0, 0, 4, 4, 1));

		// Solid purple glint foil everywhere (128, 0, 128, 255).
		byte[] glintPixels = new byte[4 * 4 * 4];
		for (int i = 0; i < 4 * 4; i++) {
			glintPixels[i * 4] = (byte) 128;
			glintPixels[i * 4 + 2] = (byte) 128;
			glintPixels[i * 4 + 3] = (byte) 255;
		}
		assertTrue(ShaderNative.textureUpload(ctx, MetalBridge.textureHandle(glintTex), glintPixels, 16, 0, 0, 0, 0, 0, 0, 4, 4, 1));

		List<RenderPipeline> gamePipelines = allGamePipelines();
		RenderPipeline targetPipeline = RenderPipelines.ARMOR_CUTOUT_NO_CULL_GLINT;
		VertexFormat format = targetPipeline.getVertexFormatBinding(0);
		assertNotNull(format);

		DimensionSet set = DimensionSet.load(ctx, "combined-glint-cutout", model, model.rootFolder(), custom, RGBA8,
			model.rootFolder().union().colorFormats(), gamePipelines, copy -> null);
		Targets targets = new Targets(set.dimension().union(), model.properties().bufferSizes(), set.usedTargets(),
			false, false, W, H, Targets.engineTextures(ctx), null);
		GbufferDelegate delegate = null;
		try {
			assertTrue(set.absent() == 0, "all test pack programs must run: " + set.notes());
			assertTrue(targets.create());
			GbufferPlans plans = set.plans();
			assertNotNull(plans);
			assertEquals(0, plans.stats().lateBuilds(), "pre-build must cover all combined glint states");

			int[] layout = plans.layout(GbufferPhase.OPAQUE);
			long[] colours = new long[layout.length];
			float[][] clears = new float[layout.length][];
			for (int i = 0; i < layout.length; i++) {
				colours[i] = targets.write(layout[i]);
				clears[i] = new float[] {0, 0, 0, 1};
			}
			MetalBridge.renderBegin(enc, colours, clears, targets.depth(0), true, 1.0f, W, H);

			// Pre-draw full-screen background quad at deeper depth 0.75 with green (0, 180, 0, 255).
			drawBackgroundQuad(ctx, enc, layout, model.rootFolder().union().colorFormats(), owned);

			long zeroBlock = MetalBridge.newBuffer(ctx, 4096);
			owned.add(zeroBlock);
			delegate = new GbufferDelegate(plans, new IdentityBindings(targets, zeroBlock, plans));
			delegate.begin(enc, true);
			delegate.phase(GbufferPhase.OPAQUE);

			List<UniformDescription> uniforms = uniformsOf(targetPipeline);
			BackendRenderPipeline backendPipeline = BackendPassHarness.detachedPipeline(ARMOR_GLINT, uniforms,
				format.getVertexSize());
			GpuBufferSlice dtSlice = makeTransforms(ctx, owned);
			GpuBufferSlice globalsSlice = makeGlobals(ctx, 0.8f, owned);
			GpuBufferSlice dummySlice = makeDummyUbo(ctx, owned);

			// Single quad spanning [-0.8, 0.8] x [-0.5, 0.5] at z=0.0 (depth 0.50 < background 0.75), UVs u in [0.0, 1.0].
			GpuBuffer vbuf = buildSingleCutoutQuad(ctx, format, owned);
			GpuBuffer ibuf = buildIndices(ctx, owned);

			GbufferDelegate activeDelegate = delegate;
			delegate.passKind(PassKind.GBUFFERS, () -> {
				RenderPassBackend pass = BackendPassHarness.openPass(encoder, true, W, H, activeDelegate);
				pass.setPipeline(backendPipeline);
				bindStandardUniforms(pass, uniforms, dtSlice, globalsSlice, dummySlice, cutoutView, glintView, sampler);
				pass.setVertexBuffer(0, new GpuBufferSlice(vbuf, 0, vbuf.size()));
				pass.setIndexBuffer(ibuf, IndexType.SHORT);
				pass.drawIndexed(6, 1, 0, 0, 0);
			});
			delegate.end(enc);
			MetalBridge.endEncoders(enc);
			MetalBridge.commitAndWait(enc);

			byte[] out = readTargetPixels(ctx, enc, targets.write(0), owned);
			// Opaque left half (x = 18): base red (128, 0, 0) + glint (41, 0, 41) -> (169, 0, 41, 255).
			assertPixel("opaque left half", 169, 0, 41, 255, pixelAt(out, 18, H / 2), 3);
			// Cutout right half (x = 46): discarded in Pass 1 -> MUST keep exact background green (0, 180, 0, 255), zero glint bleed.
			assertPixel("cutout right half", 0, 180, 0, 255, pixelAt(out, 46, H / 2), 2);
		} finally {
			if (delegate != null) {
				delegate.close();
			}
			targets.release();
			owned.release();
			if (set.plans() != null) {
				set.plans().close();
			}
			cutoutView.close();
			glintView.close();
			sampler.close();
			cutoutTex.close();
			glintTex.close();
			device.close();
		}
	}

	/**
	 * GPU test 6: cross-group switchGroup inside afterDraw when gbuffers_entities writes group 0 (colortex0..7) and
	 * gbuffers_armor_glint writes group 1 (colortex0, colortex8). Drives a real redirected pass with PassSplitter across
	 * two consecutive draws without calling setPipeline in between, verifying both draws split, render base + glint,
	 * and restore cleanly.
	 */
	@Test
	void crossGroupGlintOverlaySplitsAndRestoresAcrossTwoDraws(@TempDir Path temp) throws Exception {
		Path packDir = crossGroupPack(temp.resolve("pack-cross-group"));
		PackModel model;
		try (PackSource source = PackSource.open(packDir)) {
			model = PackModel.load(source, StandardMacros.engine(), "en_us", new Properties());
		}
		assertTrue(model.problems().isEmpty(), "test pack problems: " + model.problems());
		CustomUniforms custom = CustomUniforms.of(model);

		GpuDevice device = BackendPassHarness.newDevice();
		long ctx = BackendPassHarness.contextOf(device);
		CommandEncoderBackend encoder = (CommandEncoderBackend) BackendPassHarness.newEncoder(ctx);
		long enc = BackendPassHarness.encoderHandle(encoder);
		GbufferFixtures.Owned owned = new GbufferFixtures.Owned();

		GpuTexture baseTex = device.createTexture("base", GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.RGBA8_UNORM, 4, 4, 1, 1);
		GpuTexture glintTex = device.createTexture("glint", GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.RGBA8_UNORM, 4, 4, 1, 1);
		GpuSampler sampler = device.createSampler(AddressMode.REPEAT, AddressMode.REPEAT, FilterMode.NEAREST,
			FilterMode.NEAREST, 1, OptionalDouble.empty());
		GpuTextureView baseView = device.createTextureView(baseTex);
		GpuTextureView glintView = device.createTextureView(glintTex);
		uploadBaseAndGlintTextures(ctx, baseTex, glintTex);

		List<RenderPipeline> gamePipelines = allGamePipelines();
		RenderPipeline targetPipeline = RenderPipelines.ARMOR_CUTOUT_NO_CULL_GLINT;
		VertexFormat format = targetPipeline.getVertexFormatBinding(0);
		assertNotNull(format);

		DimensionSet set = DimensionSet.load(ctx, "combined-glint-cross-group", model, model.rootFolder(), custom, RGBA8,
			model.rootFolder().union().colorFormats(), gamePipelines, copy -> null);
		Targets targets = new Targets(set.dimension().union(), model.properties().bufferSizes(), set.usedTargets(),
			false, false, W, H, Targets.engineTextures(ctx), null);
		GbufferDelegate delegate = null;
		try {
			assertTrue(set.absent() == 0, "all test pack programs must run: " + set.notes());
			assertTrue(targets.create());
			GbufferPlans plans = set.plans();
			assertNotNull(plans);
			assertEquals(0, plans.stats().lateBuilds(), "pre-build must cover all combined glint states");
			assertEquals(2, plans.groups(GbufferPhase.OPAQUE), "gbuffers_entities (0..7) + gbuffers_armor_glint (0,8) must form 2 groups");

			GbufferPlans.Plan plan = plans.planOf(ARMOR_GLINT, new int[] {format.getVertexSize()});
			assertNotNull(plan);
			GbufferPlans.PackVariant pv = (GbufferPlans.PackVariant) plan.variant(PassKind.GBUFFERS, GbufferPhase.OPAQUE);
			assertNotNull(pv);
			assertNotNull(pv.glintOverlay());
			assertNotEquals(pv.group(), pv.glintOverlay().group(), "base and glintOverlay must live in different attachment groups");

			// Pre-clear group 1's extra target (colortex8) to (0, 0, 0, 1) before the pass loads it on split.
			MetalBridge.renderBegin(enc, new long[] {targets.write(8)}, new float[][] {{0, 0, 0, 1}}, 0, false, 0f, W, H);
			MetalBridge.endEncoders(enc);

			long zeroBlock = MetalBridge.newBuffer(ctx, 4096);
			owned.add(zeroBlock);
			delegate = new GbufferDelegate(plans, new IdentityBindings(targets, zeroBlock, plans));
			delegate.phase(GbufferPhase.OPAQUE);

			List<UniformDescription> uniforms = uniformsOf(targetPipeline);
			BackendRenderPipeline backendPipeline = BackendPassHarness.detachedPipeline(ARMOR_GLINT, uniforms,
				format.getVertexSize());
			GpuBufferSlice dtSlice = makeTransforms(ctx, owned);
			GpuBufferSlice globalsSlice = makeGlobals(ctx, 0.8f, owned);
			GpuBufferSlice dummySlice = makeDummyUbo(ctx, owned);
			GpuBuffer vbuf = buildTwoQuads(ctx, format, owned);
			GpuBuffer ibuf = buildIndices(ctx, owned);

			int[] group0Layout = plans.layout(GbufferPhase.OPAQUE, 0);
			long[] group0Colours = new long[group0Layout.length];
			float[][] group0Clears = new float[group0Layout.length][];
			for (int i = 0; i < group0Layout.length; i++) {
				group0Colours[i] = targets.write(group0Layout[i]);
				group0Clears[i] = new float[] {0, 0, 0, 1};
			}

			AtomicInteger groupSplits = new AtomicInteger();
			MetalHooks.encoderTrace = new MetalHooks.EncoderTrace() {
				@Override
				public void begin(String why, int mode, boolean endedPrevious, long[] colors, int[] loads, long depth,
						boolean clearDepth) {
					if ("group".equals(why)) {
						groupSplits.incrementAndGet();
					}
				}

				@Override
				public void split(String why, long texture) {
				}

				@Override
				public void restore(String pipeline) {
				}
			};
			RenderPassDescriptor descriptor = BackendPassHarness.passDescriptor(encoder, ctx, "cross-group glint", W, H);
			GbufferDelegate activeDelegate = delegate;
			try {
				MetalHooks.setRedirector(opened -> new MetalHooks.Redirect(group0Colours, group0Clears, W, H,
					targets.depth(0), 1.0f, activeDelegate));
				delegate.passKind(PassKind.GBUFFERS, () -> {
					RenderPassBackend pass = encoder.createRenderPass(descriptor);
					pass.setPipeline(backendPipeline);
					bindStandardUniforms(pass, uniforms, dtSlice, globalsSlice, dummySlice, baseView, glintView, sampler);
					pass.setVertexBuffer(0, new GpuBufferSlice(vbuf, 0, vbuf.size()));
					pass.setIndexBuffer(ibuf, IndexType.SHORT);
					// Draw 1 (quad 0) + Draw 2 (quad 1) consecutively without setPipeline: each must split 0->1->0.
					pass.drawIndexed(6, 1, 0, 0, 0);
					pass.drawIndexed(6, 1, 6, 0, 0);
					encoder.submitRenderPass();
					encoder.submit();
				});
			} finally {
				MetalHooks.setRedirector(null);
				MetalHooks.encoderTrace = null;
			}

			assertEquals(List.of(), delegate.warnings(), "no cross-group glint draw may be dropped");
			assertEquals(4, groupSplits.get(), "two draws must split group 0->1 and 1->0 twice (4 group switches)");

			byte[] color0 = readTargetPixels(ctx, enc, targets.write(0), owned);
			byte[] color8 = readTargetPixels(ctx, enc, targets.write(8), owned);
			assertPixel("cross-group draw 1 colortex0", 169, 0, 41, 255, pixelAt(color0, 18, H / 2), 3);
			assertPixel("cross-group draw 2 colortex0", 169, 0, 41, 255, pixelAt(color0, 46, H / 2), 3);
			assertPixel("cross-group draw 1 colortex8", 41, 0, 41, 255, pixelAt(color8, 18, H / 2), 3);
			assertPixel("cross-group draw 2 colortex8", 41, 0, 41, 255, pixelAt(color8, 46, H / 2), 3);
		} finally {
			if (delegate != null) {
				delegate.close();
			}
			targets.release();
			owned.release();
			if (set.plans() != null) {
				set.plans().close();
			}
			baseView.close();
			glintView.close();
			sampler.close();
			baseTex.close();
			glintTex.close();
			device.close();
		}
	}

	private static List<RenderPipeline> allGamePipelines() {
		// Mirror Engine.gamePipelines(), and place ITEM_CUTOUT_GLINT after ITEM_CUTOUT so the combined-glint variant
		// overwrites the shared ("minecraft:pipeline/item_cutout", "36") plan entry: plain ITEM_CUTOUT must still keep
		// combinedGlint=false and preserve DynamicTransforms.TextureMat.
		List<RenderPipeline> all = new ArrayList<>(GbufferFixtures.gamePipelines());
		all.add(RenderPipelines.ITEM_CUTOUT);
		all.add(RenderPipelines.ITEM_CUTOUT_GLINT);
		return all;
	}

	private static void assertPixel(String label, int r, int g, int b, int a, int[] actual, int tol) {
		assertEquals(r, actual[0], tol, label + " R " + Arrays.toString(actual));
		assertEquals(g, actual[1], tol, label + " G " + Arrays.toString(actual));
		assertEquals(b, actual[2], tol, label + " B " + Arrays.toString(actual));
		assertEquals(a, actual[3], tol, label + " A " + Arrays.toString(actual));
	}

	private static int[][] drawCombinedGlint(Path temp, PassKind kind, RenderPipeline targetPipeline, float glintAlpha,
			boolean secondDraw) throws Exception {
		String pipelineName = targetPipeline.getLocation().toString();
		String location = GbufferMapping.locationOf(targetPipeline.getLocation().getPath());
		boolean dedicatedCombined = GbufferMapping.isCombinedGlint(location);
		Path packDir = minimalPack(temp.resolve("pack-" + kind + "-" + glintAlpha));
		PackModel model;
		try (PackSource source = PackSource.open(packDir)) {
			model = PackModel.load(source, StandardMacros.engine(), "en_us", new Properties());
		}
		assertTrue(model.problems().isEmpty(), "test pack problems: " + model.problems());
		CustomUniforms custom = CustomUniforms.of(model);

		GpuDevice device = BackendPassHarness.newDevice();
		long ctx = BackendPassHarness.contextOf(device);
		Object encoder = BackendPassHarness.newEncoder(ctx);
		long enc = BackendPassHarness.encoderHandle(encoder);
		GbufferFixtures.Owned owned = new GbufferFixtures.Owned();

		GpuTexture baseTex = device.createTexture("base", GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.RGBA8_UNORM, 4, 4, 1, 1);
		GpuTexture glintTex = device.createTexture("glint", GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.RGBA8_UNORM, 4, 4, 1, 1);
		GpuSampler sampler = device.createSampler(AddressMode.REPEAT, AddressMode.REPEAT, FilterMode.NEAREST,
			FilterMode.NEAREST, 1, OptionalDouble.empty());
		GpuTextureView baseView = device.createTextureView(baseTex);
		GpuTextureView glintView = device.createTextureView(glintTex);
		uploadBaseAndGlintTextures(ctx, baseTex, glintTex);

		List<RenderPipeline> gamePipelines = allGamePipelines();
		VertexFormat format = targetPipeline.getVertexFormatBinding(0);
		assertNotNull(format, pipelineName + " must have a vertex format");

		DimensionSet set = DimensionSet.load(ctx, "combined-glint-test", model, model.rootFolder(), custom, RGBA8,
			model.rootFolder().union().colorFormats(), gamePipelines, copy -> null);
		Targets targets = new Targets(set.dimension().union(), model.properties().bufferSizes(), set.usedTargets(),
			false, false, W, H, Targets.engineTextures(ctx), null);
		GbufferDelegate delegate = null;
		try {
			assertTrue(set.absent() == 0, "all test pack programs must run: " + set.notes());
			assertTrue(targets.create());
			GbufferPlans plans = set.plans();
			assertNotNull(plans);
			assertEquals(0, plans.stats().lateBuilds(), "pre-build must cover all combined glint states");
			GbufferPlans.Plan plan = plans.planOf(pipelineName, new int[] {format.getVertexSize()});
			assertNotNull(plan, "plan must exist for " + pipelineName);
			GbufferPlans.PackVariant pv = plan.variant(kind, GbufferPhase.OPAQUE) instanceof GbufferPlans.PackVariant v ? v : null;
			assertNotNull(pv, pipelineName + " must resolve to PackVariant in " + kind);
			if (kind == PassKind.SHADOW) {
				assertEquals("shadow_entities", pv.program());
				assertFalse(pv.combinedGlint(), "shadow variant must not flag combinedGlint");
				assertNull(pv.glintOverlay(), "shadow variant must have no glintOverlay");
			} else {
				assertEquals(kind == PassKind.HAND ? "gbuffers_hand" : "gbuffers_entities", pv.program());
				assertEquals(dedicatedCombined, pv.combinedGlint(),
					"combinedGlint must only be baked on dedicated combined-glint locations, never shared item_cutout");
				assertNotNull(pv.glintOverlay(), "base variant must carry companion glintOverlay");
				assertEquals("gbuffers_armor_glint", pv.glintOverlay().program());
				assertFalse(pv.glintOverlay().combinedGlint());
				assertNull(pv.glintOverlay().glintOverlay());
			}

			long readTarget;
			if (kind == PassKind.SHADOW) {
				long shadowColor = ShaderNative.textureNew(ctx, RGBA8, ShaderNative.TYPE_2D, W, H, 1, 1,
					ShaderNative.USAGE_RENDER_TARGET | ShaderNative.USAGE_SHADER_READ, ShaderNative.STORAGE_PRIVATE);
				long shadowDepth = ShaderNative.textureNew(ctx, MetalBridge.pixelFormat(GpuFormat.D32_FLOAT),
					ShaderNative.TYPE_2D, W, H, 1, 1, ShaderNative.USAGE_RENDER_TARGET, ShaderNative.STORAGE_PRIVATE);
				owned.add(shadowColor);
				owned.add(shadowDepth);
				MetalBridge.renderBegin(enc, new long[] {shadowColor}, new float[][] {{0, 0, 0, 1}},
					shadowDepth, true, 1.0f, W, H);
				readTarget = shadowColor;
			} else {
				int[] layout = plans.layout(GbufferPhase.OPAQUE);
				long[] colours = new long[layout.length];
				float[][] clears = new float[layout.length][];
				for (int i = 0; i < layout.length; i++) {
					colours[i] = targets.write(layout[i]);
					clears[i] = new float[] {0, 0, 0, 1};
				}
				MetalBridge.renderBegin(enc, colours, clears, targets.depth(0), true, 1.0f, W, H);
				readTarget = targets.write(0);
			}

			long zeroBlock = MetalBridge.newBuffer(ctx, 4096);
			owned.add(zeroBlock);
			delegate = new GbufferDelegate(plans, new IdentityBindings(targets, zeroBlock, plans));
			delegate.begin(enc, true);
			delegate.phase(GbufferPhase.OPAQUE);
			if (kind == PassKind.HAND) {
				float[] id = new float[16];
				new Matrix4f().get(id);
				delegate.setHandProjection(id);
			} else if (kind == PassKind.SHADOW) {
				delegate.shadowView(new Matrix4f(), new Matrix4f());
			}

			List<UniformDescription> uniforms = uniformsOf(targetPipeline);
			BackendRenderPipeline backendPipeline = BackendPassHarness.detachedPipeline(pipelineName, uniforms,
				format.getVertexSize());
			GpuBufferSlice dtSlice = makeTransforms(ctx, owned);
			GpuBufferSlice globalsSlice = makeGlobals(ctx, glintAlpha, owned);
			GpuBufferSlice dummySlice = makeDummyUbo(ctx, owned);
			GpuBuffer vbuf = buildTwoQuads(ctx, format, owned);
			GpuBuffer ibuf = buildIndices(ctx, owned);

			GbufferDelegate activeDelegate = delegate;
			delegate.passKind(kind, () -> {
				RenderPassBackend pass = BackendPassHarness.openPass(encoder, true, W, H, activeDelegate);
				pass.setPipeline(backendPipeline);
				bindStandardUniforms(pass, uniforms, dtSlice, globalsSlice, dummySlice, baseView, glintView, sampler);
				pass.setVertexBuffer(0, new GpuBufferSlice(vbuf, 0, vbuf.size()));
				pass.setIndexBuffer(ibuf, IndexType.SHORT);
				// Draw 1: quad 0 (indices 0..5). MetalRenderPass loops do { drawIndexed } while (delegate.afterDraw(enc)).
				pass.drawIndexed(6, 1, 0, 0, 0);
				if (secondDraw) {
					// Draw 2 immediately on the SAME pipeline without calling setPipeline again: quad 1 (indices 6..11).
					pass.drawIndexed(6, 1, 6, 0, 0);
				}
			});
			delegate.end(enc);
			MetalBridge.endEncoders(enc);
			MetalBridge.commitAndWait(enc);

			byte[] out = readTargetPixels(ctx, enc, readTarget, owned);
			// Quad 0 center x ≈ 0.275 * W (18), y = H/2 (32); Quad 1 center x ≈ 0.725 * W (46), y = H/2 (32).
			return new int[][] {
				pixelAt(out, 18, H / 2),
				pixelAt(out, 46, H / 2)
			};
		} finally {
			if (delegate != null) {
				delegate.close();
			}
			targets.release();
			owned.release();
			if (set.plans() != null) {
				set.plans().close();
			}
			baseView.close();
			glintView.close();
			sampler.close();
			baseTex.close();
			glintTex.close();
			device.close();
		}
	}

	private static void uploadBaseAndGlintTextures(long ctx, GpuTexture baseTex, GpuTexture glintTex) {
		// Base texture: left half (u < 0.5) red (128, 0, 0, 255), right half (u >= 0.5) green (0, 200, 0, 255).
		byte[] basePixels = new byte[4 * 4 * 4];
		for (int y = 0; y < 4; y++) {
			for (int x = 0; x < 4; x++) {
				int off = (y * 4 + x) * 4;
				if (x < 2) {
					basePixels[off] = (byte) 128;
				} else {
					basePixels[off + 1] = (byte) 200;
				}
				basePixels[off + 3] = (byte) 255;
			}
		}
		assertTrue(ShaderNative.textureUpload(ctx, MetalBridge.textureHandle(baseTex), basePixels, 16, 0, 0, 0, 0, 0, 0, 4, 4, 1));

		// Glint texture: unshifted quadrant (u < 0.5, v < 0.5) black; shifted quadrant (u >= 0.5, v >= 0.5) purple (128, 0, 128, 255).
		byte[] glintPixels = new byte[4 * 4 * 4];
		for (int y = 0; y < 4; y++) {
			for (int x = 0; x < 4; x++) {
				int off = (y * 4 + x) * 4;
				if (x >= 2 && y >= 2) {
					glintPixels[off] = (byte) 128;
					glintPixels[off + 2] = (byte) 128;
				}
				glintPixels[off + 3] = (byte) 255;
			}
		}
		assertTrue(ShaderNative.textureUpload(ctx, MetalBridge.textureHandle(glintTex), glintPixels, 16, 0, 0, 0, 0, 0, 0, 4, 4, 1));
	}

	private static List<UniformDescription> uniformsOf(RenderPipeline targetPipeline) {
		List<UniformDescription> uniforms = new ArrayList<>();
		for (var group : targetPipeline.getBindGroupLayouts()) {
			uniforms.addAll(group.uniforms());
		}
		return uniforms;
	}

	private static GpuBufferSlice makeTransforms(long ctx, GbufferFixtures.Owned owned) {
		GpuBuffer dtBuf = MetalBridge.newGpuBuffer(ctx, 192);
		owned.add(MetalBridge.bufferHandle(dtBuf));
		long dtAt = MetalBridge.bufferAddress(dtBuf);
		float[] idMat = new Matrix4f().get(new float[16]);
		float[] shiftMat = new Matrix4f().translation(0.5f, 0.5f, 0.0f).get(new float[16]);
		for (int i = 0; i < 16; i++) {
			MemoryUtil.memPutFloat(dtAt + 4L * i, idMat[i]);
			MemoryUtil.memPutFloat(dtAt + 64 + 4L * i, shiftMat[i]);
		}
		for (int i = 0; i < 4; i++) {
			MemoryUtil.memPutFloat(dtAt + 128 + 4L * i, 1.0f);
		}
		return new GpuBufferSlice(dtBuf, 0, 192);
	}

	private static GpuBufferSlice makeGlobals(long ctx, float glintAlpha, GbufferFixtures.Owned owned) {
		GpuBuffer globalsBuf = MetalBridge.newGpuBuffer(ctx, 64);
		owned.add(MetalBridge.bufferHandle(globalsBuf));
		long globAt = MetalBridge.bufferAddress(globalsBuf);
		MemoryUtil.memPutInt(globAt, 0);
		MemoryUtil.memPutInt(globAt + 4, 0);
		MemoryUtil.memPutInt(globAt + 8, 0);
		MemoryUtil.memPutFloat(globAt + 12, glintAlpha);
		return new GpuBufferSlice(globalsBuf, 0, 64);
	}

	private static GpuBufferSlice makeDummyUbo(long ctx, GbufferFixtures.Owned owned) {
		GpuBuffer dummyUbo = MetalBridge.newGpuBuffer(ctx, 256);
		owned.add(MetalBridge.bufferHandle(dummyUbo));
		return new GpuBufferSlice(dummyUbo, 0, 256);
	}

	private static void bindStandardUniforms(RenderPassBackend pass, List<UniformDescription> uniforms,
			GpuBufferSlice dtSlice, GpuBufferSlice globalsSlice, GpuBufferSlice dummySlice,
			GpuTextureView baseView, GpuTextureView glintView, GpuSampler sampler) {
		for (int i = 0; i < uniforms.size(); i++) {
			UniformDescription u = uniforms.get(i);
			switch (u.name()) {
				case "DynamicTransforms" -> pass.setUniform(i, dtSlice);
				case "Globals" -> pass.setUniform(i, globalsSlice);
				case "Sampler0" -> pass.setUniform(i, new TextureViewAndSampler(baseView, sampler));
				case "GlintSampler" -> pass.setUniform(i, new TextureViewAndSampler(glintView, sampler));
				case "Sampler1", "Sampler2" -> pass.setUniform(i, new TextureViewAndSampler(baseView, sampler));
				default -> pass.setUniform(i, dummySlice);
			}
		}
	}

	private static byte[] readTargetPixels(long ctx, long enc, long target, GbufferFixtures.Owned owned) {
		long readBuf = MetalBridge.newBuffer(ctx, (long) W * H * 4);
		owned.add(readBuf);
		MetalBridge.readTexture(enc, target, W, H, 4, readBuf);
		MetalBridge.endEncoders(enc);
		MetalBridge.commitAndWait(enc);
		byte[] out = new byte[W * H * 4];
		MemorySegment.ofAddress(MetalBridge.bufferContents(readBuf)).reinterpret(out.length).asByteBuffer().get(out);
		return out;
	}

	private static void drawBackgroundQuad(long ctx, long enc, int[] layout, java.util.Map<Integer, String> colorFormats,
			GbufferFixtures.Owned owned) {
		int[] formats = new int[layout.length];
		for (int i = 0; i < layout.length; i++) {
			formats[i] = TargetFormats.of(colorFormats.get(layout[i]), layout[i]).format();
		}
		String msl = """
			#include <metal_stdlib>
			using namespace metal;
			struct VOut { float4 position [[position]]; };
			vertex VOut bgVs(uint vid [[vertex_id]]) {
				VOut o;
				o.position = float4(vid == 1 ? 3.0 : -1.0, vid == 2 ? 3.0 : -1.0, 0.75, 1.0);
				return o;
			}
			struct FOut { float4 c0 [[color(0)]]; };
			fragment FOut bgFs(VOut in [[stage_in]]) {
				FOut o;
				o.c0 = float4(0.0, 180.0 / 255.0, 0.0, 1.0);
				return o;
			}
			""";
		ShaderNative.Compiled lib = ShaderNative.libraryNew(ctx, msl, ShaderNative.MSL_3_1, ShaderNative.MATH_PACKS, true);
		assertTrue(lib.ok(), "background library failed: " + lib.error());
		try {
			int[] desc = GbufferPlans.descriptorWords(GbufferPlans.vertexWords(0, List.of()), layout, formats,
				Set.of(0), target -> null, MetalBridge.topologyClass(PrimitiveTopology.TRIANGLES), true);
			long pso = MetalBridge.pipelineNew(ctx, lib.library(), "bgVs", lib.library(), "bgFs", desc);
			owned.add(pso);
			long depthState = MetalBridge.depthStateNew(ctx, MetalBridge.compareWord(CompareOp.LESS_THAN_OR_EQUAL), true);
			owned.add(depthState);
			MetalBridge.renderPipeline(enc, pso, depthState, false, false, 0f, 0f,
				MetalBridge.primitive(PrimitiveTopology.TRIANGLES));
			MetalBridge.renderDraw(enc, 3, 1, 0, 0);
		} finally {
			MetalBridge.release(lib.library());
		}
	}

	private static int[] pixelAt(byte[] rgba, int x, int y) {
		int off = (y * W + x) * 4;
		return new int[] {rgba[off] & 0xff, rgba[off + 1] & 0xff, rgba[off + 2] & 0xff, rgba[off + 3] & 0xff};
	}

	private static GpuBuffer buildSingleCutoutQuad(long ctx, VertexFormat format, GbufferFixtures.Owned owned) {
		int stride = format.getVertexSize();
		byte[] bytes = new byte[stride * 4];
		ByteBuffer out = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
		float[][] pos = {{-0.8f, -0.5f, 0.0f}, {0.8f, -0.5f, 0.0f}, {0.8f, 0.5f, 0.0f}, {-0.8f, 0.5f, 0.0f}};
		float[][] uv = {{0.0f, 0.1f}, {1.0f, 0.1f}, {1.0f, 0.9f}, {0.0f, 0.9f}};
		for (int v = 0; v < 4; v++) {
			int base = stride * v;
			for (VertexFormatElement element : format.getElements()) {
				int at = base + element.offset();
				switch (element.name()) {
					case "Position" -> {
						out.putFloat(at, pos[v][0]);
						out.putFloat(at + 4, pos[v][1]);
						out.putFloat(at + 8, pos[v][2]);
					}
					case "Color" -> Arrays.fill(bytes, at, at + 4, (byte) 0xff);
					case "UV0" -> {
						out.putFloat(at, uv[v][0]);
						out.putFloat(at + 4, uv[v][1]);
					}
					case "UV1", "UV2", "UV3" -> {
						out.putShort(at, (short) 0);
						out.putShort(at + 2, (short) 0);
					}
					case "Normal" -> bytes[at + 2] = (byte) 127;
					default -> {
					}
				}
			}
		}
		return GbufferFixtures.gpuBuffer(ctx, bytes, owned);
	}

	private static GpuBuffer buildTwoQuads(long ctx, VertexFormat format, GbufferFixtures.Owned owned) {
		int stride = format.getVertexSize();
		byte[] bytes = new byte[stride * 8];
		ByteBuffer out = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
		float[][][] quads = {
			{{-0.8f, -0.5f, 0.0f}, {-0.1f, -0.5f, 0.0f}, {-0.1f, 0.5f, 0.0f}, {-0.8f, 0.5f, 0.0f}},
			{{0.1f, -0.5f, 0.0f}, {0.8f, -0.5f, 0.0f}, {0.8f, 0.5f, 0.0f}, {0.1f, 0.5f, 0.0f}}
		};
		float[][] uv = {{0.1f, 0.1f}, {0.3f, 0.1f}, {0.3f, 0.3f}, {0.1f, 0.3f}};
		for (int q = 0; q < 2; q++) {
			for (int v = 0; v < 4; v++) {
				int base = stride * (q * 4 + v);
				for (VertexFormatElement element : format.getElements()) {
					int at = base + element.offset();
					switch (element.name()) {
						case "Position" -> {
							out.putFloat(at, quads[q][v][0]);
							out.putFloat(at + 4, quads[q][v][1]);
							out.putFloat(at + 8, quads[q][v][2]);
						}
						case "Color" -> Arrays.fill(bytes, at, at + 4, (byte) 0xff);
						case "UV0" -> {
							out.putFloat(at, uv[v][0]);
							out.putFloat(at + 4, uv[v][1]);
						}
						case "UV1", "UV2", "UV3" -> {
							out.putShort(at, (short) 0);
							out.putShort(at + 2, (short) 0);
						}
						case "Normal" -> bytes[at + 2] = (byte) 127;
						default -> {
						}
					}
				}
			}
		}
		return GbufferFixtures.gpuBuffer(ctx, bytes, owned);
	}

	private static GpuBuffer buildIndices(long ctx, GbufferFixtures.Owned owned) {
		ByteBuffer idx = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
		for (int q = 0; q < 2; q++) {
			int first = q * 4;
			for (int k : new int[] {0, 1, 2, 0, 2, 3}) {
				idx.putShort((short) (first + k));
			}
		}
		return GbufferFixtures.gpuBuffer(ctx, idx.array(), owned);
	}

	private record IdentityBindings(Targets targets, long zeroBlock, GbufferPlans plans) implements GbufferDelegate.Bindings {
		@Override
		public long[] frameBlock(String program) {
			return new long[] {this.zeroBlock, 0};
		}

		@Override
		public long[] customBlock() {
			return null;
		}

		@Override
		public long[] block(String name) {
			return new long[] {this.zeroBlock, 0};
		}

		@Override
		public long texture(String colortexName, boolean write) {
			int index = ProgramRequests.targetIndex(colortexName);
			return index >= 0 && index < this.targets.count()
				? write ? this.targets.write(index) : this.targets.read(index) : 0;
		}

		@Override
		public long depth(String name) {
			return this.targets.depth(0);
		}

		@Override
		public long[] phaseColours(GbufferPhase phase, int group) {
			int[] layout = this.plans.layout(phase, group);
			long[] colours = new long[layout.length];
			for (int i = 0; i < layout.length; i++) {
				colours[i] = this.targets.write(layout[i]);
			}
			return colours;
		}

		@Override
		public long noise() {
			return 0;
		}

		@Override
		public long defaultTexture(String name) {
			return 0;
		}

		@Override
		public void projection(float[] out) {
			new Matrix4f().get(out);
		}
	}
}
