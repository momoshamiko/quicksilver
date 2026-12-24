// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.gbuffers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.PolygonMode;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.frontend.FrontendCommandEncoder;
import dev.mcms.metal.BackendPassHarness;
import dev.mcms.metal.MetalBridge;
import dev.mcms.shaders.metal.ShaderNative;
import dev.mcms.shaders.runtime.uniforms.FrameUniforms;
import java.util.List;
import java.util.Map;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

/** One name and layout, two real game pipelines. Only the last registration is available to plan the draw. */
@Tag("gpu")
class BoundPolygonModeGpuTest {
	private static final Identifier ID = Identifier.fromNamespaceAndPath("test", "pipeline/triangle");
	private static final int W = 64, H = 32;
	private static String previousCache;

	@BeforeAll
	static void headless() throws Exception {
		previousCache = System.setProperty("mcms.metal.mslCache", "false");
		if (RenderSystem.tryGetDevice() == null) {
			RenderSystem.initRenderThread();
			RenderSystem.initRenderer(BackendPassHarness.newDevice());
		}
	}

	@AfterAll
	static void restoreCache() {
		if (previousCache == null) System.clearProperty("mcms.metal.mslCache");
		else System.setProperty("mcms.metal.mslCache", previousCache);
	}

	@Test
	void packFillsDespiteWireframeRegistration() {
		draw(true, PolygonMode.FILL, PolygonMode.WIREFRAME);
	}

	@Test
	void packKeepsIntentionalWireframe() {
		draw(true, PolygonMode.WIREFRAME, PolygonMode.FILL);
	}

	@Test
	void gameCopyFillsDespiteWireframeRegistration() {
		draw(false, PolygonMode.FILL, PolygonMode.WIREFRAME);
	}

	@Test
	void gameCopyKeepsIntentionalWireframe() {
		draw(false, PolygonMode.WIREFRAME, PolygonMode.FILL);
	}

	private static RenderPipeline pipeline(PolygonMode mode) {
		return RenderPipeline.builder().withLocation(ID).withVertexShader(ID).withFragmentShader(ID)
			.withVertexBinding(0, DefaultVertexFormat.POSITION).withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.withPolygonMode(mode).withCull(false).withColorTargetState(ColorTargetState.DEFAULT).build();
	}

	private record TriangleShaders() implements ShaderSource {
		@Override public String getShader(Identifier id, ShaderType type) {
			return type == ShaderType.VERTEX
				? "#version 450\nlayout(location=0) in vec3 Position; void main() { gl_Position = vec4(Position, 1.0); }\n"
				: "#version 450\nlayout(location=0) out vec4 pixel; void main() { pixel = vec4(1.0); }\n";
		}
		@Override public CachedIncludeSource getInclude(Identifier id) { throw new AssertionError(id); }
		@Override public void close() { }
	}

	private record Plan(String location, GbufferPlans.Variant variant) implements GbufferPlans.Plan {
		@Override public GbufferPlans.Variant variant(PassKind kind, GbufferPhase phase, GbufferMapping.Domain domain) {
			return variant;
		}
		@Override public String reason(PassKind kind, GbufferPhase phase, GbufferMapping.Domain domain) { return ""; }
	}

	private static void draw(boolean pack, PolygonMode boundMode, PolygonMode registeredMode) {
		var device = RenderSystem.getDevice();
		var encoder = ((FrontendCommandEncoder) device.createCommandEncoder()).backend();
		long ctx = MetalBridge.ctx(encoder), enc = MetalBridge.enc(encoder);
		RenderPipeline registered = pipeline(registeredMode);
		RenderPipeline replacement = pack ? registered
			: GbufferPlans.copyWithTargets(registered, new GpuFormat[] {GpuFormat.RGBA8_UNORM}, "/copy");
		try (var shaders = new TriangleShaders();
				var bound = device.compilePipeline(pipeline(boundMode), shaders, Runnable::run).join().finishCompile();
				var compiled = device.compilePipeline(replacement, shaders, Runnable::run).join().finishCompile()) {
			// Both variants use the same white shader. The game copy itself has the registered mode, not the bound one.
			var depth = new GbufferPlans.DepthBinding(0, 0, 0);
			int primitive = MetalBridge.primitive(PrimitiveTopology.TRIANGLES);
			boolean wire = registered.getPolygonMode() == PolygonMode.WIREFRAME;
			GbufferPlans.Variant variant;
			if (pack) {
				long pso = MetalBridge.pipelineVariant(GbufferPlans.backendOf(compiled), false);
				assertTrue(pso != 0, "missing triangle pipeline");
				variant = new GbufferPlans.Pack(0, pso, depth, depth, false, wire, primitive, "gbuffers_basic", 0, 0,
					false, null, List.of(), List.of(), List.of(), -1, -1, PrologueFacts.NONE, false, 0);
			} else {
				var copy = new GbufferPlans.CopyRef(replacement);
				copy.compiled = compiled;
				variant = new GbufferPlans.Game(copy, depth, depth, false, wire, primitive);
			}
			String name = registered.getLocation().toString();
			int[] strides = {registered.getVertexFormatBindings().getFirst().getVertexSize()};
			var plans = GbufferPlans.forTestLayouts(Map.of(name, Map.of(GbufferPlans.layoutKey(strides), new Plan(name, variant))));
			var delegate = new GbufferDelegate(plans, new GbufferFixtures.Bindings(null, 0, null, new FrameUniforms()));
			long target = MetalBridge.newTexture(ctx, GpuFormat.RGBA8_UNORM, W, H, false);
			long vertices = MetalBridge.newBuffer(ctx, 6 * strides[0]);
			try {
				var positions = MemoryUtil.memFloatBuffer(MetalBridge.bufferContents(vertices), 18);
				for (float x : new float[] {-0.5f, 0.5f}) {
					positions.put(x - 0.375f).put(-0.75f).put(0.5f);
					positions.put(x + 0.375f).put(-0.75f).put(0.5f);
					positions.put(x).put(0.75f).put(0.5f);
				}
				MetalBridge.renderBegin(enc, new long[] {target}, new float[][] {{0, 0, 0, 1}}, 0, false, 0, W, H);
				delegate.begin(enc, false);
				MetalBridge.vertexBuffer(enc, GbufferDelegate.VERTEX_DATA_SLOT, vertices, 0);
				var pass = BackendPassHarness.openPass(encoder, false, W, H, delegate);
				pass.setPipeline((BackendRenderPipeline) GbufferPlans.backendOf(bound));
				pass.draw(3, 1, 0, 0);
				// A selection without a backend must return to the plan, not inherit the previous triangle's mode.
				assertNotNull(delegate.select(enc, name, null, strides, List.of()));
				assertTrue(delegate.beforeDraw(enc));
				MetalBridge.renderDraw(enc, 3, 1, 3, 0);
				delegate.end(enc);
				MetalBridge.endEncoders(enc);
				MetalBridge.commitAndWait(enc);
				byte[] pixels = new byte[W * H * 4];
				assertTrue(ShaderNative.textureRead(ctx, target, 0, 0, 0, 0, 0, W, H, 1, pixels, W * 4, pixels.length));
				assertTriangle(pixels, 0, boundMode);
				assertTriangle(pixels, W / 2, registeredMode);
			} finally {
				delegate.close();
				MetalBridge.release(vertices);
				MetalBridge.release(target);
			}
		}
	}

	private static void assertTriangle(byte[] pixels, int left, PolygonMode mode) {
		int written = 0;
		for (int y = 0; y < H; y++) {
			for (int x = left; x < left + W / 2; x++) {
				if (pixels[4 * (y * W + x)] != 0) written++;
			}
		}
		assertTrue(written > 0, mode + " must draw edges, not drop the triangle");
		assertEquals(mode == PolygonMode.FILL ? 255 : 0, pixels[4 * (H / 2 * W + left + W / 4)] & 255,
			mode + " triangle interior at x=" + (left + W / 4));
	}
}
