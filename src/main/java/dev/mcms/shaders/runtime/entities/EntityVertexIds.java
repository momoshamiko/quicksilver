// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.entities;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.lwjgl.system.MemoryUtil;

/**
 * One vertex stride's side buffer of per-vertex ids (plan.md E4): one record of three ints (entityId,
 * blockEntityId, currentRenderedItemId, little-endian) per vertex, at the address a draw's {@code [[vertex_id]]}
 * (shifted by {@link #baseVertex()} in compact mode) reads (ProgramRequest.PerVertexIds). {@link EntityCapture.Ranges}
 * computes those addresses and packs directly into a reusable direct native buffer, avoiding intermediate int/byte
 * copies. When every uploaded vertex of the stride shares a single non-default triple, {@link #isUniform()} is true
 * and no side-buffer memory is written at all.
 */
public final class EntityVertexIds {

	/** The side buffer's record size in bytes (ProgramRequest.PerVertexIds: three ints). */
	public static final int BYTES_PER_VERTEX = 12;

	private int stride;
	private int defaultEntity;
	private int defaultBlockEntity;
	private int defaultItem;
	private ByteBuffer direct = ByteBuffer.allocateDirect(16 * BYTES_PER_VERTEX).order(ByteOrder.LITTLE_ENDIAN);
	private long directAddr = MemoryUtil.memAddress(direct);
	private int directVertexCapacity = 16;
	private int vertices;
	private int baseVertex;
	private int vertexCount;
	private int byteCount;
	private boolean uniform;
	private int uniformEntity;
	private int uniformBlockEntity;
	private int uniformItem;
	/** Lazily materialized heap copy for tests calling {@link #bytes()}; never touched by the runtime upload path. */
	private byte[] bytesCache = new byte[0];
	private boolean bytesMaterialized;

	public EntityVertexIds(int stride, int entityId, int blockEntityId, int itemId) {
		reset(stride, entityId, blockEntityId, itemId);
	}

	/**
	 * Starts a new frame for this stride: no vertex is claimed, unclaimed vertices read the given defaults (the id
	 * maps' unlisted or absent values).
	 */
	public void reset(int stride, int entityId, int blockEntityId, int itemId) {
		if (stride <= 0) {
			throw new IllegalArgumentException("stride " + stride);
		}
		this.stride = stride;
		this.defaultEntity = entityId;
		this.defaultBlockEntity = blockEntityId;
		this.defaultItem = itemId;
		this.vertices = 0;
		this.baseVertex = 0;
		this.vertexCount = 0;
		this.byteCount = 0;
		this.uniform = false;
		this.uniformEntity = 0;
		this.uniformBlockEntity = 0;
		this.uniformItem = 0;
		this.bytesMaterialized = false;
	}

	/** The vertex size this buffer's records belong to. */
	public int stride() {
		return stride;
	}

	/** True when every uploaded vertex of this stride shares one non-default id triple (no side-buffer upload needed). */
	public boolean isUniform() {
		return uniform;
	}

	/** The shared {@code entityId} when {@link #isUniform()} is true. */
	public int uniformEntity() {
		return uniformEntity;
	}

	/** The shared {@code blockEntityId} when {@link #isUniform()} is true. */
	public int uniformBlockEntity() {
		return uniformBlockEntity;
	}

	/** The shared {@code currentRenderedItemId} when {@link #isUniform()} is true. */
	public int uniformItem() {
		return uniformItem;
	}

	/** The first uploaded vertex index covered by {@link #directBytes()} (0 in legacy mode or when uniform). */
	public int baseVertex() {
		return baseVertex;
	}

	/** The number of packed vertex records in {@link #directBytes()} (0 when uniform). */
	public int vertexCount() {
		return vertexCount;
	}

	/** Marks this stride as uniform across all uploaded vertices with the given triple (0 bytes to upload). */
	void setUniform(int entityId, int blockEntityId, int itemId) {
		this.uniform = true;
		this.uniformEntity = entityId;
		this.uniformBlockEntity = blockEntityId;
		this.uniformItem = itemId;
		this.baseVertex = 0;
		this.vertexCount = 0;
		this.vertices = 0;
		this.byteCount = 0;
		this.bytesMaterialized = false;
	}

	/** Prepares a direct packed window {@code [baseVertex, baseVertex + count)} filled with the stride's defaults. */
	void beginPacked(int baseVertex, int count) {
		if (baseVertex < 0) {
			throw new IllegalArgumentException("baseVertex " + baseVertex);
		}
		if (count < 0) {
			throw new IllegalArgumentException("count " + count);
		}
		ensureCapacity(count, false);
		fillTriple(directAddr, 0, count, defaultEntity, defaultBlockEntity, defaultItem);
		this.uniform = false;
		this.baseVertex = baseVertex;
		this.vertexCount = count;
		this.vertices = count;
		this.byteCount = count * BYTES_PER_VERTEX;
		this.bytesMaterialized = false;
	}

	/** Fills {@code count} consecutive records starting at {@code localStart} in the packed window. */
	void fillRange(int localStart, int count, int entityId, int blockEntityId, int itemId) {
		if (localStart < 0 || count < 0 || localStart + count > vertexCount) {
			throw new IllegalArgumentException(
				"range [" + localStart + ", " + (localStart + count) + ") outside [0, " + vertexCount + ")");
		}
		fillTriple(directAddr, localStart, count, entityId, blockEntityId, itemId);
		this.bytesMaterialized = false;
	}

	/** Writes one vertex's record at an absolute vertex index (growing the buffer as needed). */
	public void vertex(int index, int entityId, int blockEntityId, int itemId) {
		if (index < 0) {
			throw new IllegalArgumentException("vertex " + index);
		}
		ensure(index + 1);
		long at = directAddr + (long) index * BYTES_PER_VERTEX;
		MemoryUtil.memPutInt(at, entityId);
		MemoryUtil.memPutInt(at + 4L, blockEntityId);
		MemoryUtil.memPutInt(at + 8L, itemId);
		this.bytesMaterialized = false;
	}

	private void ensure(int count) {
		if (count <= vertices) {
			return;
		}
		ensureCapacity(count, true);
		fillTriple(directAddr, vertices, count - vertices, defaultEntity, defaultBlockEntity, defaultItem);
		vertices = count;
	}

	private void ensureCapacity(int count, boolean preserve) {
		if (count <= directVertexCapacity) {
			return;
		}
		long grown = Math.max(16L, directVertexCapacity);
		while (grown < count) {
			grown *= 2L;
		}
		long byteLen = grown * BYTES_PER_VERTEX;
		if (byteLen > Integer.MAX_VALUE) {
			long needed = (long) count * BYTES_PER_VERTEX;
			if (needed > Integer.MAX_VALUE) {
				throw new IllegalArgumentException("vertex count overflow: " + count);
			}
			grown = count;
			byteLen = needed;
		}
		ByteBuffer next = ByteBuffer.allocateDirect((int) byteLen).order(ByteOrder.LITTLE_ENDIAN);
		long nextAddr = MemoryUtil.memAddress(next);
		if (preserve && vertices > 0) {
			MemoryUtil.memCopy(directAddr, nextAddr, (long) vertices * BYTES_PER_VERTEX);
		}
		direct = next;
		directAddr = nextAddr;
		directVertexCapacity = (int) grown;
	}

	/** Fills {@code count} 12-byte records starting at {@code vertexOffset} using power-of-2 doubling memCopy. */
	private static void fillTriple(long baseAddr, int vertexOffset, int count, int e, int b, int i) {
		if (count <= 0) {
			return;
		}
		long start = baseAddr + (long) vertexOffset * BYTES_PER_VERTEX;
		MemoryUtil.memPutInt(start, e);
		MemoryUtil.memPutInt(start + 4L, b);
		MemoryUtil.memPutInt(start + 8L, i);
		int filled = 1;
		while (filled < count) {
			int chunk = Math.min(filled, count - filled);
			MemoryUtil.memCopy(start, start + (long) filled * BYTES_PER_VERTEX, (long) chunk * BYTES_PER_VERTEX);
			filled += chunk;
		}
	}

	/**
	 * Packs the records for an upload of {@code totalBytes} staging bytes. The upload pads each draw's start to its
	 * own stride, so the packed buffer can address more vertices than the staging bytes hold: the side buffer covers
	 * every vertex written, and the staging size otherwise.
	 */
	public void build(long totalBytes) {
		int count = Math.max(vertices, (int) ((totalBytes + stride - 1) / stride));
		ensure(count);
		this.uniform = false;
		this.baseVertex = 0;
		this.vertexCount = count;
		this.byteCount = count * BYTES_PER_VERTEX;
		this.bytesMaterialized = false;
	}

	/** Direct little-endian view of the packed records ({@code 0..byteCount()}), allocation-free. */
	public ByteBuffer directBytes() {
		direct.limit(byteCount).position(0);
		return direct;
	}

	/**
	 * The packed side-buffer bytes of the last build (materialized on demand for tests); the first {@link #byteCount()}
	 * are valid.
	 */
	public byte[] bytes() {
		if (!bytesMaterialized) {
			if (bytesCache.length < byteCount) {
				bytesCache = new byte[Math.max(byteCount, bytesCache.length * 2)];
			}
			if (byteCount > 0) {
				direct.limit(byteCount).position(0);
				direct.get(bytesCache, 0, byteCount);
				direct.position(0);
			}
			bytesMaterialized = true;
		}
		return bytesCache;
	}

	/** The number of valid bytes in {@link #directBytes()} / {@link #bytes()} after the last build (0 when uniform). */
	public int byteCount() {
		return byteCount;
	}

	/** The ids of one vertex of a packed side buffer, for tests and the engine's CPU-side checks. */
	public static int[] idAt(byte[] buffer, int vertexIndex) {
		int at = vertexIndex * BYTES_PER_VERTEX;
		return new int[] {readInt(buffer, at), readInt(buffer, at + 4), readInt(buffer, at + 8)};
	}

	private static int readInt(byte[] b, int at) {
		return (b[at] & 0xff) | (b[at + 1] & 0xff) << 8 | (b[at + 2] & 0xff) << 16 | (b[at + 3] & 0xff) << 24;
	}
}
