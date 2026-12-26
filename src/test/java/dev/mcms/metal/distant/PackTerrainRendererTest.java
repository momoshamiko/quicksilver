// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.distant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainRenderPass;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiVertexBufferWrapper;
import dev.mcms.metal.distant.PackTerrainFixtures.Section;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Which buffers of Distant Horizons {@link PackTerrainRenderer} draws, in which order and where, and what {@link PackVertexBuffer} keeps
 * (ADR 0019). The passes and buffers are fakes that write down the calls; {@code DistantPackDrawGpuTest} draws on Metal.
 */
class PackTerrainRendererTest {

	private static final class FakeBuffer implements GpuBuffer {
		final String name;
		final long size;
		boolean closed;

		FakeBuffer(String name, long size) {
			this.name = name;
			this.size = size;
		}

		@Override
		public long size() {
			return this.size;
		}

		@Override
		public int usage() {
			return USAGE_VERTEX;
		}

		@Override
		public boolean isClosed() {
			return this.closed;
		}

		@Override
		public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
			throw new UnsupportedOperationException();
		}

		@Override
		public void close() {
			this.closed = true;
		}
	}

	private final List<FakeBuffer> made = new ArrayList<>();
	private final List<String> calls = new ArrayList<>();

	private final GpuDevice device = (GpuDevice) Proxy.newProxyInstance(GpuDevice.class.getClassLoader(), new Class<?>[] {GpuDevice.class},
		(proxy, method, args) -> {
			assertEquals("createBuffer", method.getName());
			assertEquals(GpuBuffer.USAGE_VERTEX, args[1]);
			FakeBuffer buffer = new FakeBuffer((String) ((Supplier<?>) args[0]).get(), ((ByteBuffer) args[2]).remaining());
			this.made.add(buffer);
			return buffer;
		});

	private final RenderPass pass = (RenderPass) Proxy.newProxyInstance(RenderPass.class.getClassLoader(), new Class<?>[] {RenderPass.class},
		(proxy, method, args) -> {
			if (method.getName().equals("setVertexBuffer")) {
				assertEquals(0, args[0]);
				this.calls.add(((FakeBuffer) ((GpuBufferSlice) args[1]).buffer()).name);
			} else {
				assertEquals("drawIndexed", method.getName());
				assertEquals(List.of(1, 0, 0, 0), List.of(args[1], args[2], args[3], args[4]));
				this.calls.add("draw " + args[0]);
			}
			return null;
		});

	private IDhApiVertexBufferWrapper quads(String name, int quads) {
		return PackTerrainFixtures.buffer(this.device, name, ByteBuffer.allocateDirect(quads * 4 * 24), quads * 4);
	}

	private void draw(EDhApiTerrainRenderPass which, Section... nearToFar) {
		PackTerrainFixtures.draw(this.pass, which, List.of(nearToFar), 100.5, 64.25, -20,
			(x, y, z) -> this.calls.add(x + " " + y + " " + z));
	}

	@Test
	void theOpaquePassDrawsNearToFarAtCameraRelativePositionsAndSkipsWhatHasNoVertices() {
		PackVertexBuffer closed = (PackVertexBuffer) quads("closed", 1);
		closed.close();
		draw(EDhApiTerrainRenderPass.OPAQUE,
			Section.opaque(0, -64, 0, quads("near a", 1), null, quads("empty", 0), closed, quads("near b", 3)),
			Section.opaque(1024, -64, -512, quads("far", 2)));
		assertEquals(List.of(
			"-100.5 -128.25 20.0", "near a", "draw 6",
			"-100.5 -128.25 20.0", "near b", "draw 18",
			"923.5 -128.25 -492.0", "far", "draw 12"), this.calls);
	}

	@Test
	void theTransparentPassDrawsItsOwnBuffersFarToNear() {
		IDhApiVertexBufferWrapper[] none = {};
		Section near = new Section(0, 0, 0, new IDhApiVertexBufferWrapper[] {quads("near solid", 1)}, none,
			new IDhApiVertexBufferWrapper[] {quads("near water", 1)});
		Section far = new Section(64, 0, 0, new IDhApiVertexBufferWrapper[] {quads("far solid", 1)}, none,
			new IDhApiVertexBufferWrapper[] {quads("far water", 1)});
		draw(EDhApiTerrainRenderPass.TRANSPARENT, near, far);
		assertEquals(List.of("-36.5 -64.25 20.0", "far water", "draw 6", "-100.5 -64.25 20.0", "near water", "draw 6"), this.calls);
	}

	@Test
	void thePassWithoutAmbientOcclusionDrawsItsOwnBuffersNearToFar() {
		IDhApiVertexBufferWrapper[] none = {};
		draw(EDhApiTerrainRenderPass.OPAQUE_WITHOUT_SSAO,
			new Section(0, 0, 0, new IDhApiVertexBufferWrapper[] {quads("solid", 1)}, new IDhApiVertexBufferWrapper[] {quads("near plants", 1)}, none),
			new Section(64, 0, 0, none, new IDhApiVertexBufferWrapper[] {quads("far plants", 1)}, none));
		assertEquals(List.of("-100.5 -64.25 20.0", "near plants", "draw 6", "-36.5 -64.25 20.0", "far plants", "draw 6"), this.calls);
	}

	@Test
	void eachUploadReplacesTheBufferAndClosingFreesIt() {
		PackVertexBuffer buffer = (PackVertexBuffer) quads("first", 2);
		assertEquals(8, buffer.getVertexCount());
		assertEquals(12, buffer.indexCount());
		buffer.upload(this.device, ByteBuffer.allocateDirect(4 * 24), 4);
		assertEquals(2, this.made.size());
		assertEquals(List.of(true, false), this.made.stream().map(b -> b.closed).toList(), "the first upload's memory is freed");
		assertNotNull(buffer.vertices());
		assertEquals(4, buffer.getVertexCount());
		buffer.close();
		assertEquals(List.of(true, true), this.made.stream().map(b -> b.closed).toList());
		assertNull(buffer.vertices());
		assertEquals(0, buffer.getVertexCount());
	}

	@Test
	void anUploadThatRunsAfterTheCloseMakesNoBuffer() {
		PackVertexBuffer buffer = new PackVertexBuffer("late");
		buffer.close();
		buffer.upload(this.device, ByteBuffer.allocateDirect(4 * 24), 4);
		assertEquals(List.of(), this.made, "nobody would free it");
		assertNull(buffer.vertices());
	}
}
