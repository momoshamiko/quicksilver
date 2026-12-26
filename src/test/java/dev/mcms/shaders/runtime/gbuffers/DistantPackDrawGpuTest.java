// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.gbuffers;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.pipeline.PipelineBuilder;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.frontend.FrontendCommandEncoder;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainRenderPass;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiVertexBufferWrapper;
import dev.mcms.metal.BackendPassHarness;
import dev.mcms.metal.MetalBridge;
import dev.mcms.metal.MetalHooks;
import dev.mcms.metal.distant.PackTerrainFixtures;
import dev.mcms.metal.distant.PackTerrainFixtures.Section;
import dev.mcms.metal.distant.PackTerrainFixtures.Square;
import dev.mcms.shaders.metal.ShaderNative;
import dev.mcms.shaders.runtime.distant.DistantFrame;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Distant Horizons 3.5.0's terrain through a pack, on Metal (ADR 0019): the game's own compiler builds {@link DistantPipelines#drawn} from this
 * mod's shader files, the pass with DH's label goes into the pack's colours, the pipeline finds the plan by its name and its 24-byte vertex, and
 * the pack's program draws the squares DH's own core wrote, each at its own place, whole and front side up, with the shared quad indices.
 * A pass the engine does not redirect shows nothing.
 */
@Tag("gpu")
class DistantPackDrawGpuTest {

	private static final int W = 32, H = 16;
	private static final int STRIDE = DistantPipelines.FORMAT_24.getVertexSize();
	/**
	 * The pack's program: it places a vertex with the draw block's model-view and looks down, x to the right and z to the bottom. As in a
	 * translated program, y is flipped at the end, so the picture is upside down and OpenGL's front faces are Metal's.
	 */
	private static final String PACK_MSL = """
		#include <metal_stdlib>
		using namespace metal;
		struct VIn { ushort3 pos [[attribute(0)]]; float4 colour [[attribute(1)]]; };
		struct VOut { float4 position [[position]]; float4 colour; };
		vertex VOut vs_pack(VIn in [[stage_in]], constant uchar* draw [[buffer(25)]]) {
			float4x4 modelView = *reinterpret_cast<constant float4x4*>(draw + MODEL_VIEW_OFFSET);
			float4 at = modelView * float4(float3(in.pos), 1.0);
			VOut o;
			o.position = float4(at.x / 16.0 - 1.0, -(1.0 - at.z / 8.0), 0.5, 1.0);
			o.colour = in.colour;
			return o;
		}
		fragment float4 fs_pack(VOut in [[stage_in]]) { return in.colour; }
		""";

	private static @Nullable String previousMslCache;

	@BeforeAll
	static void disableMslCache() {
		// Headless tests have no Fabric game directory for the MSL disk cache.
		previousMslCache = System.getProperty("mcms.metal.mslCache");
		System.setProperty("mcms.metal.mslCache", "false");
	}

	@AfterAll
	static void restoreMslCache() {
		if (previousMslCache == null) {
			System.clearProperty("mcms.metal.mslCache");
		} else {
			System.setProperty("mcms.metal.mslCache", previousMslCache);
		}
	}

	/** The shader files as the game reads them from the mod's resources. */
	private static final class ModShaders implements ShaderSource {
		@Override
		public @Nullable String getShader(Identifier id, ShaderType type) {
			String file = "/assets/" + id.getNamespace() + "/shaders/" + id.getPath() + (type == ShaderType.VERTEX ? ".vsh" : ".fsh");
			try (InputStream in = DistantPackDrawGpuTest.class.getResourceAsStream(file)) {
				return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}

		@Override
		public @Nullable CachedIncludeSource getInclude(Identifier id) {
			return null;
		}

		@Override
		public void close() {
		}
	}

	private static ByteBuffer quadIndices() {
		ByteBuffer data = ByteBuffer.allocateDirect(12).order(ByteOrder.LITTLE_ENDIAN);
		for (int index : new int[] {0, 1, 2, 2, 3, 0}) {
			data.putShort((short) index);
		}
		return data.flip();
	}

	/** Draws two sections, and gives the pack's colour target, or DH's own when nothing redirects the pass. */
	private static byte[] drawTwoSections(boolean opaque, boolean redirected) throws Exception {
		RenderPipeline pipeline = DistantPipelines.drawn(opaque);
		// The name the engine plans under (DistantPipelines.pipelines), which the drawn pipeline has to have too.
		String name = DistantPipelines.pipelines(STRIDE).get(opaque ? 0 : 1).getLocation().toString();
		GbufferPhase phase = opaque ? GbufferPhase.DISTANT : GbufferPhase.TRANSLUCENT;
		GpuDevice device = BackendPassHarness.newDevice();
		long pso = 0L, depthState = 0L, packColour = 0L, distantDepth = 0L, readBack = 0L;
		GbufferDelegate delegate = null;
		try (PipelineBuilder builder = new PipelineBuilder(device); ModShaders shaders = new ModShaders()) {
			FrontendCommandEncoder encoder = (FrontendCommandEncoder) device.createCommandEncoder();
			Object backend = MetalBridge.encoder(encoder.backend());
			long ctx = MetalBridge.ctx(backend), enc = MetalBridge.enc(backend);
			RenderPassLayout layout = RenderPassLayout.simple("Color + Depth", GpuFormat.RGBA8_UNORM, GpuFormat.D32_FLOAT);

			packColour = MetalBridge.newTexture(ctx, GpuFormat.RGBA8_UNORM, W, H, true);
			distantDepth = MetalBridge.newTexture(ctx, GpuFormat.D32_FLOAT, W, H, false);
			readBack = MetalBridge.newBuffer(ctx, (long) W * H * 4);
			MetalBridge.renderBegin(enc, new long[] {packColour}, new float[][] {{0f, 0f, 0f, 1f}}, distantDepth, true, 1f, W, H);
			MetalBridge.endEncoders(enc);
			pso = packPipeline(ctx);
			depthState = MetalBridge.depthStateNew(ctx, MetalBridge.compareWord(CompareOp.ALWAYS_PASS), false);
			GbufferPlans.DepthBinding depth = new GbufferPlans.DepthBinding(depthState, 0f, 0f);
			GbufferPlans.PackVariant program = new GbufferPlans.Pack(pso, pso, depth, depth, pipeline.isCull(), false,
				MetalBridge.primitive(pipeline.getPrimitiveTopology()), opaque ? "dh_terrain" : "dh_water", 0, 0f, false,
				null, List.of(), List.of(), List.of(), -1, -1, PrologueFacts.NONE, false, 0);
			DistantFrame frame = new DistantFrame();
			delegate = new GbufferDelegate(GbufferPlans.forTestLayouts(Map.of(name,
				Map.of(GbufferPlans.layoutKey(new int[] {STRIDE}), new OnePhasePlan(name, phase, program)))), new DistantBindings(frame));
			long[] colours = {packColour};
			EngineRedirector redirector = new EngineRedirector((which, group) -> which == phase && group == 0 ? colours : null,
				distantDepth, distantDepth, W, H, null, delegate);
			redirector.distantPass(!opaque);
			if (redirected) {
				GbufferDelegate.install(delegate);
				MetalHooks.setRedirector(redirector);
			}

			IDhApiVertexBufferWrapper red = PackTerrainFixtures.buffer(device, "red", Square.of(4, 0xFFFF0000).vertices(), 4);
			IDhApiVertexBufferWrapper green = PackTerrainFixtures.buffer(device, "green", Square.of(8, 0xFF00FF00).vertices(), 4);
			IDhApiVertexBufferWrapper[] none = {};
			List<Section> sections = List.of(section(opaque, 10, 5, red, none), section(opaque, 20, 8, green, none));
			try (GpuTexture dhColour = device.createTexture("dh colour", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_SRC
						| GpuTexture.USAGE_COPY_DST, GpuFormat.RGBA8_UNORM, W, H, 1, 1);
					GpuTexture dhDepth = device.createTexture("dh depth", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_DST,
						GpuFormat.D32_FLOAT, W, H, 1, 1);
					GpuTextureView colourView = device.createTextureView(dhColour);
					GpuTextureView depthView = device.createTextureView(dhDepth);
					GpuBuffer indices = device.createBuffer(() -> "quads", GpuBuffer.USAGE_INDEX, quadIndices());
					CompiledRenderPipeline compiled = builder.compilePipeline(pipeline, layout.subpass(0), shaders).finishCompile()) {
				assertNotNull(compiled, "the game compiles the mod's shaders");
				Object compiledBackend = GbufferPlans.backendOf(compiled);
				assertEquals(name, MetalBridge.pipelineName(compiledBackend));
				assertArrayEquals(new int[] {STRIDE}, MetalBridge.pipelineStrides(compiledBackend));

				((CommandEncoder) encoder).clearColorAndDepthTextures(dhColour, new org.joml.Vector4f(0f, 0f, 0f, 1f), dhDepth, 0.0);
				try (RenderPass pass = ((CommandEncoder) encoder).createRenderPass(() -> EngineRedirector.DISTANT_TERRAIN_PASS, layout,
						colourView, Optional.empty(), depthView, OptionalDouble.empty())) {
					pass.setPipeline(compiled);
					pass.setIndexBuffer(indices, IndexType.SHORT);
					PackTerrainFixtures.draw(pass, opaque ? EDhApiTerrainRenderPass.OPAQUE : EDhApiTerrainRenderPass.TRANSPARENT, sections,
						8, 0, 4, frame::setDrawOffset);
				}
				MetalBridge.endEncoders(enc);
				MetalBridge.readTexture(enc, redirected ? packColour : MetalBridge.viewHandle(colourView), W, H, 4, readBack);
				MetalBridge.commitAndWait(enc);
				assertEquals(List.of(), delegate.warnings(), "no draw is dropped");
				red.close();
				green.close();
				return MemorySegment.ofAddress(MetalBridge.bufferContents(readBack)).reinterpret((long) W * H * 4).toArray(JAVA_BYTE);
			}
		} finally {
			MetalHooks.setRedirector(null);
			GbufferDelegate.install(null);
			if (delegate != null) {
				delegate.close();
			}
			for (long handle : new long[] {pso, depthState, packColour, distantDepth, readBack}) {
				if (handle != 0L) {
					MetalBridge.release(handle);
				}
			}
			device.close();
		}
	}

	private static Section section(boolean opaque, int x, int z, IDhApiVertexBufferWrapper buffer, IDhApiVertexBufferWrapper[] none) {
		IDhApiVertexBufferWrapper[] one = {buffer};
		return new Section(x, 0, z, opaque ? one : none, none, opaque ? none : one);
	}

	/** Red covers x 2 to 6, z 1 to 5, and green x 12 to 20, z 4 to 12: the corners (10, 5) and (20, 8) less the camera at (8, 4). */
	private static void assertBothSquares(byte[] pixels) {
		for (int z = 0; z < H; z++) {
			for (int x = 0; x < W; x++) {
				int at = ((H - 1 - z) * W + x) * 4;
				boolean red = x >= 2 && x < 6 && z >= 1 && z < 5;
				boolean green = x >= 12 && x < 20 && z >= 4 && z < 12;
				assertEquals(red ? 255 : 0, pixels[at] & 0xFF, "red at " + x + ", " + z);
				assertEquals(green ? 255 : 0, pixels[at + 1] & 0xFF, "green at " + x + ", " + z);
			}
		}
	}

	@Test
	void theOpaqueTerrainDrawsThroughThePacksDhTerrain() throws Exception {
		assertBothSquares(drawTwoSections(true, true));
	}

	@Test
	void theWaterDrawsThroughThePacksDhWater() throws Exception {
		assertBothSquares(drawTwoSections(false, true));
	}

	@Test
	void withoutTheEnginesRedirectTheModsOwnShaderShowsNothing() throws Exception {
		// The clear colour, alpha included: the mod's own shader would write transparent black.
		byte[] cleared = new byte[W * H * 4];
		for (int i = 3; i < cleared.length; i += 4) {
			cleared[i] = (byte) 255;
		}
		assertArrayEquals(cleared, drawTwoSections(true, false));
	}

	private static long packPipeline(long ctx) {
		int[] vertex = GbufferPlans.vertexWords(STRIDE, List.of(
			new int[] {0, 0, MetalBridge.vertexFormat(GpuFormat.RGB16_UINT)},
			new int[] {1, 8, MetalBridge.vertexFormat(GpuFormat.RGBA8_UNORM)}));
		int[] descriptor = GbufferPlans.descriptorWords(vertex, new int[] {0}, new int[] {MetalBridge.pixelFormat(GpuFormat.RGBA8_UNORM)},
			Set.of(0), target -> null, MetalBridge.topologyClass(PrimitiveTopology.TRIANGLES), true);
		String msl = PACK_MSL.replace("MODEL_VIEW_OFFSET", Integer.toString(GbufferDelegate.drawOffset("modelViewMatrix")));
		ShaderNative.Compiled library = ShaderNative.libraryNew(ctx, msl, ShaderNative.MSL_3_1, ShaderNative.MATH_PACKS, true);
		assertTrue(library.ok(), "the pack's test program failed: " + library.error());
		try {
			return MetalBridge.pipelineNew(ctx, library.library(), "vs_pack", library.library(), "fs_pack", descriptor);
		} finally {
			MetalBridge.release(library.library());
		}
	}

	private record OnePhasePlan(String location, GbufferPhase phase, GbufferPlans.Variant program) implements GbufferPlans.Plan {
		@Override
		public GbufferPlans.@Nullable Variant variant(PassKind kind, GbufferPhase which, GbufferMapping.Domain domain) {
			return kind == PassKind.GBUFFERS && which == this.phase ? this.program : null;
		}

		@Override
		public String reason(PassKind kind, GbufferPhase which, GbufferMapping.Domain domain) {
			return "";
		}
	}

	/** The engine's side of a frame that draws DH: nothing but DH's frame state, with an identity view. */
	private record DistantBindings(DistantFrame frame) implements GbufferDelegate.Bindings {
		@Override
		public DistantFrame distantFrame() {
			return this.frame;
		}

		@Override
		public long @Nullable [] frameBlock(String program) {
			return null;
		}

		@Override
		public long @Nullable [] customBlock() {
			return null;
		}

		@Override
		public long @Nullable [] block(String name) {
			return null;
		}

		@Override
		public long texture(String colortexName, boolean write) {
			return 0L;
		}

		@Override
		public long depth(String name) {
			return 0L;
		}

		@Override
		public long noise() {
			return 0L;
		}

		@Override
		public long defaultTexture(String name) {
			return 0L;
		}

		@Override
		public void projection(float[] out) {
			new Matrix4f().get(out);
		}
	}
}
