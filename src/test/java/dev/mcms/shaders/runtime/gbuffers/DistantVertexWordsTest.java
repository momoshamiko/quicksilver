// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.gbuffers;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import dev.mcms.shaders.runtime.distant.DistantVertices;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The vertex descriptor the Distant Horizons pack pipeline is built with (the vertex half of the int descriptor mc_pipeline_new reads):
 * one buffer at the engine's vertex-data slot (27) with DH's 16-byte (DH 3.3.4, six attributes) or 24-byte (DH 3.4.0, seven
 * attributes including {@code offsetData}) stride, at the offsets and with the Metal formats the DH layouts name. The Metal
 * enum values are MTLVertexFormat's: UShort3 = 14, UShort = 49, UChar4Normalized = 9, UChar = 45, UChar4 = 3.
 */
class DistantVertexWordsTest {

	@Test
	void theDistantFormatDescribesTheSixAttributesOfTheSixteenByteVertex() {
		assertEquals(16, DistantPipelines.FORMAT.getVertexSize());
		int[] words = GbufferPlans.vertexWordsOf(DistantPipelines.FORMAT, DistantVertices.layout());
		assertArrayEquals(new int[] {
			1, 27, 16, 0,                  // one buffer: index 27, stride 16, per vertex
			6,                             // six attributes: location, buffer, offset, format
			0, 27, 0, 14,                  // POSITION: vPosition, UShort3 at 0
			1, 27, 6, 49,                  // LIGHTMAP: meta, UShort at 6
			2, 27, 8, 9,                   // COLOR: vColor, UChar4Normalized at 8
			3, 27, 12, 45,                 // DH material: irisMaterial, UChar at 12
			4, 27, 13, 45,                 // NORMAL: irisNormal, UChar at 13
			5, 27, 6, 49,                  // TEXCOORD2: meta, UShort at 6
		}, words);
	}

	@Test
	void theDh340FormatDescribesSevenAttributesWithTwentyFourByteStrideAndOffsetData() {
		assertEquals(24, DistantPipelines.FORMAT_24.getVertexSize());
		int[] words = GbufferPlans.vertexWordsOf(DistantPipelines.FORMAT_24, DistantVertices.layout24());
		assertArrayEquals(new int[] {
			1, 27, 24, 0,                  // one buffer: index 27, stride 24, per vertex
			7,                             // seven attributes: location, buffer, offset, format
			0, 27, 0, 14,                  // POSITION: vPosition, UShort3 at 0
			1, 27, 6, 49,                  // LIGHTMAP: meta, UShort at 6
			2, 27, 8, 9,                   // COLOR: vColor, UChar4Normalized at 8
			3, 27, 12, 45,                 // DH material: irisMaterial, UChar at 12
			4, 27, 13, 45,                 // NORMAL: irisNormal, UChar at 13
			5, 27, 6, 49,                  // TEXCOORD2: meta, UShort at 6
			6, 27, 16, 3,                  // DH_OFFSET: offsetData, UChar4 at 16
		}, words);
	}

	@Test
	void pipelinesSelectsTheFormatMatchingTheRequestedVertexStride() {
		List<RenderPipeline> dh334 = DistantPipelines.pipelines(16);
		assertEquals(2, dh334.size());
		assertEquals("distanthorizons:opaque_terrain", dh334.get(0).getLocation().toString());
		assertEquals("distanthorizons:transparent_terrain", dh334.get(1).getLocation().toString());
		assertEquals(DistantPipelines.FORMAT, dh334.get(0).getVertexFormatBinding(0));
		assertEquals(DistantPipelines.FORMAT, dh334.get(1).getVertexFormatBinding(0));
		assertEquals(16, dh334.get(0).getVertexFormatBinding(0).getVertexSize());
		assertEquals(16, dh334.get(1).getVertexFormatBinding(0).getVertexSize());

		List<RenderPipeline> dh340 = DistantPipelines.pipelines(24);
		assertEquals(2, dh340.size());
		assertEquals("distanthorizons:opaque_terrain", dh340.get(0).getLocation().toString());
		assertEquals("distanthorizons:transparent_terrain", dh340.get(1).getLocation().toString());
		assertEquals(DistantPipelines.FORMAT_24, dh340.get(0).getVertexFormatBinding(0));
		assertEquals(DistantPipelines.FORMAT_24, dh340.get(1).getVertexFormatBinding(0));
		assertEquals(24, dh340.get(0).getVertexFormatBinding(0).getVertexSize());
		assertEquals(24, dh340.get(1).getVertexFormatBinding(0).getVertexSize());
	}

	@Test
	void isFormatRecognisesBothDistantFormatsAndSodiumFormatsExcludesBoth() {
		VertexFormat other = VertexFormat.builder(0)
			.addAttribute("Position", GpuFormat.RGB32_FLOAT)
			.build();
		assertTrue(DistantPipelines.isFormat(DistantPipelines.FORMAT));
		assertTrue(DistantPipelines.isFormat(DistantPipelines.FORMAT_24));
		assertFalse(DistantPipelines.isFormat(other));
		assertFalse(DistantPipelines.isFormat(null));

		boolean hadFormat16 = VertexLayoutRegistry.isRegistered(DistantPipelines.FORMAT);
		boolean hadFormat24 = VertexLayoutRegistry.isRegistered(DistantPipelines.FORMAT_24);
		DistantPipelines.register();
		try {
			assertTrue(VertexLayoutRegistry.isRegistered(DistantPipelines.FORMAT));
			assertTrue(VertexLayoutRegistry.isRegistered(DistantPipelines.FORMAT_24));
			assertEquals(DistantVertices.layout(), VertexLayoutRegistry.vertexLayoutFor(DistantPipelines.FORMAT));
			assertEquals(DistantVertices.layout24(), VertexLayoutRegistry.vertexLayoutFor(DistantPipelines.FORMAT_24));
			List<VertexFormat> sodium = GbufferPlans.sodiumFormats();
			assertFalse(sodium.contains(DistantPipelines.FORMAT), "DH 16-byte format must not enter Sodium terrain plans");
			assertFalse(sodium.contains(DistantPipelines.FORMAT_24), "DH 24-byte format must not enter Sodium terrain plans");
		} finally {
			if (!hadFormat16) {
				VertexLayoutRegistry.unregister(DistantPipelines.FORMAT);
			}
			if (!hadFormat24) {
				VertexLayoutRegistry.unregister(DistantPipelines.FORMAT_24);
			}
		}
	}
}
