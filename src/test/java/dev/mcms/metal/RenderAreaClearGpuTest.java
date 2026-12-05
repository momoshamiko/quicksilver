// Quicksilver: original code, Apache-2.0.
package dev.mcms.metal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTexture;
import dev.mcms.shaders.metal.HeadlessGpu;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import org.joml.Vector4f;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/**
 * Render-pass clears must respect {@link RenderPass.RenderArea}, matching OpenGL (scissored clear) and Vulkan
 * ({@code VkRenderingInfo.renderArea}). Metal's {@code MTLLoadActionClear} always clears the full attachment, and
 * merged-pass depth clears ({@code foldDepthClear}) also cleared the full target; both must clear only the pass's
 * render area while preserving pixels outside it (for example side-by-side shadow cascades or dirty-rect updates).
 */
@Tag("gpu")
class RenderAreaClearGpuTest {

	@Test
	void twoCascadesSideBySideDepthClearPreservesFirstHalf() {
		int w = 64, h = 32;
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			MetalEncoder encoder = new MetalEncoder(gpu.context(), false);
			MetalTexture.View color = textureView(encoder, gpu.context(), GpuFormat.RGBA8_UNORM, w, h, 1, 0, "color");
			MetalTexture.View depth = textureView(encoder, gpu.context(), GpuFormat.D32_FLOAT, w, h, 1, 0, "depth");
			try {
				// Seed the entire depth attachment to 0.75.
				openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "seed")
					.withColorAttachment(color, Optional.of(new Vector4f(0, 0, 0, 1)))
					.withDepthAttachment(depth, OptionalDouble.of(0.75))
					.withRenderArea(new RenderPass.RenderArea(0, 0, w, h))
					.build());

				// Left cascade [0..31]: clear depth to 0.25.
				openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "cascade-0")
					.withColorAttachment(color, Optional.empty())
					.withDepthAttachment(depth, OptionalDouble.of(0.25))
					.withRenderArea(new RenderPass.RenderArea(0, 0, 32, h))
					.build());

				// Right cascade [32..63] on the same attachments (merges into the open encoder): clear depth to 0.0.
				openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "cascade-1")
					.withColorAttachment(color, Optional.empty())
					.withDepthAttachment(depth, OptionalDouble.of(0.0))
					.withRenderArea(new RenderPass.RenderArea(32, 0, 32, h))
					.build());

				float[] pixels = readDepth(encoder, gpu.context(), depth.metalTexture(), w, h);
				for (int y = 0; y < h; y++) {
					for (int x = 0; x < w; x++) {
						float expected = x < 32 ? 0.25f : 0.0f;
						assertEquals(expected, pixels[y * w + x], 1e-6f,
							"depth mismatch at (" + x + ", " + y + ")");
					}
				}
			} finally {
				cleanup(encoder, color, depth);
			}
		}
	}

	@Test
	void dirtyRectDepthOnlyClearPreservesSurroundingPixels() {
		int w = 64, h = 64;
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			MetalEncoder encoder = new MetalEncoder(gpu.context(), false);
			MetalTexture.View depth = textureView(encoder, gpu.context(), GpuFormat.D32_FLOAT, w, h, 1, 0, "depth-only");
			try {
				openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "seed")
					.withDepthAttachment(depth, OptionalDouble.of(0.8))
					.withRenderArea(new RenderPass.RenderArea(0, 0, w, h))
					.build());

				openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "dirty-rect")
					.withDepthAttachment(depth, OptionalDouble.of(0.1))
					.withRenderArea(new RenderPass.RenderArea(16, 20, 24, 18))
					.build());

				float[] pixels = readDepth(encoder, gpu.context(), depth.metalTexture(), w, h);
				for (int y = 0; y < h; y++) {
					for (int x = 0; x < w; x++) {
						boolean inside = x >= 16 && x < 40 && y >= 20 && y < 38;
						float expected = inside ? 0.1f : 0.8f;
						assertEquals(expected, pixels[y * w + x], 1e-6f,
							"depth mismatch at (" + x + ", " + y + ")");
					}
				}
			} finally {
				cleanup(encoder, depth);
			}
		}
	}

	@Test
	void deferredWholeDepthClearThenPartialDepthClear() {
		int w = 64, h = 32;
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			MetalEncoder encoder = new MetalEncoder(gpu.context(), false);
			MetalTexture.View color = textureView(encoder, gpu.context(), GpuFormat.RGBA8_UNORM, w, h, 1, 0, "color");
			MetalTexture.View depth = textureView(encoder, gpu.context(), GpuFormat.D32_FLOAT, w, h, 1, 0, "depth");
			try {
				// Deferred whole-texture clear (0.9) followed immediately by a partial-area pass clearing [0..31] to 0.0.
				encoder.clearDepthTexture(depth.metalTexture(), 0.9);
				openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "partial-after-deferred")
					.withColorAttachment(color, Optional.empty())
					.withDepthAttachment(depth, OptionalDouble.of(0.0))
					.withRenderArea(new RenderPass.RenderArea(0, 0, 32, h))
					.build());

				float[] pixels = readDepth(encoder, gpu.context(), depth.metalTexture(), w, h);
				for (int y = 0; y < h; y++) {
					for (int x = 0; x < w; x++) {
						float expected = x < 32 ? 0.0f : 0.9f;
						assertEquals(expected, pixels[y * w + x], 1e-6f,
							"depth mismatch at (" + x + ", " + y + ")");
					}
				}
			} finally {
				cleanup(encoder, color, depth);
			}
		}
	}

	@Test
	void partialColorClearPreservesOutsideAndSecondAttachment() {
		int w = 64, h = 64;
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			MetalEncoder encoder = new MetalEncoder(gpu.context(), false);
			MetalTexture.View c0 = textureView(encoder, gpu.context(), GpuFormat.RGBA8_UNORM, w, h, 1, 0, "c0");
			MetalTexture.View c1 = textureView(encoder, gpu.context(), GpuFormat.RGBA8_UNORM, w, h, 1, 0, "c1");
			try {
				openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "seed")
					.withColorAttachment(c0, Optional.of(new Vector4f(0, 1, 0, 1)))
					.withColorAttachment(c1, Optional.of(new Vector4f(0, 0, 1, 1)))
					.withRenderArea(new RenderPass.RenderArea(0, 0, w, h))
					.build());

				openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "partial-color")
					.withColorAttachment(c0, Optional.of(new Vector4f(1, 0, 0, 1)))
					.withColorAttachment(c1, Optional.empty())
					.withRenderArea(new RenderPass.RenderArea(8, 12, 20, 16))
					.build());

				byte[] p0 = readRgba8(encoder, gpu.context(), c0.metalTexture(), 0, w, h);
				byte[] p1 = readRgba8(encoder, gpu.context(), c1.metalTexture(), 0, w, h);
				for (int y = 0; y < h; y++) {
					for (int x = 0; x < w; x++) {
						int off = (y * w + x) * 4;
						boolean inside = x >= 8 && x < 28 && y >= 12 && y < 28;
						int expR = inside ? 255 : 0;
						int expG = inside ? 0 : 255;
						assertEquals(expR, p0[off] & 0xFF, "c0 R at (" + x + ", " + y + ")");
						assertEquals(expG, p0[off + 1] & 0xFF, "c0 G at (" + x + ", " + y + ")");
						assertEquals(0, p0[off + 2] & 0xFF, "c0 B at (" + x + ", " + y + ")");
						assertEquals(255, p0[off + 3] & 0xFF, "c0 A at (" + x + ", " + y + ")");

						assertEquals(0, p1[off] & 0xFF, "c1 R at (" + x + ", " + y + ")");
						assertEquals(0, p1[off + 1] & 0xFF, "c1 G at (" + x + ", " + y + ")");
						assertEquals(255, p1[off + 2] & 0xFF, "c1 B at (" + x + ", " + y + ")");
						assertEquals(255, p1[off + 3] & 0xFF, "c1 A at (" + x + ", " + y + ")");
					}
				}
			} finally {
				cleanup(encoder, c0, c1);
			}
		}
	}

	@Test
	void emptyRenderAreaClearsNothing() {
		int w = 64, h = 64;
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			MetalEncoder encoder = new MetalEncoder(gpu.context(), false);
			MetalTexture.View depth = textureView(encoder, gpu.context(), GpuFormat.D32_FLOAT, w, h, 1, 0, "depth-empty");
			try {
				openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "seed")
					.withDepthAttachment(depth, OptionalDouble.of(0.6))
					.withRenderArea(new RenderPass.RenderArea(0, 0, w, h))
					.build());

				openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "empty-area")
					.withDepthAttachment(depth, OptionalDouble.of(0.0))
					.withRenderArea(new RenderPass.RenderArea(10, 10, 0, 16))
					.build());

				float[] pixels = readDepth(encoder, gpu.context(), depth.metalTexture(), w, h);
				for (int i = 0; i < pixels.length; i++) {
					assertEquals(0.6f, pixels[i], 1e-6f, "empty area must not clear pixel " + i);
				}
			} finally {
				cleanup(encoder, depth);
			}
		}
	}

	@Test
	void mipViewPartialColorClearTargetsBaseMip() {
		int w = 64, h = 64;
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			MetalEncoder encoder = new MetalEncoder(gpu.context(), false);
			long handle = Native.textureNew(gpu.context(), MetalConst.pixelFormat(GpuFormat.RGBA8_UNORM), w, h, 1, 2, 5, 0);
			MetalTexture tex = new MetalTexture(encoder, handle,
				GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_SRC,
				"mip-color", GpuFormat.RGBA8_UNORM, w, h, 1, 2);
			MetalTexture.View mip0 = new MetalTexture.View(encoder, tex, 0, 1);
			MetalTexture.View mip1 = new MetalTexture.View(encoder, tex, 1, 1);
			try {
				encoder.clearColorTexture(tex, new Vector4f(0, 1, 0, 1));
				// Mip 1 is 32x32; clear only [8..23, 8..23] to red.
				openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "mip1-partial")
					.withColorAttachment(mip1, Optional.of(new Vector4f(1, 0, 0, 1)))
					.withRenderArea(new RenderPass.RenderArea(8, 8, 16, 16))
					.build());

				byte[] p0 = readRgba8(encoder, gpu.context(), tex, 0, w, h);
				for (int i = 0; i < w * h; i++) {
					assertEquals(0, p0[i * 4] & 0xFF, "mip 0 R must stay green");
					assertEquals(255, p0[i * 4 + 1] & 0xFF, "mip 0 G must stay green");
				}
				byte[] p1 = readRgba8(encoder, gpu.context(), tex, 1, 32, 32);
				for (int y = 0; y < 32; y++) {
					for (int x = 0; x < 32; x++) {
						int off = (y * 32 + x) * 4;
						boolean inside = x >= 8 && x < 24 && y >= 8 && y < 24;
						assertEquals(inside ? 255 : 0, p1[off] & 0xFF, "mip 1 R at (" + x + ", " + y + ")");
						assertEquals(inside ? 0 : 255, p1[off + 1] & 0xFF, "mip 1 G at (" + x + ", " + y + ")");
					}
				}
			} finally {
				mip1.close();
				mip0.close();
				tex.close();
				encoder.submit();
				encoder.waitIdle();
				encoder.drainPendingReleases();
			}
		}
	}

	private record PassBegin(String why, int mode, boolean endedPrevious) {
	}

	@Test
	void twoCascadesMergeIntoSingleRenderEncoder() {
		int w = 64, h = 32;
		List<PassBegin> begins = new ArrayList<>();
		MetalHooks.EncoderTrace trace = new MetalHooks.EncoderTrace() {
			@Override
			public void begin(String why, int mode, boolean endedPrevious, long[] colors, int[] loads, long depth,
					boolean clearDepth) {
				begins.add(new PassBegin(why, mode, endedPrevious));
			}

			@Override
			public void split(String why, long texture) {
			}

			@Override
			public void restore(String pipeline) {
			}
		};
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			MetalEncoder encoder = new MetalEncoder(gpu.context(), false);
			MetalTexture.View color = textureView(encoder, gpu.context(), GpuFormat.RGBA8_UNORM, w, h, 1, 0, "color");
			MetalTexture.View depth = textureView(encoder, gpu.context(), GpuFormat.D32_FLOAT, w, h, 1, 0, "depth");
			try {
				MetalHooks.encoderTrace = trace;
				try {
					openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "seed")
						.withColorAttachment(color, Optional.of(new Vector4f(0, 0, 0, 1)))
						.withDepthAttachment(depth, OptionalDouble.of(0.75))
						.withRenderArea(new RenderPass.RenderArea(0, 0, w, h))
						.build());
					openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "cascade-0")
						.withColorAttachment(color, Optional.empty())
						.withDepthAttachment(depth, OptionalDouble.of(0.25))
						.withRenderArea(new RenderPass.RenderArea(0, 0, 32, h))
						.build());
					openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "cascade-1")
						.withColorAttachment(color, Optional.empty())
						.withDepthAttachment(depth, OptionalDouble.of(0.0))
						.withRenderArea(new RenderPass.RenderArea(32, 0, 32, h))
						.build());
				} finally {
					MetalHooks.encoderTrace = null;
				}
				assertEquals(3, begins.size(), "expected 3 pass begins");
				assertEquals(0, begins.get(0).mode(), "seed opens the render encoder");
				assertEquals(1, begins.get(1).mode(), "cascade-0 must continue the open encoder");
				assertFalse(begins.get(1).endedPrevious(), "cascade-0 must not split the encoder");
				assertEquals(1, begins.get(2).mode(), "cascade-1 must continue the open encoder");
				assertFalse(begins.get(2).endedPrevious(), "cascade-1 must not split the encoder");

				float[] pixels = readDepth(encoder, gpu.context(), depth.metalTexture(), w, h);
				for (int y = 0; y < h; y++) {
					for (int x = 0; x < w; x++) {
						assertEquals(x < 32 ? 0.25f : 0.0f, pixels[y * w + x], 1e-6f,
							"depth mismatch at (" + x + ", " + y + ")");
					}
				}
			} finally {
				cleanup(encoder, color, depth);
			}
		}
	}

	@Test
	void lazyClearsDeferredWholeColorAndDepthThenPartialClear() {
		int w = 64, h = 32;
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			MetalEncoder encoder = new MetalEncoder(gpu.context(), true);
			MetalTexture.View color = textureView(encoder, gpu.context(), GpuFormat.RGBA8_UNORM, w, h, 1, 0, "lazy-color");
			MetalTexture.View depth = textureView(encoder, gpu.context(), GpuFormat.D32_FLOAT, w, h, 1, 0, "lazy-depth");
			try {
				encoder.clearColorAndDepthTextures(color.metalTexture(), new Vector4f(0, 0, 1, 1), depth.metalTexture(), 0.9);
				openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "lazy-partial")
					.withColorAttachment(color, Optional.of(new Vector4f(1, 0, 0, 1)))
					.withDepthAttachment(depth, OptionalDouble.of(0.2))
					.withRenderArea(new RenderPass.RenderArea(32, 0, 32, h))
					.build());

				byte[] rgba = readRgba8(encoder, gpu.context(), color.metalTexture(), 0, w, h);
				float[] depths = readDepth(encoder, gpu.context(), depth.metalTexture(), w, h);
				for (int y = 0; y < h; y++) {
					for (int x = 0; x < w; x++) {
						boolean inside = x >= 32;
						int off = (y * w + x) * 4;
						assertEquals(inside ? 255 : 0, rgba[off] & 0xFF, "R at (" + x + ", " + y + ")");
						assertEquals(0, rgba[off + 1] & 0xFF, "G at (" + x + ", " + y + ")");
						assertEquals(inside ? 0 : 255, rgba[off + 2] & 0xFF, "B at (" + x + ", " + y + ")");
						assertEquals(255, rgba[off + 3] & 0xFF, "A at (" + x + ", " + y + ")");
						assertEquals(inside ? 0.2f : 0.9f, depths[y * w + x], 1e-6f, "depth at (" + x + ", " + y + ")");
					}
				}
			} finally {
				cleanup(encoder, color, depth);
			}
		}
	}

	@Test
	void emptyAndOutOfBoundsColorClearClearsNothing() {
		int w = 64, h = 64;
		List<PassBegin> begins = new ArrayList<>();
		MetalHooks.EncoderTrace trace = new MetalHooks.EncoderTrace() {
			@Override
			public void begin(String why, int mode, boolean endedPrevious, long[] colors, int[] loads, long depth,
					boolean clearDepth) {
				begins.add(new PassBegin(why, mode, endedPrevious));
			}

			@Override
			public void split(String why, long texture) {
			}

			@Override
			public void restore(String pipeline) {
			}
		};
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			MetalEncoder encoder = new MetalEncoder(gpu.context(), false);
			MetalTexture.View color = textureView(encoder, gpu.context(), GpuFormat.RGBA8_UNORM, w, h, 1, 0, "color-empty");
			try {
				MetalHooks.encoderTrace = trace;
				try {
					openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "seed")
						.withColorAttachment(color, Optional.of(new Vector4f(0, 1, 0, 1)))
						.withRenderArea(new RenderPass.RenderArea(0, 0, w, h))
						.build());

					openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "zero-height")
						.withColorAttachment(color, Optional.of(new Vector4f(1, 0, 0, 1)))
						.withRenderArea(new RenderPass.RenderArea(0, 0, 32, 0))
						.build());

					openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "out-of-bounds")
						.withColorAttachment(color, Optional.of(new Vector4f(1, 0, 0, 1)))
						.withRenderArea(new RenderPass.RenderArea(100, 100, 16, 16))
						.build());
				} finally {
					MetalHooks.encoderTrace = null;
				}
				assertEquals(3, begins.size(), "expected 3 pass begins");
				assertEquals(1, begins.get(1).mode(), "zero-height clear must not split the open encoder");
				assertEquals(1, begins.get(2).mode(), "out-of-bounds clear must not split the open encoder");

				byte[] rgba = readRgba8(encoder, gpu.context(), color.metalTexture(), 0, w, h);
				for (int i = 0; i < w * h; i++) {
					assertEquals(0, rgba[i * 4] & 0xFF, "R must stay 0 at pixel " + i);
					assertEquals(255, rgba[i * 4 + 1] & 0xFF, "G must stay 255 at pixel " + i);
				}
			} finally {
				cleanup(encoder, color);
			}
		}
	}

	@Test
	void negativeOriginPartialDepthClearClampsAndPreservesRightSide() {
		int w = 64, h = 32;
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			MetalEncoder encoder = new MetalEncoder(gpu.context(), false);
			MetalTexture.View depth = textureView(encoder, gpu.context(), GpuFormat.D32_FLOAT, w, h, 1, 0, "depth-clamp");
			try {
				openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "seed")
					.withDepthAttachment(depth, OptionalDouble.of(0.8))
					.withRenderArea(new RenderPass.RenderArea(0, 0, w, h))
					.build());

				// [-8, 32) clamps to [0, 32), leaving [32, 64) untouched at 0.8.
				openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "clamped-left")
					.withDepthAttachment(depth, OptionalDouble.of(0.3))
					.withRenderArea(new RenderPass.RenderArea(-8, 0, 40, h))
					.build());

				float[] pixels = readDepth(encoder, gpu.context(), depth.metalTexture(), w, h);
				for (int y = 0; y < h; y++) {
					for (int x = 0; x < w; x++) {
						assertEquals(x < 32 ? 0.3f : 0.8f, pixels[y * w + x], 1e-6f,
							"depth mismatch at (" + x + ", " + y + ")");
					}
				}
			} finally {
				cleanup(encoder, depth);
			}
		}
	}

	@Test
	void partialIntegerColorClearPreservesOutside() {
		int w = 64, h = 32;
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			MetalEncoder encoder = new MetalEncoder(gpu.context(), false);
			MetalTexture.View u32 = textureView(encoder, gpu.context(), GpuFormat.R32_UINT, w, h, 1, 0, "u32");
			MetalTexture.View s32 = textureView(encoder, gpu.context(), GpuFormat.R32_SINT, w, h, 1, 0, "s32");
			try {
				openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "seed-int")
					.withColorAttachment(u32, Optional.of(new Vector4f(7, 0, 0, 0)))
					.withColorAttachment(s32, Optional.of(new Vector4f(-5, 0, 0, 0)))
					.withRenderArea(new RenderPass.RenderArea(0, 0, w, h))
					.build());

				openAndSubmit(encoder, RenderPassDescriptor.builder(() -> "partial-int")
					.withColorAttachment(u32, Optional.of(new Vector4f(42, 0, 0, 0)))
					.withColorAttachment(s32, Optional.of(new Vector4f(-13, 0, 0, 0)))
					.withRenderArea(new RenderPass.RenderArea(32, 0, 32, h))
					.build());

				int[] uPixels = readInts(encoder, gpu.context(), u32.metalTexture(), w, h);
				int[] sPixels = readInts(encoder, gpu.context(), s32.metalTexture(), w, h);
				for (int y = 0; y < h; y++) {
					for (int x = 0; x < w; x++) {
						assertEquals(x < 32 ? 7 : 42, uPixels[y * w + x], "u32 mismatch at (" + x + ", " + y + ")");
						assertEquals(x < 32 ? -5 : -13, sPixels[y * w + x], "s32 mismatch at (" + x + ", " + y + ")");
					}
				}
			} finally {
				cleanup(encoder, u32, s32);
			}
		}
	}

	private static int[] readInts(MetalEncoder encoder, long ctx, MetalTexture texture, int w, int h) {
		byte[] bytes = readBytes(encoder, ctx, texture, 0, w, h, 4);
		int[] out = new int[w * h];
		ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(out);
		return out;
	}

	private static void openAndSubmit(MetalEncoder encoder, RenderPassDescriptor descriptor) {
		encoder.createRenderPass(descriptor);
		encoder.submitRenderPass();
	}

	private static MetalTexture.View textureView(MetalEncoder encoder, long ctx, GpuFormat format, int w, int h,
			int mips, int baseMip, String label) {
		long handle = Native.textureNew(ctx, MetalConst.pixelFormat(format), w, h, 1, mips, 5, 0);
		MetalTexture tex = new MetalTexture(encoder, handle,
			GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_SRC,
			label, format, w, h, 1, mips);
		return new MetalTexture.View(encoder, tex, baseMip, 1);
	}

	private static float[] readDepth(MetalEncoder encoder, long ctx, MetalTexture texture, int w, int h) {
		byte[] bytes = readBytes(encoder, ctx, texture, 0, w, h, 4);
		float[] out = new float[w * h];
		ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out);
		return out;
	}

	private static byte[] readRgba8(MetalEncoder encoder, long ctx, MetalTexture texture, int mip, int w, int h) {
		return readBytes(encoder, ctx, texture, mip, w, h, 4);
	}

	private static byte[] readBytes(MetalEncoder encoder, long ctx, MetalTexture texture, int mip, int w, int h, int bpp) {
		long size = (long) w * h * bpp;
		long buf = Native.bufferNew(ctx, size);
		try {
			encoder.flushClear(texture);
			Native.blitTextureToBuffer(encoder.enc, texture.handle, mip, 0, 0, w, h, buf, 0, w * bpp);
			encoder.submit();
			encoder.waitIdle();
			return MemorySegment.ofAddress(Native.bufferContents(buf)).reinterpret(size).toArray(JAVA_BYTE);
		} finally {
			Native.release(buf);
		}
	}

	private static void cleanup(MetalEncoder encoder, MetalTexture.View... views) {
		for (MetalTexture.View view : views) {
			view.close();
			view.metalTexture().close();
		}
		encoder.submit();
		encoder.waitIdle();
		encoder.drainPendingReleases();
	}
}
