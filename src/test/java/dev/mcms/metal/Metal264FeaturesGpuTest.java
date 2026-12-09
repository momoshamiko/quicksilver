// Quicksilver: original code, Apache-2.0.
package dev.mcms.metal;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.device.GpuDebugOptions;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PolygonMode;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.renderpearl.api.pipeline.StencilTest;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Optional;
import org.joml.Vector4f;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

/**
 * End-to-end Metal GPU verification for the Minecraft 26.4 renderpearl backend additions:
 * multi-subpass {@code nextSubpass()} with {@code INPUT_ATTACHMENT} ({@code subpassLoad}), {@code StencilTest} and
 * {@code clearStencilTexture}, {@code setViewport}, sparse SPIR-V uniform bindings, DXGI surface rejection, and
 * {@link MetalBridge#withExtraColorFormats} for 5..8 color attachments.
 */
@Tag("gpu")
class Metal264FeaturesGpuTest {

	@org.junit.jupiter.api.BeforeAll
	static void noMslCache() {
		System.setProperty("mcms.metal.mslCache", "false");
	}

	private static final String FULLSCREEN_VS = """
		#version 450
		const vec2 POS[3] = vec2[](vec2(-1.0, -1.0), vec2(3.0, -1.0), vec2(-1.0, 3.0));
		void main() {
			gl_Position = vec4(POS[gl_VertexIndex], 0.0, 1.0);
		}
		""";

	private static final String LEFT_HALF_VS = """
		#version 450
		const vec2 POS[6] = vec2[](
			vec2(-1.0, -1.0), vec2(0.0, -1.0), vec2(0.0, 1.0),
			vec2(-1.0, -1.0), vec2(0.0, 1.0), vec2(-1.0, 1.0)
		);
		void main() {
			gl_Position = vec4(POS[gl_VertexIndex], 0.0, 1.0);
		}
		""";

	@Test
	void deviceLimitsFeaturesAndDxgiRejection() throws Exception {
		MetalDevice device = new MetalDevice();
		try {
			assertFalse(device.getDeviceInfo().features().dxgiSurface(), "Metal does not expose DXGI surfaces");
			assertEquals(1 << 27, device.getDeviceInfo().limits().maxTexelBufferElements());
			assertThrows(IllegalArgumentException.class, () -> device.createSurface(0L, () -> false, true));
		} finally {
			device.close();
		}
	}

	@Test
	void multiSubpassInputAttachmentReadsSubpass0EvenWithDontStore() throws Exception {
		int w = 16, h = 16;
		GpuDevice device = new MetalBackend().createDevice("SubpassTest", 1, debugOff());
		try {
			RenderPassLayout.Builder lb = RenderPassLayout.builder("two_subpass_oit");
			var att0 = lb.withAttachment(GpuFormat.RGBA8_UNORM);
			var att1 = lb.withAttachment(GpuFormat.RGBA8_UNORM);
			lb.withSubpass("write").withColorAttachment(att0);
			lb.withSubpass("resolve").withInputAttachment(att0).withColorAttachment(att1);
			RenderPassLayout layout = lb.build();

			String fsWrite = """
				#version 450
				layout(location = 0) out vec4 fragColor;
				void main() { fragColor = vec4(0.2, 0.4, 0.8, 1.0); }
				""";
			String fsResolve = """
				#version 450
				layout(input_attachment_index = 0, set = 0, binding = 0) uniform subpassInput u_in;
				layout(location = 0) out vec4 fragColor;
				void main() {
					vec4 s = subpassLoad(u_in);
					fragColor = vec4(1.0 - s.r, 1.0 - s.g, 1.0 - s.b, 1.0);
				}
				""";

			try (SpvModule vs = spv(device, "fs_vs", FULLSCREEN_VS, ShaderType.VERTEX);
				SpvModule f0 = spv(device, "write_fs", fsWrite, ShaderType.FRAGMENT);
				SpvModule f1 = spv(device, "resolve_fs", fsResolve, ShaderType.FRAGMENT);
				CompiledRenderPipeline p0 = device.compilePipeline(new CompiledRenderPipeline.CreateInfo(
					"sp0_write", List.of(vs, f0), List.of(), List.of(), List.of(), 0, null,
					PolygonMode.FILL, false, List.of(ColorTargetState.DEFAULT), PrimitiveTopology.TRIANGLES, layout.subpass(0))).finishCompile();
				CompiledRenderPipeline p1 = device.compilePipeline(new CompiledRenderPipeline.CreateInfo(
					"sp1_resolve", List.of(vs, f1), List.of(), List.of(),
					List.of(new CompiledRenderPipeline.CreateInfo.Uniform("u_in", 0, 0, UniformType.INPUT_ATTACHMENT, null)),
					0, null, PolygonMode.FILL, false, List.of(ColorTargetState.DEFAULT), PrimitiveTopology.TRIANGLES, layout.subpass(1))).finishCompile();
				GpuTexture t0 = device.createTexture("transient0", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.RGBA8_UNORM, w, h, 1, 1);
				GpuTexture t1 = device.createTexture("out1", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_SRC, GpuFormat.RGBA8_UNORM, w, h, 1, 1);
				GpuTextureView v0 = device.createTextureView(t0);
				GpuTextureView v1 = device.createTextureView(t1)) {

				var enc = device.createCommandEncoder();
				RenderPassDescriptor.Builder rb = RenderPassDescriptor.builder(() -> "two-subpass", layout);
				// Transient attachment: dontStore in Vulkan terms must still survive from subpass 0 to subpass 1 on Metal!
				rb.withAttachmentDontStore(v0, new Vector4f(0, 0, 0, 1));
				rb.withAttachment(v1, new Vector4f(0, 0, 0, 1));
				try (RenderPass pass = enc.createRenderPass(rb.build())) {
					pass.setPipeline(p0);
					pass.draw(3, 1, 0, 0);
					pass.nextSubpass();
					pass.setPipeline(p1);
					pass.setUniform("u_in", v0);
					pass.draw(3, 1, 0, 0);
				}

				byte[] pixels = readRgba8(device, enc, t1, w, h);
				for (int i = 0; i < w * h; i++) {
					int r = pixels[i * 4] & 0xFF;
					int g = pixels[i * 4 + 1] & 0xFF;
					int b = pixels[i * 4 + 2] & 0xFF;
					int a = pixels[i * 4 + 3] & 0xFF;
					assertEquals(204, r, 2, "R inverted at pixel " + i);
					assertEquals(153, g, 2, "G inverted at pixel " + i);
					assertEquals(51, b, 2, "B inverted at pixel " + i);
					assertEquals(255, a, "A at pixel " + i);
				}
			}
		} finally {
			device.close();
		}
	}

	@Test
	void stencilTestAndClearStencilMaskDraws() throws Exception {
		int w = 32, h = 16;
		GpuDevice device = new MetalBackend().createDevice("StencilTest", 1, debugOff());
		try {
			RenderPassLayout layout = RenderPassLayout.simple("color_ds", GpuFormat.RGBA8_UNORM, 1, GpuFormat.D32_FLOAT_S8_UINT);
			String fsGreen = """
				#version 450
				layout(location = 0) out vec4 fragColor;
				void main() { fragColor = vec4(0.0, 1.0, 0.0, 1.0); }
				""";
			String fsNoop = """
				#version 450
				layout(location = 0) out vec4 fragColor;
				void main() { fragColor = vec4(1.0, 0.0, 0.0, 1.0); }
				""";

			StencilTest.PerFace writeFace = new StencilTest.PerFace(
				StencilTest.Op.KEEP, StencilTest.Op.REPLACE, StencilTest.Op.KEEP,
				CompareOp.ALWAYS_PASS, (byte) 0xFF, (byte) 0xFF, (byte) 5);
			DepthStencilState writeDs = new DepthStencilState(CompareOp.ALWAYS_PASS, false, new StencilTest(writeFace, writeFace));

			StencilTest.PerFace testFace = new StencilTest.PerFace(
				StencilTest.Op.KEEP, StencilTest.Op.KEEP, StencilTest.Op.KEEP,
				CompareOp.EQUAL, (byte) 0xFF, (byte) 0x00, (byte) 5);
			DepthStencilState testDs = new DepthStencilState(CompareOp.ALWAYS_PASS, false, new StencilTest(testFace, testFace));

			ColorTargetState noWrite = new ColorTargetState(Optional.empty(), 0);

			try (SpvModule leftVs = spv(device, "left_vs", LEFT_HALF_VS, ShaderType.VERTEX);
				SpvModule fullVs = spv(device, "full_vs", FULLSCREEN_VS, ShaderType.VERTEX);
				SpvModule fNoop = spv(device, "noop_fs", fsNoop, ShaderType.FRAGMENT);
				SpvModule fGreen = spv(device, "green_fs", fsGreen, ShaderType.FRAGMENT);
				CompiledRenderPipeline pMask = device.compilePipeline(new CompiledRenderPipeline.CreateInfo(
					"stencil_mask", List.of(leftVs, fNoop), List.of(), List.of(), List.of(), 0, writeDs,
					PolygonMode.FILL, false, List.of(noWrite), PrimitiveTopology.TRIANGLES, layout.subpass(0))).finishCompile();
				CompiledRenderPipeline pDraw = device.compilePipeline(new CompiledRenderPipeline.CreateInfo(
					"stencil_draw", List.of(fullVs, fGreen), List.of(), List.of(), List.of(), 0, testDs,
					PolygonMode.FILL, false, List.of(ColorTargetState.DEFAULT), PrimitiveTopology.TRIANGLES, layout.subpass(0))).finishCompile();
				GpuTexture color = device.createTexture("color", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_SRC, GpuFormat.RGBA8_UNORM, w, h, 1, 1);
				GpuTexture ds = device.createTexture("ds", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_DST, GpuFormat.D32_FLOAT_S8_UINT, w, h, 1, 1);
				GpuTexture s8 = device.createTexture("s8", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_DST, GpuFormat.S8_UINT, w, h, 1, 1);
				GpuTextureView colorView = device.createTextureView(color);
				GpuTextureView dsView = device.createTextureView(ds)) {

				var enc = device.createCommandEncoder();
				enc.clearStencilTexture(s8, (byte) 7);
				enc.clearStencilTexture(ds, (byte) 0);

				RenderPassDescriptor.Builder rb = RenderPassDescriptor.builder(() -> "stencil-pass", layout);
				rb.withAttachment(colorView, new Vector4f(0, 0, 1, 1));
				rb.withAttachment(dsView); // load cleared stencil = 0
				try (RenderPass pass = enc.createRenderPass(rb.build())) {
					pass.setPipeline(pMask);
					pass.draw(6, 1, 0, 0);
					pass.setPipeline(pDraw);
					pass.draw(3, 1, 0, 0);
				}

				byte[] pixels = readRgba8(device, enc, color, w, h);
				for (int y = 0; y < h; y++) {
					for (int x = 0; x < w; x++) {
						int off = (y * w + x) * 4;
						boolean left = x < w / 2;
						assertEquals(0, pixels[off] & 0xFF, "R at (" + x + "," + y + ")");
						assertEquals(left ? 255 : 0, pixels[off + 1] & 0xFF, "G at (" + x + "," + y + ")");
						assertEquals(left ? 0 : 255, pixels[off + 2] & 0xFF, "B at (" + x + "," + y + ")");
					}
				}
			}
		} finally {
			device.close();
		}
	}

	@Test
	void clearDepthTextureOnCombinedDepthStencilPreservesStencil() throws Exception {
		int w = 32, h = 16;
		GpuDevice device = new MetalBackend().createDevice("StencilDepthDiscardTest", 1, debugOff());
		try {
			RenderPassLayout layout = RenderPassLayout.simple("color_ds", GpuFormat.RGBA8_UNORM, 1, GpuFormat.D32_FLOAT_S8_UINT);
			String fsGreen = """
				#version 450
				layout(location = 0) out vec4 fragColor;
				void main() { fragColor = vec4(0.0, 1.0, 0.0, 1.0); }
				""";
			String fsNoop = """
				#version 450
				layout(location = 0) out vec4 fragColor;
				void main() { fragColor = vec4(1.0, 0.0, 0.0, 1.0); }
				""";

			StencilTest.PerFace writeFace = new StencilTest.PerFace(
				StencilTest.Op.KEEP, StencilTest.Op.REPLACE, StencilTest.Op.KEEP,
				CompareOp.ALWAYS_PASS, (byte) 0xFF, (byte) 0xFF, (byte) 5);
			DepthStencilState writeDs = new DepthStencilState(CompareOp.ALWAYS_PASS, true, new StencilTest(writeFace, writeFace));

			StencilTest.PerFace testFace = new StencilTest.PerFace(
				StencilTest.Op.KEEP, StencilTest.Op.KEEP, StencilTest.Op.KEEP,
				CompareOp.EQUAL, (byte) 0xFF, (byte) 0x00, (byte) 5);
			DepthStencilState testDs = new DepthStencilState(CompareOp.ALWAYS_PASS, false, new StencilTest(testFace, testFace));

			ColorTargetState noWrite = new ColorTargetState(Optional.empty(), 0);

			try (SpvModule leftVs = spv(device, "left_vs", LEFT_HALF_VS, ShaderType.VERTEX);
				SpvModule fullVs = spv(device, "full_vs", FULLSCREEN_VS, ShaderType.VERTEX);
				SpvModule fNoop = spv(device, "noop_fs", fsNoop, ShaderType.FRAGMENT);
				SpvModule fGreen = spv(device, "green_fs", fsGreen, ShaderType.FRAGMENT);
				CompiledRenderPipeline pMask = device.compilePipeline(new CompiledRenderPipeline.CreateInfo(
					"stencil_mask_keep", List.of(leftVs, fNoop), List.of(), List.of(), List.of(), 0, writeDs,
					PolygonMode.FILL, false, List.of(noWrite), PrimitiveTopology.TRIANGLES, layout.subpass(0))).finishCompile();
				CompiledRenderPipeline pDraw = device.compilePipeline(new CompiledRenderPipeline.CreateInfo(
					"stencil_draw_keep", List.of(fullVs, fGreen), List.of(), List.of(), List.of(), 0, testDs,
					PolygonMode.FILL, false, List.of(ColorTargetState.DEFAULT), PrimitiveTopology.TRIANGLES, layout.subpass(0))).finishCompile();
				GpuTexture color = device.createTexture("color", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_SRC, GpuFormat.RGBA8_UNORM, w, h, 1, 1);
				GpuTexture ds = device.createTexture("ds", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_DST, GpuFormat.D32_FLOAT_S8_UINT, w, h, 1, 1);
				GpuTextureView colorView = device.createTextureView(color);
				GpuTextureView dsView = device.createTextureView(ds)) {

				var enc = device.createCommandEncoder();
				enc.clearStencilTexture(ds, (byte) 0);

				// Pass 1 writes stencil = 5 on the left half; open encoder stays open after submitRenderPass().
				RenderPassDescriptor.Builder rb1 = RenderPassDescriptor.builder(() -> "pass1-write-stencil", layout);
				rb1.withAttachment(colorView, new Vector4f(0, 0, 1, 1));
				rb1.withAttachment(dsView);
				try (RenderPass pass = enc.createRenderPass(rb1.build())) {
					pass.setPipeline(pMask);
					pass.draw(6, 1, 0, 0);
				}

				// Clearing depth while pass 1's Metal render encoder is still open triggers mc_discard(ds).
				// Stencil must NOT be marked DEAD_STENCIL — it must survive into pass 2.
				enc.clearDepthTexture(ds, 1.0);

				RenderPassDescriptor.Builder rb2 = RenderPassDescriptor.builder(() -> "pass2-read-stencil", layout);
				rb2.withAttachment(colorView, new Vector4f(0, 0, 1, 1));
				rb2.withAttachment(dsView);
				try (RenderPass pass = enc.createRenderPass(rb2.build())) {
					pass.setPipeline(pDraw);
					pass.draw(3, 1, 0, 0);
				}

				byte[] pixels = readRgba8(device, enc, color, w, h);
				for (int y = 0; y < h; y++) {
					for (int x = 0; x < w; x++) {
						int off = (y * w + x) * 4;
						boolean left = x < w / 2;
						assertEquals(0, pixels[off] & 0xFF, "R at (" + x + "," + y + ")");
						assertEquals(left ? 255 : 0, pixels[off + 1] & 0xFF, "G at (" + x + "," + y + ")");
						assertEquals(left ? 0 : 255, pixels[off + 2] & 0xFF, "B at (" + x + "," + y + ")");
					}
				}
			}
		} finally {
			device.close();
		}
	}

	@Test
	void setViewportRestrictsDrawToRightHalf() throws Exception {
		int w = 32, h = 16;
		GpuDevice device = new MetalBackend().createDevice("ViewportTest", 1, debugOff());
		try {
			RenderPassLayout layout = RenderPassLayout.simple("color_only", GpuFormat.RGBA8_UNORM, 1);
			String fsRed = """
				#version 450
				layout(location = 0) out vec4 fragColor;
				void main() { fragColor = vec4(1.0, 0.0, 0.0, 1.0); }
				""";
			try (SpvModule vs = spv(device, "full_vs", FULLSCREEN_VS, ShaderType.VERTEX);
				SpvModule fs = spv(device, "red_fs", fsRed, ShaderType.FRAGMENT);
				CompiledRenderPipeline p = device.compilePipeline(new CompiledRenderPipeline.CreateInfo(
					"vp_red", List.of(vs, fs), List.of(), List.of(), List.of(), 0, null,
					PolygonMode.FILL, false, List.of(ColorTargetState.DEFAULT), PrimitiveTopology.TRIANGLES, layout.subpass(0))).finishCompile();
				GpuTexture color = device.createTexture("color", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_SRC, GpuFormat.RGBA8_UNORM, w, h, 1, 1);
				GpuTextureView view = device.createTextureView(color)) {

				var enc = device.createCommandEncoder();
				RenderPassDescriptor.Builder rb = RenderPassDescriptor.builder(() -> "vp-pass", layout);
				rb.withAttachment(view, new Vector4f(0, 0, 1, 1));
				try (RenderPass pass = enc.createRenderPass(rb.build())) {
					pass.setViewport(16, 0, 16, 16);
					pass.setPipeline(p);
					pass.draw(3, 1, 0, 0);
				}

				byte[] pixels = readRgba8(device, enc, color, w, h);
				for (int y = 0; y < h; y++) {
					for (int x = 0; x < w; x++) {
						int off = (y * w + x) * 4;
						boolean right = x >= 16;
						assertEquals(right ? 255 : 0, pixels[off] & 0xFF, "R at (" + x + "," + y + ")");
						assertEquals(right ? 0 : 255, pixels[off + 2] & 0xFF, "B at (" + x + "," + y + ")");
					}
				}
			}
		} finally {
			device.close();
		}
	}

	@Test
	void sparseUniformBindingBindsCorrectMetalSlot() throws Exception {
		int w = 8, h = 8;
		GpuDevice device = new MetalBackend().createDevice("SparseBindingTest", 1, debugOff());
		try {
			RenderPassLayout layout = RenderPassLayout.simple("color_only", GpuFormat.RGBA8_UNORM, 1);
			String fsUbo = """
				#version 450
				layout(std140, set = 0, binding = 3) uniform ColorBlock { vec4 tint; };
				layout(location = 0) out vec4 fragColor;
				void main() { fragColor = tint; }
				""";
			ByteBuffer uboData = MemoryUtil.memAlloc(16);
			uboData.order(ByteOrder.LITTLE_ENDIAN).putFloat(0.25f).putFloat(0.5f).putFloat(0.75f).putFloat(1.0f).flip();
			try (SpvModule vs = spv(device, "full_vs", FULLSCREEN_VS, ShaderType.VERTEX);
				SpvModule fs = spv(device, "ubo_fs", fsUbo, ShaderType.FRAGMENT);
				CompiledRenderPipeline p = device.compilePipeline(new CompiledRenderPipeline.CreateInfo(
					"sparse_ubo", List.of(vs, fs), List.of(), List.of(),
					List.of(new CompiledRenderPipeline.CreateInfo.Uniform("ColorBlock", 0, 3, UniformType.UNIFORM_BUFFER, null)),
					0, null, PolygonMode.FILL, false, List.of(ColorTargetState.DEFAULT), PrimitiveTopology.TRIANGLES, layout.subpass(0))).finishCompile();
				GpuBuffer ubo = device.createBuffer(() -> "tint", GpuBuffer.USAGE_UNIFORM, uboData);
				GpuTexture color = device.createTexture("color", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_SRC, GpuFormat.RGBA8_UNORM, w, h, 1, 1);
				GpuTextureView view = device.createTextureView(color)) {

				var enc = device.createCommandEncoder();
				RenderPassDescriptor.Builder rb = RenderPassDescriptor.builder(() -> "sparse-pass", layout);
				rb.withAttachment(view, new Vector4f(0, 0, 0, 1));
				try (RenderPass pass = enc.createRenderPass(rb.build())) {
					pass.setPipeline(p);
					pass.setUniform("ColorBlock", new GpuBufferSlice(ubo, 0, 16));
					pass.draw(3, 1, 0, 0);
				}

				byte[] pixels = readRgba8(device, enc, color, w, h);
				assertEquals(64, pixels[0] & 0xFF, 2);
				assertEquals(128, pixels[1] & 0xFF, 2);
				assertEquals(191, pixels[2] & 0xFF, 2);
				assertEquals(255, pixels[3] & 0xFF);
			} finally {
				MemoryUtil.memFree(uboData);
			}
		} finally {
			device.close();
		}
	}

	@Test
	void withExtraColorFormatsCompilesSixColorAttachmentPipeline() throws Exception {
		int w = 8, h = 8;
		GpuDevice device = new MetalBackend().createDevice("ExtraColorsTest", 1, debugOff());
		try {
			GpuFormat[] sixFormats = {
				GpuFormat.RGBA8_UNORM, GpuFormat.RGBA8_UNORM, GpuFormat.RGBA16_FLOAT,
				GpuFormat.RGBA16_FLOAT, GpuFormat.RGBA8_UNORM, GpuFormat.R32_UINT
			};
			RenderPassLayout layout4 = RenderPassLayout.simple("sub4", GpuFormat.D32_FLOAT,
				sixFormats[0], sixFormats[1], sixFormats[2], sixFormats[3]);
			String fsOut0 = """
				#version 450
				layout(location = 0) out vec4 fragColor;
				void main() { fragColor = vec4(0.0, 1.0, 0.5, 1.0); }
				""";
			try (SpvModule vs = spv(device, "full_vs", FULLSCREEN_VS, ShaderType.VERTEX);
				SpvModule fs = spv(device, "out0_fs", fsOut0, ShaderType.FRAGMENT)) {
				CompiledRenderPipeline compiled = MetalBridge.withExtraColorFormats("extra6_pipe", sixFormats,
					() -> device.compilePipeline(new CompiledRenderPipeline.CreateInfo(
						"extra6_pipe", List.of(vs, fs), List.of(), List.of(), List.of(), 0,
						new DepthStencilState(CompareOp.ALWAYS_PASS, false), PolygonMode.FILL, false,
						List.of(ColorTargetState.DEFAULT), PrimitiveTopology.TRIANGLES, layout4.subpass(0))).finishCompile());
				try {
					assertNotNull(compiled);
					long ctx = BackendPassHarness.contextOf(device);
					long enc = MetalBridge.createHeadlessEncoder(ctx);
					long[] colors = new long[6];
					long depth = MetalBridge.newTexture(ctx, GpuFormat.D32_FLOAT, w, h, false);
					try {
						for (int i = 0; i < 6; i++) colors[i] = MetalBridge.newTexture(ctx, sixFormats[i], w, h, true);
						MetalBridge.renderBegin(enc, colors, null, depth, true, 1.0f, w, h);
						Object backend = ((com.mojang.renderpearl.frontend.FrontendRenderPipeline) compiled).backendRenderPipeline();
						MetalBridge.bindOwnPipeline(enc, backend, true);
						MetalBridge.renderDraw(enc, 3, 1, 0, 0);
						long readBuf = MetalBridge.newBuffer(ctx, (long) w * h * 4);
						try {
							MetalBridge.readTexture(enc, colors[0], w, h, 4, readBuf);
							MetalBridge.commitAndWait(enc);
							byte[] px = MemorySegment.ofAddress(MetalBridge.bufferContents(readBuf))
								.reinterpret((long) w * h * 4).toArray(JAVA_BYTE);
							assertEquals(0, px[0] & 0xFF);
							assertEquals(255, px[1] & 0xFF);
							assertEquals(128, px[2] & 0xFF, 2);
						} finally {
							MetalBridge.release(readBuf);
						}
					} finally {
						MetalBridge.release(depth);
						for (long c : colors) if (c != 0) MetalBridge.release(c);
					}
				} finally {
					if (compiled != null) compiled.close();
				}
			}
		} finally {
			device.close();
		}
	}

	private static GpuDebugOptions debugOff() {
		return new GpuDebugOptions(0, false, false, false, false, false);
	}

	private static SpvModule spv(GpuDevice device, String name, String glsl, ShaderType type) throws Exception {
		long compiler = shaderc_compiler_initialize();
		try {
			int kind = type == ShaderType.VERTEX ? shaderc_glsl_vertex_shader : shaderc_glsl_fragment_shader;
			long res = shaderc_compile_into_spv(compiler, glsl, kind, name, "main", 0L);
			try {
				if (shaderc_result_get_compilation_status(res) != shaderc_compilation_status_success) {
					throw new IllegalStateException("shaderc failed for " + name + ": " + shaderc_result_get_error_message(res));
				}
				ByteBuffer bytes = shaderc_result_get_bytes(res);
				ByteBuffer copy = MemoryUtil.memAlloc(bytes.remaining()).order(ByteOrder.LITTLE_ENDIAN);
				copy.put(bytes).flip();
				return device.createSpvModule(name, copy, type, "main");
			} finally {
				shaderc_result_release(res);
			}
		} finally {
			shaderc_compiler_release(compiler);
		}
	}

	private static byte[] readRgba8(GpuDevice device, com.mojang.renderpearl.api.commands.CommandEncoder enc,
			GpuTexture tex, int w, int h) {
		long size = (long) w * h * 4;
		try (GpuBuffer buf = device.createBuffer(() -> "readback", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, size)) {
			enc.copyTextureToBuffer(tex, buf, 0, 0, 0, 0, w, h);
			var fence = enc.createFence();
			enc.submit();
			fence.awaitCompletion(Long.MAX_VALUE);
			fence.close();
			return MemorySegment.ofAddress(MetalBridge.bufferAddress(buf)).reinterpret(size).toArray(JAVA_BYTE);
		}
	}
}
