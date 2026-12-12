// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.gbuffers;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuDevice;
import dev.mcms.metal.MetalBridge;
import dev.mcms.shaders.runtime.entities.EntityCapture;
import dev.mcms.shaders.runtime.entities.EntityVertexIds;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/**
 * The per-vertex id side buffers the vertex stage reads at {@code [[vertex_id]]} (plan.md E4, ProgramRequest.PerVertexIds).
 *
 * <p>Each staged vertex buffer's upload publishes its ranges' ids ({@link #publish}): one entry per stride the upload
 * packed, keyed by the vertex buffer object, so a draw finds the records of the upload that wrote its vertices. A
 * publish replaces everything the same vertex buffer served before, because the game pools vertex buffers and a reused
 * one holds the new frame's vertices. An entry serves its vertex buffer only while that buffer is open: the game may
 * close a pooled buffer and hand its address to a new one, and the new buffer must not read the old records.
 *
 * <p>Three bind paths avoid unnecessary GPU copies:
 * <ul>
 * <li>A stride whose every uploaded vertex shares one non-default triple binds those 12 bytes inline via
 * {@link MetalBridge#renderBytesAt} ({@link #bind} returns {@code -1}, so {@code qsIdsDefault = 1} reads record 0).</li>
 * <li>A mixed stride writes its compact {@link EntityVertexIds#directBytes()} directly into a 3-slot {@link GpuBuffer}
 * ring ({@link #RING_SIZE} &gt; 2 in-flight frames so {@code MetalEncoder.writeToBuffer} hits its zero-blit CPU copy
 * path), and {@link #bind} returns {@link EntityVertexIds#baseVertex()} (&ge; 0) for {@code qsIdsBase}.</li>
 * <li>A draw no upload covers (or an omitted all-default stride) binds one shared defaults record ({@link #bind}
 * returns {@code -1}, so {@code qsIdsDefault = 1} reads record 0).</li>
 * </ul>
 */
final class VertexIdBuffers {

	/** The usage of the side buffers: read by the vertex stage, written by the engine's copies. */
	private static final int USAGE = GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST;
	/** Exceeds MetalEncoder's 2 in-flight frames so writes reuse an idle slot without a GPU blit. */
	private static final int RING_SIZE = 3;

	/** One (vertex buffer, stride) entry: either an inline uniform triple or a 3-slot ring of compact side buffers. */
	private static final class Entry {
		/** The vertex buffer this entry serves; null while the entry is free. */
		@Nullable GpuBuffer vertex;
		int stride;
		boolean uniform;
		int uEntity;
		int uBlock;
		int uItem;
		int baseVertex;
		final @Nullable GpuBuffer[] ring = new GpuBuffer[RING_SIZE];
		int cursor;
		@Nullable GpuBuffer bound;
	}

	private Entry[] entries = new Entry[0];
	private int entryCount;
	/** The defaults record: one record of the id maps' defaults, read by a draw with no records (made on the first bind). */
	private @Nullable GpuBuffer defaults;
	/** Native 12-byte scratch for binding uniform stride triples inline via {@link MetalBridge#renderBytesAt}. */
	private long uniformScratch = MemoryUtil.nmemCalloc(1, EntityVertexIds.BYTES_PER_VERTEX);

	/**
	 * Replaces what vertex buffer {@code vertex} serves with the side buffers of one upload: {@code ranges} (already
	 * resolved for the upload) gives one entry per non-default stride the upload packed. Entries of closed vertex
	 * buffers are released here too, so no entry keeps a buffer the game dropped.
	 */
	void publish(GpuBuffer vertex, EntityCapture.Ranges ranges) {
		for (int i = 0; i < entryCount; i++) {
			Entry e = entries[i];
			if (e.vertex != null && (e.vertex == vertex || e.vertex.isClosed())) {
				e.vertex = null;
				e.bound = null;
				e.uniform = false;
			}
		}
		GpuDevice device = null;
		CommandEncoder encoder = null;
		for (int p = 0; p < ranges.sideBufferCount(); p++) {
			EntityVertexIds ids = ranges.sideBufferAt(p);
			if (ids.isUniform()) {
				Entry e = acquire(vertex, ids.stride());
				e.uniform = true;
				e.uEntity = ids.uniformEntity();
				e.uBlock = ids.uniformBlockEntity();
				e.uItem = ids.uniformItem();
				e.baseVertex = 0;
				e.bound = null;
				continue;
			}
			if (ids.byteCount() == 0) {
				continue;
			}
			if (device == null) {
				device = RenderSystem.getDevice();
				encoder = device.createCommandEncoder();
			}
			write(device, encoder, acquire(vertex, ids.stride()), ids);
		}
	}

	/**
	 * Binds the side buffer (or inline uniform record) of vertex buffer {@code vertex} (its native handle) at
	 * {@code stride} to {@code slot}, or the shared defaults record when no open upload served that stride.
	 *
	 * @return {@code >= 0}: the compact side buffer's {@code baseVertex} ({@code qsIdsDefault = 0, qsIdsBase = result});
	 * {@code -1}: a single-record buffer (inline uniform or shared defaults) bound at record 0
	 * ({@code qsIdsDefault = 1, qsIdsBase = 0}).
	 */
	int bind(long enc, int slot, long vertex, int stride, int[] defaultIds) {
		for (int i = 0; i < entryCount; i++) {
			Entry e = entries[i];
			if (e.vertex != null && e.stride == stride && !e.vertex.isClosed()
					&& MetalBridge.bufferHandle(e.vertex) == vertex) {
				if (e.uniform) {
					if (uniformScratch != 0L) {
						MemoryUtil.memPutInt(uniformScratch, e.uEntity);
						MemoryUtil.memPutInt(uniformScratch + 4L, e.uBlock);
						MemoryUtil.memPutInt(uniformScratch + 8L, e.uItem);
						MetalBridge.renderBytesAt(enc, slot, uniformScratch, EntityVertexIds.BYTES_PER_VERTEX);
						return -1;
					}
					break;
				}
				if (e.bound != null) {
					MetalBridge.renderBuffer(enc, slot, e.bound, 0);
					return e.baseVertex;
				}
			}
		}
		if (defaults == null) {
			defaults = defaultsBuffer(defaultIds);
		}
		MetalBridge.renderBuffer(enc, slot, defaults, 0);
		return -1;
	}

	/** A free entry of this stride, else any free entry, else a new one; claimed for {@code vertex}. */
	private Entry acquire(GpuBuffer vertex, int stride) {
		Entry any = null;
		for (int i = 0; i < entryCount; i++) {
			Entry e = entries[i];
			if (e.vertex != null) {
				continue;
			}
			if (e.stride == stride) {
				any = e;
				break;
			}
			if (any == null) {
				any = e;
			}
		}
		if (any == null) {
			if (entryCount == entries.length) {
				entries = Arrays.copyOf(entries, Math.max(4, entries.length * 2));
			}
			any = new Entry();
			entries[entryCount++] = any;
		}
		any.vertex = vertex;
		any.stride = stride;
		return any;
	}

	/** Writes one mixed side buffer's direct bytes into the next slot of the entry's 3-slot device ring. */
	private static void write(GpuDevice device, CommandEncoder encoder, Entry e, EntityVertexIds ids) {
		int bytes = ids.byteCount();
		int slot = e.cursor;
		e.cursor = (slot + 1) % RING_SIZE;
		GpuBuffer buf = e.ring[slot];
		if (buf == null || buf.size() < bytes) {
			long size = buf == null ? bytes : Math.max(bytes, 2 * buf.size());
			if (buf != null) {
				buf.close();
			}
			buf = device.createBuffer(() -> "mcms per-vertex ids", USAGE, size);
			e.ring[slot] = buf;
		}
		e.bound = buf;
		e.uniform = false;
		e.baseVertex = ids.baseVertex();
		encoder.writeToBuffer(buf.slice(0, bytes), ids.directBytes());
	}

	/** The defaults record: the id maps' defaults, little-endian, as {@link EntityVertexIds} packs them. */
	private static GpuBuffer defaultsBuffer(int[] ids) {
		ByteBuffer value = ByteBuffer.allocateDirect(EntityVertexIds.BYTES_PER_VERTEX).order(ByteOrder.LITTLE_ENDIAN);
		value.putInt(0, ids[0]).putInt(4, ids[1]).putInt(8, ids[2]);
		return RenderSystem.getDevice().createBuffer(() -> "mcms default per-vertex ids", USAGE, value);
	}

	/** Releases every device buffer and native scratch. Safe to call more than once. */
	void close() {
		for (int i = 0; i < entryCount; i++) {
			Entry e = entries[i];
			for (int s = 0; s < RING_SIZE; s++) {
				if (e.ring[s] != null) {
					e.ring[s].close();
					e.ring[s] = null;
				}
			}
			e.bound = null;
			e.vertex = null;
			e.uniform = false;
		}
		entryCount = 0;
		if (defaults != null) {
			defaults.close();
			defaults = null;
		}
		if (uniformScratch != 0L) {
			MemoryUtil.nmemFree(uniformScratch);
			uniformScratch = 0L;
		}
	}
}
