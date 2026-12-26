// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.distant;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.mcms.metal.distant.PackTerrainFixtures.Square;
import dev.mcms.shaders.runtime.distant.DistantVertices;
import com.seibel.distanthorizons.core.render.DhBlockTextureAtlasUploadHandler;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Distant Horizons 3.5.0's own core, given {@link PackRenderDefinition}, writes the 24-byte vertex the pack's {@code dh_} programs are
 * translated for ({@link DistantVertices#layout24}, ADR 0019). The jar on the test classpath is the pinned release, so a new pin that changes
 * the record fails here.
 */
class DistantHorizonsVerticesTest {

	private static final int SKY = 15, BLOCK = 6, MATERIAL = 4, TILE = 9;

	/** Two columns wide at column (3, 5) and block height 70, of columns {@code 1 << detail} blocks wide. */
	private static ByteBuffer square(int detail, int topDrops) {
		return new Square(detail, 3, 70, 5, 2, 0xFF804020, TILE, MATERIAL, SKY, BLOCK, topDrops).vertices();
	}

	private static int unsignedShort(ByteBuffer data, int vertex, int offset) {
		return Short.toUnsignedInt(data.getShort(vertex * DistantVertices.STRIDE_24 + offset));
	}

	private static int unsignedByte(ByteBuffer data, int vertex, int offset) {
		return Byte.toUnsignedInt(data.get(vertex * DistantVertices.STRIDE_24 + offset));
	}

	@Test
	void theQuadIsFourTwentyFourByteVerticesInBlocks() {
		ByteBuffer data = square(2, 0);
		assertEquals(4 * DistantVertices.STRIDE_24, data.remaining());
		TreeSet<String> corners = new TreeSet<>();
		for (int v = 0; v < 4; v++) {
			corners.add(unsignedShort(data, v, 0) + "," + unsignedShort(data, v, 2) + "," + unsignedShort(data, v, 4));
			assertEquals(SKY | BLOCK << 4, unsignedShort(data, v, DistantVertices.OFFSET_META) & 0xFF, "the light of vertex " + v);
			assertEquals(0x80, unsignedByte(data, v, DistantVertices.OFFSET_COLOUR), "red of vertex " + v);
			assertEquals(0x40, unsignedByte(data, v, DistantVertices.OFFSET_COLOUR + 1), "green of vertex " + v);
			assertEquals(0x20, unsignedByte(data, v, DistantVertices.OFFSET_COLOUR + 2), "blue of vertex " + v);
			assertEquals(0xFF, unsignedByte(data, v, DistantVertices.OFFSET_COLOUR + 3), "alpha of vertex " + v);
			assertEquals(MATERIAL, unsignedByte(data, v, DistantVertices.OFFSET_MATERIAL), "the material of vertex " + v);
			assertEquals(1, unsignedByte(data, v, DistantVertices.OFFSET_DIRECTION), "vertex " + v + " faces up");
			assertEquals(TILE, unsignedShort(data, v, DistantVertices.OFFSET_TILE), "the tile of vertex " + v);
			assertEquals(0, data.getInt(v * DistantVertices.STRIDE_24 + DistantVertices.OFFSET_OFFSET_DATA), "a box has no offset");
		}
		// Columns are 4 blocks wide at detail 2: (3, 5) to (5, 7) in columns is (12, 20) to (20, 28) in blocks.
		assertEquals(new TreeSet<>(List.of("12,70,20", "12,70,28", "20,70,20", "20,70,28")), corners);
	}

	/** Sloped water: DH lowers each corner by sixteenths of a block, four bits a corner, which the layout reads from the offset bytes. */
	@Test
	void aSlopedWaterCornerIsLoweredThroughTheOffsetBytes() {
		ByteBuffer data = square(0, 0x4321);
		TreeSet<Float> heights = new TreeSet<>();
		for (int v = 0; v < 4; v++) {
			assertEquals(0, unsignedByte(data, v, DistantVertices.OFFSET_OFFSET_DATA + 3), "the heights are not signed");
			heights.add(unsignedShort(data, v, 2) + unsignedByte(data, v, DistantVertices.OFFSET_OFFSET_DATA + 1) / 256f);
		}
		assertEquals(new TreeSet<>(List.of(70 - 1 / 16f, 70 - 2 / 16f, 70 - 3 / 16f, 70 - 4 / 16f)), heights);
	}

	@Test
	void dhsTextureUploadRunsWithTheAtlasOfThePacksDefinition() {
		// DH's core uploads its block textures before each terrain pass, whatever the definition, and does not expect a null atlas.
		assertDoesNotThrow(() -> new DhBlockTextureAtlasUploadHandler(new PackRenderDefinition(null).getTextureAtlasWrapper()).uploadPendingTiles());
	}
}
