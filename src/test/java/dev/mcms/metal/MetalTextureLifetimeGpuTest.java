// Quicksilver: original code, Apache-2.0.
package dev.mcms.metal;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTexture;
import dev.mcms.shaders.metal.HeadlessGpu;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.renderer.RenderPassLayouts;
import org.joml.Vector4f;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

/**
 * A {@link MetalTexture.View} must keep its backing Metal texture alive after {@link MetalTexture#close()} is called,
 * matching RenderPearl's OpenGL and Vulkan backends (which Minecraft 26.4 relies on in {@code OverlayTexture} and
 * {@code UiLightmap}).
 */
@Tag("gpu")
class MetalTextureLifetimeGpuTest {

	private static final int SIZE = 16;

	@Test
	void wholeTextureViewSurvivesTextureClose() {
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			MetalEncoder encoder = new MetalEncoder(gpu.context(), false);
			MetalTexture tex = createTexture(encoder, gpu.context(), SIZE, SIZE, 1, "overlay-like");
			MetalTexture.View view = new MetalTexture.View(encoder, tex, 0, 1);
			List<MetalTexture> churn = new ArrayList<>();
			long cbErrorsBefore = Native.cbErrors();
			try {
				byte[] expected = pattern(SIZE, SIZE, 0xB2, 0x3C, 0x7E, 0xFF);
				upload(encoder, tex, 0, SIZE, SIZE, expected);
				// Exact OverlayTexture / UiLightmap sequence: close the GpuTexture right after creating and populating its view.
				tex.close();
				assertTrue(tex.isClosed(), "texture should report closed after close()");
				assertFalse(tex.isReleased(), "backing handle must stay live while a view is open");
				assertFalse(view.isClosed(), "live view must remain open after its backing texture closes");
				assertThrows(IllegalArgumentException.class, () -> new MetalTexture.View(encoder, tex, 0, 1));

				// Retire submit #0 so any premature releaseLater(tex.handle) executes immediately.
				encoder.submit();
				encoder.waitIdle();

				// Allocate and zero replacement textures of the same shape so a freed handle would be reused or overwritten.
				for (int i = 0; i < 32; i++) {
					MetalTexture t = createTexture(encoder, gpu.context(), SIZE, SIZE, 1, "churn-" + i);
					churn.add(t);
					encoder.clearColorTexture(t, new Vector4f(0f, 0f, 0f, 0f));
					encoder.flushClear(t);
				}
				encoder.submit();
				encoder.waitIdle();

				byte[] actual = readRgba8(encoder, gpu.context(), view.handle, 0, SIZE, SIZE);
				assertEquals(cbErrorsBefore, Native.cbErrors(), "no Metal command buffer errors");
				for (int i = 0; i < expected.length; i++) {
					assertEquals(expected[i], actual[i], "pixel byte mismatch at index " + i);
				}
			} finally {
				view.close();
				assertTrue(view.isClosed(), "view should report closed after close()");
				assertTrue(tex.isReleased(), "backing handle must release once the last view closes");
				for (MetalTexture t : churn) t.close();
				encoder.submit();
				encoder.waitIdle();
				encoder.drainPendingReleases();
			}
		}
	}

	@Test
	void subMipViewSurvivesTextureClose() {
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			MetalEncoder encoder = new MetalEncoder(gpu.context(), false);
			MetalTexture tex = createTexture(encoder, gpu.context(), SIZE, SIZE, 2, "mipped");
			MetalTexture.View mip1 = new MetalTexture.View(encoder, tex, 1, 1);
			long cbErrorsBefore = Native.cbErrors();
			try {
				int half = SIZE / 2;
				byte[] expected = pattern(half, half, 0x20, 0x90, 0xE0, 0xFF);
				upload(encoder, tex, 1, half, half, expected);
				tex.close();
				assertTrue(tex.isClosed());
				assertFalse(tex.isReleased());
				assertFalse(mip1.isClosed(), "sub-mip view must remain open after its backing texture closes");

				encoder.submit();
				encoder.waitIdle();

				byte[] actual = readRgba8(encoder, gpu.context(), mip1.handle, 0, half, half);
				assertEquals(cbErrorsBefore, Native.cbErrors());
				for (int i = 0; i < expected.length; i++) {
					assertEquals(expected[i], actual[i], "mip1 byte mismatch at index " + i);
				}
			} finally {
				mip1.close();
				encoder.submit();
				encoder.waitIdle();
				encoder.drainPendingReleases();
			}
		}
	}

	@Test
	void pendingClearSurvivesTextureCloseWhileViewIsOpen() {
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			MetalEncoder encoder = new MetalEncoder(gpu.context(), false);
			MetalTexture target = createTexture(encoder, gpu.context(), SIZE, SIZE, 1, "deferred-clear");
			MetalTexture.View targetView = new MetalTexture.View(encoder, target, 0, 1);
			MetalTexture other = createTexture(encoder, gpu.context(), SIZE, SIZE, 1, "other");
			MetalTexture.View otherView = new MetalTexture.View(encoder, other, 0, 1);
			try {
				// Seed target with black so we know the deferred clear actually runs.
				upload(encoder, target, 0, SIZE, SIZE, pattern(SIZE, SIZE, 0, 0, 0, 0));
				encoder.submit();
				encoder.waitIdle();

				encoder.clearColorTexture(target, new Vector4f(0.25f, 0.5f, 0.75f, 1.0f));
				target.close();

				// Opening an unrelated render pass iterates pendingClears; target still has a live view so its clear must flush, not drop.
				RenderPassDescriptor.Builder builder = RenderPassDescriptor.builder(() -> "unrelated", RenderPassLayouts.COLOR_ONLY);
				builder.withAttachment(otherView, new Vector4f(0f, 0f, 0f, 1f));
				RenderPassDescriptor pass = builder.build(new RenderPass.RenderArea(0, 0, SIZE, SIZE));
				encoder.createRenderPass(pass);
				encoder.submitRenderPass();

				byte[] actual = readRgba8(encoder, gpu.context(), targetView.handle, 0, SIZE, SIZE);
				assertEquals(64, actual[0] & 0xFF, "R channel of deferred clear");
				assertEquals(128, actual[1] & 0xFF, "G channel of deferred clear");
				assertEquals(191, actual[2] & 0xFF, "B channel of deferred clear");
				assertEquals(255, actual[3] & 0xFF, "A channel of deferred clear");
			} finally {
				targetView.close();
				otherView.close();
				other.close();
				encoder.submit();
				encoder.waitIdle();
				encoder.drainPendingReleases();
			}
		}
	}

	@Test
	void closingViewsBeforeTextureKeepsTextureAliveAndDoubleCloseIsSafe() {
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			MetalEncoder encoder = new MetalEncoder(gpu.context(), false);
			MetalTexture tex = createTexture(encoder, gpu.context(), SIZE, SIZE, 1, "views-first");
			MetalTexture.View v1 = new MetalTexture.View(encoder, tex, 0, 1);
			MetalTexture.View v2 = new MetalTexture.View(encoder, tex, 0, 1);
			try {
				byte[] expected = pattern(SIZE, SIZE, 0x44, 0x88, 0xCC, 0xFF);
				upload(encoder, tex, 0, SIZE, SIZE, expected);
				v1.close();
				v1.close();
				v2.close();
				v2.close();
				assertTrue(v1.isClosed());
				assertTrue(v2.isClosed());
				assertFalse(tex.isClosed(), "texture must remain open after all its views close");

				encoder.submit();
				encoder.waitIdle();

				byte[] actual = readRgba8(encoder, gpu.context(), tex.handle, 0, SIZE, SIZE);
				for (int i = 0; i < expected.length; i++) {
					assertEquals(expected[i], actual[i], "byte mismatch at index " + i);
				}
			} finally {
				tex.close();
				tex.close();
				assertTrue(tex.isClosed());
				encoder.submit();
				encoder.waitIdle();
				encoder.drainPendingReleases();
			}
		}
	}

	private static MetalTexture createTexture(MetalEncoder encoder, long ctx, int w, int h, int mips, String label) {
		long handle = Native.textureNew(ctx, MetalConst.pixelFormat(GpuFormat.RGBA8_UNORM), w, h, 1, mips, 5, 0);
		return new MetalTexture(encoder, handle,
			GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC,
			label, GpuFormat.RGBA8_UNORM, w, h, 1, mips);
	}

	private static byte[] pattern(int w, int h, int r, int g, int b, int a) {
		byte[] bytes = new byte[w * h * 4];
		for (int i = 0; i < w * h; i++) {
			bytes[i * 4] = (byte) r;
			bytes[i * 4 + 1] = (byte) g;
			bytes[i * 4 + 2] = (byte) b;
			bytes[i * 4 + 3] = (byte) a;
		}
		return bytes;
	}

	private static void upload(MetalEncoder encoder, MetalTexture tex, int mip, int w, int h, byte[] bytes) {
		ByteBuffer buf = MemoryUtil.memAlloc(bytes.length);
		try {
			buf.put(bytes).flip();
			encoder.writeToTexture(tex, buf, mip, 0, 0, 0, w, h);
		} finally {
			MemoryUtil.memFree(buf);
		}
	}

	private static byte[] readRgba8(MetalEncoder encoder, long ctx, long textureHandle, int mip, int w, int h) {
		long size = (long) w * h * 4;
		long buf = Native.bufferNew(ctx, size);
		try {
			Native.blitTextureToBuffer(encoder.enc, textureHandle, mip, 0, 0, w, h, buf, 0, w * 4);
			encoder.submit();
			encoder.waitIdle();
			return MemorySegment.ofAddress(Native.bufferContents(buf)).reinterpret(size).toArray(JAVA_BYTE);
		} finally {
			Native.release(buf);
		}
	}
}
