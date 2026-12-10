// Quicksilver: original code, Apache-2.0.
package dev.mcms.metal;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.textures.GpuTexture;
import dev.mcms.shaders.metal.HeadlessGpu;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/**
 * Blits recorded back to back share one blit encoder (mcmetal.m, blit()), and a later blit must see what an earlier one wrote:
 * Metal's hazard tracking orders dependent commands on tracked resources inside one encoder, not only across encoders. The
 * engine's opaque hook relies on it (a carry copy, then a load copy, then a mip fill, with no encoder between them). A review of
 * 0.3.1 (finding 7) read the comment above mc_end_encoders as saying the opposite; these chains check the order on the GPU, many
 * times over, with large copies so that a reordering would have room to show.
 */
@Tag("gpu")
class BlitOrderGpuTest {

	private static final int SIZE = 512, ROUNDS = 48;

	@Test
	void aCopyAfterTwoWritesInOneBlitEncoderReadsTheLastWrite() {
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			MetalEncoder encoder = new MetalEncoder(gpu.context(), false);
			MetalTexture written = texture(encoder, gpu.context(), 1, "written");
			MetalTexture copy = texture(encoder, gpu.context(), 1, "copy");
			long readback = Native.bufferNew(gpu.context(), (long) SIZE * SIZE * 4);
			long errors = Native.cbErrors();
			try {
				for (int round = 0; round < ROUNDS; round++) {
					byte[] first = pattern(round, 0x11), last = pattern(round, 0x5D);
					blitEncodersOpened();
					upload(encoder, written, 0, first);
					upload(encoder, written, 0, last);
					encoder.copyTextureToTexture(written, copy, 0, 0, 0, 0, 0, SIZE, SIZE);
					Native.blitTextureToBuffer(encoder.enc, copy.handle, 0, 0, 0, SIZE, SIZE, readback, 0, SIZE * 4);
					assertEquals(1, blitEncodersOpened(), "the chain ran in one blit encoder");
					encoder.submit();
					encoder.waitIdle();
					assertArrayEquals(last, contents(readback, (long) SIZE * SIZE * 4), "round " + round);
				}
				assertEquals(errors, Native.cbErrors(), "no Metal command buffer errors");
			} finally {
				Native.release(readback);
				written.close();
				copy.close();
				encoder.submit();
				encoder.waitIdle();
				encoder.drainPendingReleases();
			}
		}
	}

	/** A mip fill reads level 0 that a blit wrote just before it, and the copy of level 1 after it reads what it made. */
	@Test
	void aMipFillAfterAWriteInOneBlitEncoderReadsTheWrite() {
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			MetalEncoder encoder = new MetalEncoder(gpu.context(), false);
			MetalTexture mipped = texture(encoder, gpu.context(), 2, "mipped");
			int half = SIZE / 2;
			long readback = Native.bufferNew(gpu.context(), (long) half * half * 4);
			long errors = Native.cbErrors();
			try {
				for (int round = 0; round < ROUNDS; round++) {
					// One color over the whole level, so level 1 is that color exactly whatever filter the fill uses.
					byte value = (byte) (16 + 4 * round);
					byte[] level0 = new byte[SIZE * SIZE * 4];
					java.util.Arrays.fill(level0, value);
					blitEncodersOpened();
					upload(encoder, mipped, 0, level0);
					Native.blitGenerateMipmaps(encoder.enc, mipped.handle);
					Native.blitTextureToBuffer(encoder.enc, mipped.handle, 1, 0, 0, half, half, readback, 0, half * 4);
					assertEquals(1, blitEncodersOpened(), "the chain ran in one blit encoder");
					encoder.submit();
					encoder.waitIdle();
					byte[] expected = new byte[half * half * 4];
					java.util.Arrays.fill(expected, value);
					assertArrayEquals(expected, contents(readback, (long) half * half * 4), "round " + round);
				}
				assertEquals(errors, Native.cbErrors(), "no Metal command buffer errors");
			} finally {
				Native.release(readback);
				mipped.close();
				encoder.submit();
				encoder.waitIdle();
				encoder.drainPendingReleases();
			}
		}
	}

	/** Two staged writes to one buffer range, then a copy of it: past the CPU-copy size, all three are blits. */
	@Test
	void aBufferCopyAfterTwoStagedWritesInOneBlitEncoderReadsTheLastWrite() {
		int size = 1 << 20;
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			long ctx = gpu.context();
			MetalEncoder owner = (MetalEncoder) MetalBridge.bufferOwner(ctx);
			GpuBuffer target = MetalBridge.newGpuBuffer(owner, ctx, size);
			GpuBuffer copy = MetalBridge.newGpuBuffer(owner, ctx, size);
			long errors = Native.cbErrors();
			try {
				for (int round = 0; round < ROUNDS; round++) {
					byte[] first = bytes(size, round, 0x21), last = bytes(size, round, 0x6B);
					blitEncodersOpened();
					write(owner, target, first);
					write(owner, target, last);
					owner.copyToBuffer(target.slice(0, size), copy.slice(0, size));
					assertEquals(1, blitEncodersOpened(), "the chain ran in one blit encoder");
					owner.submit();
					owner.waitIdle();
					assertArrayEquals(last, contents(((MetalBuffer) copy).handle, size), "round " + round);
				}
				assertEquals(errors, Native.cbErrors(), "no Metal command buffer errors");
			} finally {
				target.close();
				copy.close();
				owner.submit();
				owner.waitIdle();
				owner.drainPendingReleases();
			}
		}
	}

	/** Blit encoders opened since the last call (mc_enc_counters, which the call also resets). */
	private static int blitEncodersOpened() {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long counts = stack.ncalloc(4, 3, 4);
			Native.encCounters(counts);
			return MemoryUtil.memGetInt(counts + 8);
		}
	}

	private static MetalTexture texture(MetalEncoder encoder, long ctx, int mips, String label) {
		long handle = Native.textureNew(ctx, MetalConst.pixelFormat(GpuFormat.RGBA8_UNORM), SIZE, SIZE, 1, mips, 5, 0);
		return new MetalTexture(encoder, handle,
			GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC,
			label, GpuFormat.RGBA8_UNORM, SIZE, SIZE, 1, mips);
	}

	/** Texels that differ per round, per texel and per write, so a stale or half-done copy cannot match. */
	private static byte[] pattern(int round, int salt) {
		byte[] texels = new byte[SIZE * SIZE * 4];
		for (int i = 0; i < texels.length; i++) texels[i] = (byte) (i * 7 + round * 31 + salt);
		return texels;
	}

	private static byte[] bytes(int size, int round, int salt) {
		byte[] data = new byte[size];
		for (int i = 0; i < size; i++) data[i] = (byte) (i * 13 + round * 17 + salt);
		return data;
	}

	private static void upload(MetalEncoder encoder, MetalTexture texture, int mip, byte[] texels) {
		ByteBuffer data = MemoryUtil.memAlloc(texels.length);
		try {
			data.put(texels).flip();
			encoder.writeToTexture(texture, data, mip, 0, 0, 0, SIZE, SIZE);
		} finally {
			MemoryUtil.memFree(data);
		}
	}

	private static void write(MetalEncoder owner, GpuBuffer buffer, byte[] data) {
		ByteBuffer direct = MemoryUtil.memAlloc(data.length);
		try {
			direct.put(data).flip();
			owner.writeToBuffer(buffer.slice(0, data.length), direct);
		} finally {
			MemoryUtil.memFree(direct);
		}
	}

	private static byte[] contents(long buffer, long size) {
		return MemorySegment.ofAddress(Native.bufferContents(buffer)).reinterpret(size).toArray(JAVA_BYTE);
	}
}
