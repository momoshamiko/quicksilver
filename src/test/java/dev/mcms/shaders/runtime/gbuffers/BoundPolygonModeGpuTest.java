// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.gbuffers;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_compilation_status_success;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_compile_into_spv;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_compiler_initialize;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_compiler_release;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_glsl_fragment_shader;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_glsl_vertex_shader;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_result_get_bytes;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_result_get_compilation_status;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_result_get_error_message;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_result_release;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.PolygonMode;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.frontend.FrontendCommandEncoder;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import dev.mcms.metal.BackendPassHarness;
import dev.mcms.metal.MetalBridge;
import dev.mcms.shaders.metal.ShaderNative;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

/**
 * Verifies ADR 0016 on Minecraft 26.4: when two {@link RenderPipeline} objects share one location and vertex layout
 * while differing in {@link PolygonMode}, redirected draws through both {@link GbufferPlans.PackVariant} and
 * {@link GbufferPlans.GameVariant} copies must honor the actually bound Metal pipeline's triangle fill mode, and a
 * subsequent no-backend selection must return to the planned variant's fill mode without leaking state.
 */
@Tag("gpu")
class BoundPolygonModeGpuTest {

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

	private static final int W = 64, H = 32;
	private static final int LEFT_CENTER_X = 16, RIGHT_CENTER_X = 48, CENTER_Y = 20;
	private static final GbufferPhase PHASE = GbufferPhase.TRANSLUCENT;
	private static final Identifier LOCATION = Identifier.fromNamespaceAndPath("testmod", "pipeline/duplicate_polygon_mode");
	private static final String NAME = LOCATION.toString();
	private static final VertexFormat FORMAT = DefaultVertexFormat.POSITION;
	private static final int[] STRIDES = {FORMAT.getVertexSize()};

	/**
	 * Two side-by-side triangles in NDC (Y flipped by SPIRV-Cross and the pack shader, placing the base at y = 4 and
	 * the apex at y = 28): left triangle in x in [0, 31] with interior probe point (16, 20), right triangle in x in
	 * [32, 63] with interior probe point (48, 20). Both probe points sit cleanly inside each triangle away from the
	 * 1 px wireframe edges.
	 */
	private static final float[] TRIANGLE_POSITIONS = {
		// Left triangle (vertices 0..2)
		-0.90f, -0.75f, 0.5f,
		-0.10f, -0.75f, 0.5f,
		-0.50f,  0.75f, 0.5f,
		// Right triangle (vertices 3..5)
		 0.10f, -0.75f, 0.5f,
		 0.90f, -0.75f, 0.5f,
		 0.50f,  0.75f, 0.5f,
	};

	static final String GAME_VS = """
		#version 450
		layout(location = 0) in vec3 inPos;
		void main() {
			gl_Position = vec4(inPos, 1.0);
		}
		""";

	static final String GAME_FS = """
		#version 450
		layout(location = 0) out vec4 fragColor;
		void main() {
			fragColor = vec4(1.0, 1.0, 1.0, 1.0);
		}
		""";

	private static final String PACK_MSL = """
		#include <metal_stdlib>
		using namespace metal;
		struct VIn { float3 pos [[attribute(0)]]; };
		struct VOut { float4 position [[position]]; };
		vertex VOut vs_pack(VIn in [[stage_in]]) {
			VOut o;
			o.position = float4(in.pos.x, -in.pos.y, in.pos.z, 1.0);
			return o;
		}
		fragment float4 fs_pack(VOut in [[stage_in]]) {
			return float4(1.0, 1.0, 1.0, 1.0);
		}
		""";

	@Test
	void packFillsDespiteWireframeRegistration() throws Exception {
		runPackCase(PolygonMode.WIREFRAME, PolygonMode.FILL);
	}

	@Test
	void packKeepsIntentionalWireframe() throws Exception {
		runPackCase(PolygonMode.FILL, PolygonMode.WIREFRAME);
	}

	@Test
	void gameCopyFillsDespiteWireframeRegistration() throws Exception {
		runGameCopyCase(PolygonMode.WIREFRAME, PolygonMode.FILL);
	}

	@Test
	void gameCopyKeepsIntentionalWireframe() throws Exception {
		runGameCopyCase(PolygonMode.FILL, PolygonMode.WIREFRAME);
	}

	private static void runPackCase(PolygonMode registeredMode, PolygonMode boundMode) throws Exception {
		RenderPipeline registered = gamePipeline(registeredMode);
		RenderPipeline bound = gamePipeline(boundMode);
		assertSharedIdentity(registered, bound);

		GpuDevice device = BackendPassHarness.newDevice();
		try {
			FrontendCommandEncoder cmd = (FrontendCommandEncoder) ((FrontendGpuDevice) device).createCommandEncoder();
			Object encoder = MetalBridge.encoder(cmd.backend());
			long ctx = MetalBridge.ctx(encoder);
			long enc = MetalBridge.enc(encoder);
			RenderPassLayout.Subpass subpass = GbufferPlans.subpassFor("bound_poly_pack",
				new GpuFormat[] {GpuFormat.RGBA8_UNORM}, false);

			long packPso = 0L;
			long depthState = 0L;
			try (SpvModule vs = compileSpv(device, "bound_poly_vs", GAME_VS, ShaderType.VERTEX);
				SpvModule fs = compileSpv(device, "bound_poly_fs", GAME_FS, ShaderType.FRAGMENT);
				CompiledRenderPipeline boundCompiled = compilePipeline(device, bound, vs, fs, subpass)) {
				BackendRenderPipeline boundBackend = (BackendRenderPipeline) GbufferPlans.backendOf(boundCompiled);
				assertCompiledBackend(boundBackend, boundMode);

				packPso = compilePackPso(ctx);
				depthState = MetalBridge.depthStateNew(ctx, MetalBridge.compareWord(CompareOp.ALWAYS_PASS), false);
				GbufferPlans.DepthBinding depth = new GbufferPlans.DepthBinding(depthState, 0f, 0f);
				GbufferPlans.PackVariant variant = new GbufferPlans.Pack(
					packPso, packPso, depth, depth,
					registered.isCull(),
					registered.getPolygonMode() == PolygonMode.WIREFRAME,
					MetalBridge.primitive(registered.getPrimitiveTopology()),
					"gbuffers_entities_translucent", 0, 0f, false,
					null, List.of(), List.of(), List.of(), -1, -1, PrologueFacts.NONE, false, 0);

				byte[] pixels = renderBothTriangles(device, encoder, ctx, enc, variant, boundBackend);
				assertTriangleMode(pixels, 0, W / 2, LEFT_CENTER_X, boundMode, "bound pack draw");
				assertTriangleMode(pixels, W / 2, W, RIGHT_CENTER_X, registeredMode, "no-backend pack draw");
			} finally {
				if (packPso != 0L) {
					MetalBridge.release(packPso);
				}
				if (depthState != 0L) {
					MetalBridge.release(depthState);
				}
			}
		} finally {
			device.close();
		}
	}

	private static void runGameCopyCase(PolygonMode registeredMode, PolygonMode boundMode) throws Exception {
		RenderPipeline registered = gamePipeline(registeredMode);
		RenderPipeline bound = gamePipeline(boundMode);
		assertSharedIdentity(registered, bound);

		GpuFormat[] formats = {GpuFormat.RGBA8_UNORM};
		RenderPipeline copy = GbufferPlans.copyWithTargets(registered, formats, "/qs_bound_poly");
		assertEquals(registeredMode, copy.getPolygonMode(), "the game copy inherits the registered polygon mode");

		GpuDevice device = BackendPassHarness.newDevice();
		try {
			FrontendCommandEncoder cmd = (FrontendCommandEncoder) ((FrontendGpuDevice) device).createCommandEncoder();
			Object encoder = MetalBridge.encoder(cmd.backend());
			long ctx = MetalBridge.ctx(encoder);
			long enc = MetalBridge.enc(encoder);
			RenderPassLayout.Subpass subpass = GbufferPlans.subpassFor("bound_poly_game", formats, false);

			long depthState = 0L;
			try (SpvModule vs = compileSpv(device, "bound_poly_vs", GAME_VS, ShaderType.VERTEX);
				SpvModule fs = compileSpv(device, "bound_poly_fs", GAME_FS, ShaderType.FRAGMENT);
				CompiledRenderPipeline boundCompiled = compilePipeline(device, bound, vs, fs, subpass);
				CompiledRenderPipeline copyCompiled = compilePipeline(device, copy, vs, fs, subpass)) {
				BackendRenderPipeline boundBackend = (BackendRenderPipeline) GbufferPlans.backendOf(boundCompiled);
				assertCompiledBackend(boundBackend, boundMode);
				boolean registeredWireframe = registeredMode == PolygonMode.WIREFRAME;
				assertEquals(registeredWireframe,
					MetalBridge.pipelineWireframe(GbufferPlans.backendOf(copyCompiled), !registeredWireframe),
					"the compiled game copy must carry the registered polygon mode");

				GbufferPlans.CopyRef copyRef = new GbufferPlans.CopyRef(copy, formats, subpass, subpass);
				copyRef.compiled = copyCompiled;
				copyRef.compiledNoDepth = copyCompiled;

				depthState = MetalBridge.depthStateNew(ctx, MetalBridge.compareWord(CompareOp.ALWAYS_PASS), false);
				GbufferPlans.DepthBinding depth = new GbufferPlans.DepthBinding(depthState, 0f, 0f);
				GbufferPlans.GameVariant variant = new GbufferPlans.Game(
					copyRef, depth, depth,
					registered.isCull(),
					registeredWireframe,
					MetalBridge.primitive(registered.getPrimitiveTopology()));

				byte[] pixels = renderBothTriangles(device, encoder, ctx, enc, variant, boundBackend);
				assertTriangleMode(pixels, 0, W / 2, LEFT_CENTER_X, boundMode, "bound game-copy draw");
				assertTriangleMode(pixels, W / 2, W, RIGHT_CENTER_X, registeredMode, "no-backend game-copy draw");
			} finally {
				if (depthState != 0L) {
					MetalBridge.release(depthState);
				}
			}
		} finally {
			device.close();
		}
	}

	private static byte[] renderBothTriangles(GpuDevice device, Object encoder, long ctx, long enc,
			GbufferPlans.Variant variant, BackendRenderPipeline boundBackend) {
		GbufferPlans.Plan plan = new SingleVariantPlan(NAME, variant);
		GbufferPlans plans = GbufferPlans.forTestLayouts(
			Map.of(NAME, Map.of(GbufferPlans.layoutKey(STRIDES), plan)));
		GbufferDelegate delegate = new GbufferDelegate(plans, new MinimalBindings());
		long color = 0L;
		long readBuf = 0L;
		try {
			color = MetalBridge.newTexture(ctx, GpuFormat.RGBA8_UNORM, W, H, true);
			readBuf = MetalBridge.newBuffer(ctx, (long) W * H * 4);
			ByteBuffer vertexBytes = floatBytes(TRIANGLE_POSITIONS);
			try (GpuBuffer vertexBuf = device.createBuffer(
					() -> "bound_poly_vertices", GpuBuffer.USAGE_VERTEX, vertexBytes)) {
				MetalBridge.renderBegin(enc, new long[] {color}, new float[][] {{0f, 0f, 0f, 1f}}, 0L, false, 1f, W, H);
				delegate.phase(PHASE);
				delegate.reversedDepth(false);
				delegate.begin(enc, false);

				RenderPassBackend pass = BackendPassHarness.openPass(encoder, false, W, H, delegate);
				pass.setVertexBuffer(0, vertexBuf.slice(0, vertexBytes.capacity()));

				// Left triangle: bound through MetalRenderPass.setPipeline(boundBackend).
				pass.setPipeline(boundBackend);
				pass.draw(3, 1, 0, 0);

				// Right triangle: selected without a backend pipeline; must revert to the planned mode.
				assertNotNull(delegate.select(enc, NAME, null, STRIDES, List.of()),
					"no-backend selection must resolve and bind the planned variant");
				assertTrue(delegate.beforeDraw(enc), "no-backend draw must not be dropped");
				MetalBridge.renderDraw(enc, 3, 1, 3, 0);

				delegate.end(enc);
				MetalBridge.endEncoders(enc);
				MetalBridge.readTexture(enc, color, W, H, 4, readBuf);
				MetalBridge.commitAndWait(enc);

				assertEquals(List.of(), delegate.warnings(), "no draw should be dropped");
				return MemorySegment.ofAddress(MetalBridge.bufferContents(readBuf))
					.reinterpret((long) W * H * 4)
					.toArray(JAVA_BYTE);
			}
		} finally {
			delegate.close();
			if (readBuf != 0L) {
				MetalBridge.release(readBuf);
			}
			if (color != 0L) {
				MetalBridge.release(color);
			}
		}
	}

	private static void assertSharedIdentity(RenderPipeline registered, RenderPipeline bound) {
		assertEquals(registered.getLocation(), bound.getLocation(), "both pipelines share one location");
		assertEquals(registered.getVertexFormatBindings(), bound.getVertexFormatBindings(),
			"both pipelines share one vertex layout");
		assertNotEquals(registered.getPolygonMode(), bound.getPolygonMode(),
			"registered and bound pipelines must exercise opposite polygon modes");
	}

	private static void assertCompiledBackend(@Nullable BackendRenderPipeline backend, PolygonMode expectedMode) {
		assertNotNull(backend, "compiled pipeline must expose a Metal backend pipeline");
		assertEquals(NAME, MetalBridge.pipelineName(backend), "compiled pipeline keeps its location name");
		assertArrayEquals(STRIDES, MetalBridge.pipelineStrides(backend), "compiled pipeline keeps its vertex stride");
		boolean expectedWireframe = expectedMode == PolygonMode.WIREFRAME;
		assertEquals(expectedWireframe, MetalBridge.pipelineWireframe(backend, !expectedWireframe),
			"MetalBridge.pipelineWireframe must report the compiled pipeline's polygon mode");
	}

	private static void assertTriangleMode(byte[] pixels, int xStart, int xEnd, int centerX, PolygonMode expected,
			String label) {
		int centerRed = red(pixels, centerX, CENTER_Y);
		int lit = 0;
		for (int y = 0; y < H; y++) {
			for (int x = xStart; x < xEnd; x++) {
				if (red(pixels, x, y) > 0) {
					lit++;
				}
			}
		}
		int bottomEdgeLit = 0;
		for (int y = 26; y <= 29; y++) {
			if (red(pixels, centerX, y) > 0) {
				bottomEdgeLit++;
			}
		}
		assertTrue(lit > 0, label + " must rasterize triangle pixels (draw must not be empty)");
		assertTrue(bottomEdgeLit > 0, label + " must rasterize triangle edges");
		if (expected == PolygonMode.FILL) {
			assertEquals(255, centerRed, label + " must fill the triangle interior");
		} else {
			assertEquals(0, centerRed, label + " must leave the triangle interior hollow in wireframe mode");
		}
	}

	private static int red(byte[] pixels, int x, int y) {
		return pixels[(y * W + x) * 4] & 0xFF;
	}

	private static RenderPipeline gamePipeline(PolygonMode mode) {
		return RenderPipeline.builder()
			.withLocation(LOCATION)
			.withVertexShader(Identifier.fromNamespaceAndPath("minecraft", "core/position"))
			.withFragmentShader(Identifier.fromNamespaceAndPath("minecraft", "core/position"))
			.withDepthStencilState(Optional.empty())
			.withPolygonMode(mode)
			.withCull(false)
			.withVertexBinding(0, FORMAT)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.withColorTargetState(ColorTargetState.DEFAULT)
			.build();
	}

	static CompiledRenderPipeline compilePipeline(GpuDevice device, RenderPipeline pipeline,
			SpvModule vs, SpvModule fs, RenderPassLayout.Subpass subpass) {
		List<CompiledRenderPipeline.CreateInfo.VertexBuffer> vertexBuffers = new ArrayList<>();
		List<CompiledRenderPipeline.CreateInfo.AttribBinding> attribs = new ArrayList<>();
		List<VertexFormat> bindings = pipeline.getVertexFormatBindings();
		int location = 0;
		for (int slot = 0; slot < bindings.size(); slot++) {
			VertexFormat format = bindings.get(slot);
			if (format == null) {
				continue;
			}
			vertexBuffers.add(new CompiledRenderPipeline.CreateInfo.VertexBuffer(
				slot, format.getVertexSize(), format.getStepRate()));
			for (VertexFormatElement element : format.getElements()) {
				attribs.add(new CompiledRenderPipeline.CreateInfo.AttribBinding(
					slot, location++, element.offset(), element.format()));
			}
		}
		CompiledRenderPipeline.CreateInfo info = new CompiledRenderPipeline.CreateInfo(
			pipeline.getLocation().toString(),
			List.of(vs, fs),
			vertexBuffers,
			attribs,
			List.of(),
			pipeline.pushConstantSize(),
			pipeline.getDepthStencilState(),
			pipeline.getPolygonMode(),
			pipeline.isCull(),
			pipeline.getColorTargetStates(),
			pipeline.getPrimitiveTopology(),
			subpass);
		return device.compilePipeline(info).finishCompile();
	}

	private static long compilePackPso(long ctx) {
		int[] vertex = GbufferPlans.vertexWords(FORMAT.getVertexSize(),
			List.of(new int[] {0, 0, MetalBridge.vertexFormat(GpuFormat.RGB32_FLOAT)}));
		int[] descriptor = GbufferPlans.descriptorWords(
			vertex,
			new int[] {0},
			new int[] {MetalBridge.pixelFormat(GpuFormat.RGBA8_UNORM)},
			Set.of(0),
			target -> null,
			MetalBridge.topologyClass(PrimitiveTopology.TRIANGLES),
			false);
		ShaderNative.Compiled lib = ShaderNative.libraryNew(ctx, PACK_MSL, ShaderNative.MSL_3_1,
			ShaderNative.MATH_PACKS, true);
		assertTrue(lib.ok(), "pack shader library failed: " + lib.error());
		try {
			return MetalBridge.pipelineNew(ctx, lib.library(), "vs_pack", lib.library(), "fs_pack", descriptor);
		} finally {
			MetalBridge.release(lib.library());
		}
	}

	static SpvModule compileSpv(GpuDevice device, String name, String glsl, ShaderType type) throws Exception {
		long compiler = shaderc_compiler_initialize();
		try {
			int kind = type == ShaderType.VERTEX ? shaderc_glsl_vertex_shader : shaderc_glsl_fragment_shader;
			long result = shaderc_compile_into_spv(compiler, glsl, kind, name, "main", 0L);
			try {
				if (shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success) {
					throw new IllegalStateException("shaderc failed for " + name + ": "
						+ shaderc_result_get_error_message(result));
				}
				ByteBuffer bytes = shaderc_result_get_bytes(result);
				ByteBuffer copy = MemoryUtil.memAlloc(bytes.remaining()).order(ByteOrder.LITTLE_ENDIAN);
				try {
					copy.put(bytes).flip();
					return device.createSpvModule(name, copy, type, "main");
				} catch (Exception e) {
					MemoryUtil.memFree(copy);
					throw e;
				}
			} finally {
				shaderc_result_release(result);
			}
		} finally {
			shaderc_compiler_release(compiler);
		}
	}

	static ByteBuffer floatBytes(float[] values) {
		ByteBuffer buffer = ByteBuffer.allocateDirect(values.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
		for (float value : values) {
			buffer.putFloat(value);
		}
		return buffer.flip();
	}

	private record SingleVariantPlan(String location, GbufferPlans.Variant variant) implements GbufferPlans.Plan {
		@Override
		public GbufferPlans.@Nullable Variant variant(PassKind kind, GbufferPhase phase, GbufferMapping.Domain domain) {
			return kind == PassKind.GBUFFERS && phase == PHASE && domain == GbufferMapping.Domain.ENTITY
				? this.variant : null;
		}

		@Override
		public String reason(PassKind kind, GbufferPhase phase, GbufferMapping.Domain domain) {
			return "";
		}
	}

	static final class MinimalBindings implements GbufferDelegate.Bindings {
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
