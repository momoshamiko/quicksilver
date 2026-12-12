// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.metal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.mcms.glsl.Translator;
import dev.mcms.glsl.msl.ProgramRequest;
import dev.mcms.glsl.msl.ProgramRequest.ColorTarget;
import dev.mcms.glsl.msl.ProgramRequest.PerVertexIds;
import dev.mcms.glsl.msl.ProgramRequest.StageSource;
import dev.mcms.glsl.msl.ProgramRequest.UniformField;
import dev.mcms.glsl.msl.ProgramRequest.UniformSchema;
import dev.mcms.glsl.msl.ProgramRequest.VertexAttribute;
import dev.mcms.glsl.msl.ProgramRequest.VertexLayout;
import dev.mcms.glsl.msl.ProgramTranslation;
import dev.mcms.glsl.sema.SourceLine;
import dev.mcms.glsl.sema.Stage;
import dev.mcms.metal.MetalBridge;
import dev.mcms.shaders.runtime.EngineSlots;
import dev.mcms.shaders.runtime.ProgramRequests;
import dev.mcms.shaders.runtime.entities.EntityVertexIds;
import dev.mcms.shaders.runtime.uniforms.Std140;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

/**
 * Hardware execution proof for compact per-vertex id side buffers ({@code qsIdsBase}) and inline 12-byte uniform
 * triples ({@link MetalBridge#renderBytesAt} + {@code qsIdsDefault = 1}) on the real Metal device.
 */
@Tag("gpu")
class PerVertexIdsCompactGpuTest {

	private static final String VS = """
		#version 330
		in vec2 vaPosition;
		void main() { gl_Position = vec4(vaPosition, 0.0, 1.0); }
		""";

	private static final String FS = """
		#version 330
		uniform int entityId;
		uniform int blockEntityId;
		uniform int currentRenderedItemId;
		out vec4 c;
		void main() {
			c = vec4(float(entityId), float(blockEntityId), float(currentRenderedItemId), 1.0);
		}
		""";

	private static final int PRIMITIVE_TRIANGLE = 3;
	private static final int WRITE_MASK_ALL = 15;
	private static final int USAGE_RENDER_TARGET = 4;
	private static final int USAGE_SHADER_READ = 1;

	@Test
	void drawBlockSizeRemains416BytesWithQsIdsBase() {
		assertEquals(416, Std140.paddedSize(ProgramRequests.DRAW_BLOCK));
		assertEquals(408, drawFieldOffset(ProgramRequests.DRAW_IDS_DEFAULT));
		assertEquals(412, drawFieldOffset(ProgramRequests.DRAW_IDS_BASE));
	}

	@Test
	void compactBaseVertexOffsetAndInlineUniformBytesProduceExactIdsOnMetal() {
		ProgramTranslation t = translate();
		assertTrue(t.ok(), t.diagnostics().toString());

		int width = 16, height = 8;
		int drawBytes = Std140.paddedSize(ProgramRequests.DRAW_BLOCK);
		int offDefault = drawFieldOffset(ProgramRequests.DRAW_IDS_DEFAULT);
		int offBase = drawFieldOffset(ProgramRequests.DRAW_IDS_BASE);

		try (HeadlessGpu gpu = new HeadlessGpu()) {
			long ctx = gpu.context();
			long enc = gpu.encoder();
			ShaderNative.Compiled lib = ShaderNative.libraryNew(ctx, t.msl(), ShaderNative.MSL_3_1,
				ShaderNative.MATH_PACKS, true);
			assertTrue(lib.ok(), () -> "MSL compile failed: " + lib.error());
			int[] descriptor = {1, 0, 8, 0, 1, 0, 0, 0, HeadlessGpu.VERTEX_FORMAT_FLOAT2, 1,
				HeadlessGpu.RGBA32_FLOAT, WRITE_MASK_ALL, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3};
			long pso = MetalBridge.pipelineNew(ctx, lib.library(), t.vertexEntry(), lib.library(), t.fragmentEntry(),
				descriptor);
			long target = 0, vertexBuffer = 0, compactIdsBuffer = 0, indexBuffer = 0;
			long drawScratch = MemoryUtil.nmemCalloc(1, drawBytes);
			long uniformScratch = MemoryUtil.nmemCalloc(1, EntityVertexIds.BYTES_PER_VERTEX);
			try {
				target = MetalBridge.textureNew(ctx, HeadlessGpu.RGBA32_FLOAT, width, height,
					USAGE_RENDER_TARGET | USAGE_SHADER_READ);

				// Vertex buffer holds 508 vertices:
				// - vertices 100..107: left quad (100..103) + right quad (104..107) for compact draw at baseVertex = 100
				// - vertices 500..503: full-screen quad for inline uniform draw at baseVertex = 500
				float[] positions = new float[504 * 2];
				putQuad(positions, 100, -1f, 0f, -1f, 1f);
				putQuad(positions, 104, 0f, 1f, -1f, 1f);
				putQuad(positions, 500, -1f, 1f, -1f, 1f);
				byte[] vertexBytes = new byte[positions.length * 4];
				ByteBuffer.wrap(vertexBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().put(positions);
				vertexBuffer = MetalBridge.newBuffer(ctx, vertexBytes.length);
				copyToBuffer(vertexBuffer, vertexBytes);

				// Two quads (12 uint16 indices): first 6 indices cover quad 0, all 12 cover quad 0 + quad 1.
				short[] indices = {0, 1, 2, 2, 1, 3, 4, 5, 6, 6, 5, 7};
				byte[] indexBytes = new byte[indices.length * 2];
				ByteBuffer.wrap(indexBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(indices);
				indexBuffer = MetalBridge.newBuffer(ctx, indexBytes.length);
				copyToBuffer(indexBuffer, indexBytes);

				// Compact side buffer of ONLY 8 records (indices 0..7) representing vertex_id 100..107!
				byte[] compactIds = new byte[8 * EntityVertexIds.BYTES_PER_VERTEX];
				ByteBuffer idBuf = ByteBuffer.wrap(compactIds).order(ByteOrder.LITTLE_ENDIAN);
				for (int v = 0; v < 4; v++) {
					idBuf.putInt(21).putInt(200).putInt(7);
				}
				for (int v = 4; v < 8; v++) {
					idBuf.putInt(42).putInt(240).putInt(9);
				}
				compactIdsBuffer = MetalBridge.newBuffer(ctx, compactIds.length);
				copyToBuffer(compactIdsBuffer, compactIds);

				// Case 1: Compact mixed buffer (qsIdsDefault = 0, qsIdsBase = 100, draw baseVertex = 100).
				MemoryUtil.memPutInt(drawScratch + offDefault, 0);
				MemoryUtil.memPutInt(drawScratch + offBase, 100);
				MetalBridge.renderBegin(enc, new long[] {target}, new float[][] {{0, 0, 0, 0}}, 0, false, 0,
					width, height);
				MetalBridge.renderPipeline(enc, pso, 0, false, false, 0, 0, PRIMITIVE_TRIANGLE);
				MetalBridge.vertexBuffer(enc, 0, vertexBuffer, 0);
				MetalBridge.renderBuffer(enc, EngineSlots.PER_VERTEX_IDS, compactIdsBuffer, 0);
				MetalBridge.renderBytesAt(enc, EngineSlots.DRAW, drawScratch, drawBytes);
				MetalBridge.indexBuffer(enc, indexBuffer, false);
				MetalBridge.drawIndexed(enc, 12, 1, 0, 100, 0);
				MetalBridge.endEncoders(enc);
				MetalBridge.commitAndWait(enc);

				float[] compactPixels = readFloatPixels(gpu, target, width, height);
				for (int y = 0; y < height; y++) {
					for (int x = 0; x < width; x++) {
						int i = (y * width + x) * 4;
						boolean left = x < width / 2;
						assertEquals(left ? 21 : 42, compactPixels[i], x + "," + y + " compact entityId");
						assertEquals(left ? 200 : 240, compactPixels[i + 1], x + "," + y + " compact blockEntityId");
						assertEquals(left ? 7 : 9, compactPixels[i + 2], x + "," + y + " compact itemId");
						assertEquals(1.0f, compactPixels[i + 3], x + "," + y + " compact alpha");
					}
				}

				// Case 2: Inline 12-byte uniform via MetalBridge.renderBytesAt (qsIdsDefault = 1, qsIdsBase = 0,
				// draw baseVertex = 500) -> every vertex reads record 0 regardless of vertex_id!
				MemoryUtil.memPutInt(drawScratch + offDefault, 1);
				MemoryUtil.memPutInt(drawScratch + offBase, 0);
				MemoryUtil.memPutInt(uniformScratch, 65535);
				MemoryUtil.memPutInt(uniformScratch + 4L, 17);
				MemoryUtil.memPutInt(uniformScratch + 8L, 88);
				MetalBridge.renderBegin(enc, new long[] {target}, new float[][] {{0, 0, 0, 0}}, 0, false, 0,
					width, height);
				MetalBridge.renderPipeline(enc, pso, 0, false, false, 0, 0, PRIMITIVE_TRIANGLE);
				MetalBridge.vertexBuffer(enc, 0, vertexBuffer, 0);
				MetalBridge.renderBytesAt(enc, EngineSlots.PER_VERTEX_IDS, uniformScratch,
					EntityVertexIds.BYTES_PER_VERTEX);
				MetalBridge.renderBytesAt(enc, EngineSlots.DRAW, drawScratch, drawBytes);
				MetalBridge.indexBuffer(enc, indexBuffer, false);
				MetalBridge.drawIndexed(enc, 6, 1, 0, 500, 0);
				MetalBridge.endEncoders(enc);
				MetalBridge.commitAndWait(enc);

				float[] uniformPixels = readFloatPixels(gpu, target, width, height);
				for (int y = 0; y < height; y++) {
					for (int x = 0; x < width; x++) {
						int i = (y * width + x) * 4;
						assertEquals(65535f, uniformPixels[i], x + "," + y + " uniform entityId");
						assertEquals(17f, uniformPixels[i + 1], x + "," + y + " uniform blockEntityId");
						assertEquals(88f, uniformPixels[i + 2], x + "," + y + " uniform itemId");
						assertEquals(1.0f, uniformPixels[i + 3], x + "," + y + " uniform alpha");
					}
				}
			} finally {
				MemoryUtil.nmemFree(drawScratch);
				MemoryUtil.nmemFree(uniformScratch);
				if (target != 0) MetalBridge.release(target);
				if (vertexBuffer != 0) MetalBridge.release(vertexBuffer);
				if (compactIdsBuffer != 0) MetalBridge.release(compactIdsBuffer);
				if (indexBuffer != 0) MetalBridge.release(indexBuffer);
				MetalBridge.release(pso);
				MetalBridge.release(lib.library());
			}
		}
	}

	private static ProgramTranslation translate() {
		List<SourceLine> vl = IntStream.rangeClosed(1, VS.split("\n", -1).length).mapToObj(i -> new SourceLine("vs", i))
			.toList();
		List<SourceLine> fl = IntStream.rangeClosed(1, FS.split("\n", -1).length).mapToObj(i -> new SourceLine("fs", i))
			.toList();
		return Translator.translate(new ProgramRequest("gbuffers_entities_compact",
			ProgramRequest.Family.GBUFFERS,
			List.of(new StageSource(Stage.VERTEX, VS, vl), new StageSource(Stage.FRAGMENT, FS, fl)),
			VertexLayout.of(new VertexAttribute(ProgramRequest.Semantic.POSITION, "float2", 0, 0)),
			List.of(new ColorTarget(0, 0, 4)), List.of(), List.of(), List.of(),
			new UniformSchema(List.of(ProgramRequests.DRAW_BLOCK)), null, false,
			new PerVertexIds(EngineSlots.PER_VERTEX_IDS, ProgramRequests.DRAW_BLOCK.name(),
				ProgramRequests.DRAW_IDS_DEFAULT, ProgramRequests.DRAW_IDS_BASE)));
	}

	private static int drawFieldOffset(String name) {
		for (UniformField f : ProgramRequests.DRAW_BLOCK.fields()) {
			if (f.name().equals(name)) {
				return f.offset();
			}
		}
		throw new AssertionError("missing QsDraw field " + name);
	}

	private static void putQuad(float[] positions, int firstVertex, float x0, float x1, float y0, float y1) {
		float[][] corners = {{x0, y1}, {x1, y1}, {x0, y0}, {x1, y0}};
		for (int i = 0; i < 4; i++) {
			positions[(firstVertex + i) * 2] = corners[i][0];
			positions[(firstVertex + i) * 2 + 1] = corners[i][1];
		}
	}

	private static void copyToBuffer(long buffer, byte[] data) {
		long dst = MetalBridge.bufferContents(buffer);
		for (int i = 0; i < data.length; i++) {
			MemoryUtil.memPutByte(dst + i, data[i]);
		}
	}

	private static float[] readFloatPixels(HeadlessGpu gpu, long target, int width, int height) {
		byte[] bytes = gpu.readTexture(target, 0, 0, width, height, 1, 16);
		float[] rgba = new float[width * height * 4];
		ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(rgba);
		return rgba;
	}
}
