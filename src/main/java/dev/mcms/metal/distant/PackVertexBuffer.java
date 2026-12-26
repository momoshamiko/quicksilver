// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.distant;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiVertexBufferWrapper;
import java.nio.ByteBuffer;
import org.jspecify.annotations.Nullable;

/**
 * One buffer of Distant Horizons terrain in the 24-byte vertex a pack's {@code dh_} programs read
 * ({@link dev.mcms.shaders.runtime.distant.DistantVertices#layout24}), as DH's core wrote it for {@link PackRenderDefinition} (ADR 0019).
 * Render thread.
 */
final class PackVertexBuffer implements IDhApiVertexBufferWrapper {

	private final String name;
	private @Nullable GpuBufferSlice vertices;
	private int vertexCount;
	private boolean closed;

	PackVertexBuffer(String name) {
		this.name = name;
	}

	@Override
	public void uploadVertexBuffer(ByteBuffer data, int count) {
		upload(RenderSystem.getDevice(), data, count);
		// The game's shared quad indices grow to the largest buffer (PackTerrainRenderer reads them before it opens its pass).
		RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).requestIndexCount(indexCount());
	}

	/** Each upload makes a new buffer: the GPU may still read the last one for a frame in flight. */
	void upload(GpuDevice device, ByteBuffer data, int count) {
		if (this.closed) {
			return;  // DH closed the section while this upload was in its queue
		}
		release();
		if (count > 0) {
			this.vertices = device.createBuffer(() -> this.name, GpuBuffer.USAGE_VERTEX, data).slice();
			this.vertexCount = count;
		}
	}

	/** DH's index buffer holds the game's own quad order (0, 1, 2, 2, 3, 0), which one shared buffer serves. */
	@Override
	public void uploadIndexBuffer(ByteBuffer data, int count) {
	}

	/** The vertices to draw, or null while there are none. */
	@Nullable GpuBufferSlice vertices() {
		return this.vertices;
	}

	@Override
	public int getVertexCount() {
		return this.vertexCount;
	}

	/** Six indices for each quad of four vertices. */
	int indexCount() {
		return this.vertexCount / 4 * 6;
	}

	@Override
	public void close() {
		this.closed = true;
		release();
	}

	private void release() {
		if (this.vertices != null) {
			this.vertices.buffer().close();
			this.vertices = null;
		}
		this.vertexCount = 0;
	}
}
