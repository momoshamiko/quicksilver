// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.distant;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainRenderPass;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiTerrainBufferContainer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiTerrainContainerUniformBufferWrapper;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiVertexBufferWrapper;
import com.seibel.distanthorizons.api.objects.math.DhApiVec3i;
import com.seibel.distanthorizons.api.objects.util.IDhApiReadOnlyList;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodQuadBuilder;
import com.seibel.distanthorizons.core.util.math.DhVec3d;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IClientLevelWrapper;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/** Distant Horizons vertices and sections for the tests of the pack's terrain draw, also those outside this package (ADR 0019). */
public final class PackTerrainFixtures {

	private static final IDhApiVertexBufferWrapper[] NONE = {};

	/** A level whose face shade is 1, as the engine makes it for a pack. */
	private static final IClientLevelWrapper LEVEL = (IClientLevelWrapper) Proxy.newProxyInstance(
		IClientLevelWrapper.class.getClassLoader(), new Class<?>[] {IClientLevelWrapper.class}, (proxy, method, args) ->
			method.getName().equals("getShade") ? 1.0f : null);

	/** An upward square of DH's: {@code width} columns of {@code 1 << detail} blocks from column ({@code x}, {@code z}) at block height {@code y}. */
	public record Square(int detail, int x, int y, int z, int width, int argb, int tile, int material, int skyLight, int blockLight,
			int topDrops) {

		public static Square of(int width, int argb) {
			return new Square(0, 0, 0, 0, width, argb, 0, 0, 0, 0, 0);
		}

		/** The vertices DH's own core writes for it under {@link PackRenderDefinition}. */
		public ByteBuffer vertices() {
			try (LodQuadBuilder builder = LodQuadBuilder.getBuilder(true, LEVEL, new PackRenderDefinition(null), (byte) this.detail);
					var checkout = LodQuadBuilder.ARRAY_LIST_POOL.checkoutByteBuffers(1)) {
				builder.addQuadUp((short) this.x, (short) this.y, (short) this.z, (short) this.width, this.argb, (short) this.tile,
					(byte) this.material, 0, (byte) this.skyLight, (byte) this.blockLight, (short) this.topDrops);
				ByteBuffer written = builder.makeOpaqueVertexBuffers(checkout).get(0);
				ByteBuffer copy = ByteBuffer.allocateDirect(written.remaining()).order(ByteOrder.LITTLE_ENDIAN);
				return copy.put(written.duplicate()).flip();
			}
		}
	}

	private PackTerrainFixtures() {
	}

	/** A buffer of {@code data} as DH uploads it. */
	public static IDhApiVertexBufferWrapper buffer(GpuDevice device, String name, ByteBuffer data, int vertices) {
		PackVertexBuffer buffer = new PackVertexBuffer(name);
		buffer.upload(device, data, vertices);
		return buffer;
	}

	/** A section with its corner and the buffers of the three passes. */
	public record Section(int x, int y, int z, IDhApiVertexBufferWrapper[] opaque, IDhApiVertexBufferWrapper[] withoutSsao,
			IDhApiVertexBufferWrapper[] transparent) implements IDhApiTerrainBufferContainer {

		public static Section opaque(int x, int y, int z, IDhApiVertexBufferWrapper... buffers) {
			return new Section(x, y, z, buffers, NONE, NONE);
		}

		@Override
		public IDhApiVertexBufferWrapper[] getVboOpaqueWrappers() {
			return this.opaque;
		}

		@Override
		public IDhApiVertexBufferWrapper[] getVboTransparentWrappers() {
			return this.transparent;
		}

		@Override
		public IDhApiVertexBufferWrapper[] getVboWithoutSsaoWrappers() {
			return this.withoutSsao;
		}

		@Override
		public DhApiVec3i getMinCornerBlockPos() {
			return new DhApiVec3i(this.x, this.y, this.z);
		}

		@Override
		public IDhApiTerrainContainerUniformBufferWrapper getUniformContainer() {
			throw new AssertionError("the pack's draw needs no uniforms of DH");
		}

		@Override
		public byte getDetailLevel() {
			return 0;
		}

		@Override
		public int getLodPosX() {
			return 0;
		}

		@Override
		public int getLodPosZ() {
			return 0;
		}
	}

	/** Told each draw's camera-relative position. */
	public interface Offsets {
		void next(float x, float y, float z);
	}

	/** {@link PackTerrainRenderer#draw} over sections in DH's near to far order. */
	public static void draw(RenderPass pass, EDhApiTerrainRenderPass which, List<? extends IDhApiTerrainBufferContainer> nearToFar,
			double cameraX, double cameraY, double cameraZ, Offsets offsets) {
		IDhApiReadOnlyList<IDhApiTerrainBufferContainer> list = new IDhApiReadOnlyList<>() {
			@Override
			public IDhApiTerrainBufferContainer get(int index) {
				return nearToFar.get(index);
			}

			@Override
			public int size() {
				return nearToFar.size();
			}
		};
		PackTerrainRenderer.draw(pass, which, list, new DhVec3d(cameraX, cameraY, cameraZ), offsets::next);
	}
}
