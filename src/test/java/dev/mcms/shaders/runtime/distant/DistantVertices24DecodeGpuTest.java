// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.distant;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.vertex.VertexFormatElement;
import dev.mcms.glsl.Translator;
import dev.mcms.glsl.msl.ProgramRequest;
import dev.mcms.glsl.msl.ProgramRequest.ColorTarget;
import dev.mcms.glsl.msl.ProgramRequest.VertexAttribute;
import dev.mcms.glsl.msl.ProgramRequest.VertexLayout;
import dev.mcms.glsl.msl.ProgramTranslation;
import dev.mcms.glsl.sema.SourceLine;
import dev.mcms.glsl.sema.Stage;
import dev.mcms.metal.MetalBridge;
import dev.mcms.shaders.metal.HeadlessGpu;
import dev.mcms.shaders.metal.ShaderNative;
import dev.mcms.shaders.runtime.gbuffers.DistantPipelines;
import dev.mcms.shaders.runtime.gbuffers.VertexLayoutRegistry;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Metal GPU decode verification for Distant Horizons 3.4.0's 24-byte vertex ({@link DistantPipelines#FORMAT_24} with
 * {@link DistantVertices#layout24()}): unsigned vertices, signed 16-bit model vertices with fractional {@code offsetData},
 * unsigned 65535 without sign wrap when {@code (offsetData.w & 1) == 0}, micro-offsets from {@code meta}, and
 * {@code isFlatNearSide} ({@code offsetData.w & 2}) staying out of model-space {@code gl_Vertex}.
 */
@Tag("gpu")
final class DistantVertices24DecodeGpuTest {

	private static final int VERTEX_DATA = 27;

	private static final String VS = """
		#version 330
		in int dhMaterialId;
		out vec4 vPosition;
		out vec4 vNormalAndMat;
		out vec4 vLightAndColor;
		void main() {
			gl_Position = vec4(0.0, 0.0, 0.0, 1.0);
			gl_PointSize = 1.0;
			vPosition = gl_Vertex;
			vNormalAndMat = vec4(gl_Normal, float(dhMaterialId));
			vLightAndColor = vec4(gl_MultiTexCoord1.xy, gl_Color.ra);
		}
		""";

	private static final String FS = """
		#version 450
		in vec4 vPosition;
		in vec4 vNormalAndMat;
		in vec4 vLightAndColor;
		layout(location = 0) out vec4 o0;
		layout(location = 1) out vec4 o1;
		layout(location = 2) out vec4 o2;
		void main() {
			o0 = vPosition;
			o1 = vNormalAndMat;
			o2 = vLightAndColor;
		}
		""";

	@Test
	void dh340TwentyFourByteVerticesDecodePositionOffsetSignedWrapAndMicroOffsetsOnMetal() {
		boolean hadFormat16 = VertexLayoutRegistry.isRegistered(DistantPipelines.FORMAT);
		boolean hadFormat24 = VertexLayoutRegistry.isRegistered(DistantPipelines.FORMAT_24);
		DistantPipelines.register();
		try {
			VertexLayout layout = VertexLayoutRegistry.vertexLayoutFor(DistantPipelines.FORMAT_24);
			ProgramTranslation program = translate(layout);

			byte[] vertices = new byte[4 * DistantHorizonsRuntime.STRIDE_340];
			// (a) unsigned model vertex with offsetData = (0, 0, 0, 0)
			writeVertex(vertices, 0, 12, 34, 56, 0xFF804020, 3, 1, 5, 9, 0, 0, 0, 0, 0, 0, 0);
			// (b) signed negative vertex (-1, -5, -2) -> (65535, 65531, 65534) with offsetData = (128, 64, 192, 1)
			writeVertex(vertices, 1, -1, -5, -2, 0xFFFFFFFF, 7, 3, 12, 4, 0, 0, 0, 128, 64, 192, 1);
			// (c) vertex with (short) 65535 and offsetData.w == 0 stays +65535.0
			writeVertex(vertices, 2, 65535, 32768, 32767, 0xFFFFFFFF, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
			// (d) micro-offsets (+x, -z) + signed wrap + offsetData.w bit 1 (isFlatNearSide) stays out of gl_Vertex
			writeVertex(vertices, 3, -10, 20, -30, 0xFFFFFFFF, 4, 5, 15, 15, 1, 0, -1, 128, 0, 64, 3);

			try (HeadlessGpu gpu = new HeadlessGpu()) {
				long ctx = gpu.context();
				long enc = gpu.encoder();
				ShaderNative.Compiled library = ShaderNative.libraryNew(ctx, program.msl(), ShaderNative.MSL_3_1,
					ShaderNative.MATH_PACKS, true);
				if (!library.ok()) {
					throw new IllegalStateException("translation failed to compile: " + library.error() + "\n" + program.msl());
				}
				long vertexBuffer = 0;
				long pipeline = 0;
				long[] targets = new long[3];
				try {
					vertexBuffer = upload(ctx, vertices);
					pipeline = MetalBridge.pipelineNew(ctx, library.library(), program.vertexEntry(),
						library.library(), program.fragmentEntry(), descriptor(layout));
					for (int i = 0; i < targets.length; i++) {
						targets[i] = ShaderNative.textureNew(ctx, HeadlessGpu.RGBA32_FLOAT, ShaderNative.TYPE_2D, 1, 1, 1, 1,
							ShaderNative.USAGE_SHADER_READ | ShaderNative.USAGE_RENDER_TARGET, ShaderNative.STORAGE_PRIVATE);
					}

					float[][] v0 = drawVertex(gpu, enc, ctx, targets, pipeline, vertexBuffer, 0);
					assertEquals(12.0f, v0[0][0], 1e-5f, "v0 x\nmsl:\n" + program.msl());
					assertEquals(34.0f, v0[0][1], 1e-5f, "v0 y");
					assertEquals(56.0f, v0[0][2], 1e-5f, "v0 z");
					assertEquals(1.0f, v0[0][3], 1e-5f, "v0 w");
					assertEquals(3.0f, v0[1][3], 1e-5f, "v0 dhMaterialId");

					float[][] v1 = drawVertex(gpu, enc, ctx, targets, pipeline, vertexBuffer, 1);
					assertEquals(-0.5f, v1[0][0], 1e-5f, "v1 signed x with +128/256\nmsl:\n" + program.msl());
					assertEquals(-4.75f, v1[0][1], 1e-5f, "v1 signed y with +64/256");
					assertEquals(-1.25f, v1[0][2], 1e-5f, "v1 signed z with +192/256");
					assertEquals(7.0f, v1[1][3], 1e-5f, "v1 dhMaterialId");

					float[][] v2 = drawVertex(gpu, enc, ctx, targets, pipeline, vertexBuffer, 2);
					assertEquals(65535.0f, v2[0][0], 1e-5f, "v2 unsigned 65535 stays +65535 when offsetData.w == 0");
					assertEquals(32768.0f, v2[0][1], 1e-5f, "v2 unsigned 32768 stays +32768 when offsetData.w == 0");
					assertEquals(32767.0f, v2[0][2], 1e-5f, "v2 unsigned 32767 stays +32767");

					float[][] v3 = drawVertex(gpu, enc, ctx, targets, pipeline, vertexBuffer, 3);
					assertEquals(-9.49f, v3[0][0], 1e-4f, "v3 signed x + 128/256 + 0.01 micro-offset");
					assertEquals(20.0f, v3[0][1], 1e-4f, "v3 y unchanged by micro-offset or flat flag");
					assertEquals(-29.76f, v3[0][2], 1e-4f, "v3 signed z + 64/256 - 0.01 micro-offset");
				} finally {
					MetalBridge.release(library.library());
					MetalBridge.release(pipeline);
					for (long target : targets) {
						if (target != 0) {
							MetalBridge.release(target);
						}
					}
					MetalBridge.release(vertexBuffer);
				}
			}
		} finally {
			if (!hadFormat16) {
				VertexLayoutRegistry.unregister(DistantPipelines.FORMAT);
			}
			if (!hadFormat24) {
				VertexLayoutRegistry.unregister(DistantPipelines.FORMAT_24);
			}
		}
	}

	private static void writeVertex(byte[] dst, int index, int x, int y, int z, int argb, int material, int direction,
			int skyLight, int blockLight, int microX, int microY, int microZ,
			int offX, int offY, int offZ, int offFlags) {
		int base = index * DistantHorizonsRuntime.STRIDE_340;
		ByteBuffer b = ByteBuffer.wrap(dst, base, DistantHorizonsRuntime.STRIDE_340).order(ByteOrder.LITTLE_ENDIAN);
		b.putShort((short) x).putShort((short) y).putShort((short) z);
		int lights = (skyLight % 16) | ((blockLight % 16) << 4);
		int micro = (microX == 0 ? 0 : microX > 0 ? 1 : 3)
			| (microY == 0 ? 0 : microY > 0 ? 4 : 12)
			| (microZ == 0 ? 0 : microZ > 0 ? 16 : 48);
		b.putShort((short) (lights | (micro << 8)));
		b.put((byte) (argb >> 16)).put((byte) (argb >> 8)).put((byte) argb).put((byte) (argb >>> 24));
		b.put((byte) material).put((byte) direction).putShort((short) 0);
		b.put((byte) offX).put((byte) offY).put((byte) offZ).put((byte) offFlags);
		b.putInt(0); // uvNormal
	}

	private static ProgramTranslation translate(VertexLayout layout) {
		List<ColorTarget> outputs = IntStream.range(0, 3).mapToObj(i -> new ColorTarget(i, i, 4)).toList();
		ProgramRequest request = new ProgramRequest("dh-decode-24", ProgramRequest.Family.DISTANT_HORIZONS,
			List.of(stage(Stage.VERTEX, VS), stage(Stage.FRAGMENT, FS)), layout, outputs, List.of(), List.of(),
			List.of(), ProgramRequest.UniformSchema.none(), null, true);
		ProgramTranslation translation = Translator.translate(request);
		if (!translation.ok()) {
			throw new AssertionError("translation failed: " + translation.diagnostics());
		}
		return translation;
	}

	private static ProgramRequest.StageSource stage(Stage stage, String text) {
		return new ProgramRequest.StageSource(stage, text,
			IntStream.rangeClosed(1, text.split("\n", -1).length).mapToObj(i -> new SourceLine("test", i)).toList());
	}

	private static int[] descriptor(VertexLayout layout) {
		List<VertexAttribute> attrs = layout.attributes();
		int[] descriptor = new int[1 + 3 + 1 + attrs.size() * 4 + 1 + 3 * 9 + 2];
		int i = 0;
		descriptor[i++] = 1;
		descriptor[i++] = VERTEX_DATA;
		descriptor[i++] = DistantPipelines.FORMAT_24.getVertexSize();
		descriptor[i++] = 0;
		descriptor[i++] = attrs.size();
		for (int a = 0; a < attrs.size(); a++) {
			VertexAttribute attr = attrs.get(a);
			descriptor[i++] = a;
			descriptor[i++] = VERTEX_DATA;
			descriptor[i++] = attr.offset();
			descriptor[i++] = metalVertexFormat(attr.offset(), attr.format());
		}
		descriptor[i++] = 3;
		for (int t = 0; t < 3; t++) {
			descriptor[i++] = HeadlessGpu.RGBA32_FLOAT;
			descriptor[i++] = 15;
			descriptor[i++] = 0;
			descriptor[i++] = 1;
			descriptor[i++] = 0;
			descriptor[i++] = 0;
			descriptor[i++] = 1;
			descriptor[i++] = 0;
			descriptor[i++] = 0;
		}
		descriptor[i++] = 0;
		descriptor[i++] = 1; // MTLPrimitiveTopologyClassPoint
		return descriptor;
	}

	private static int metalVertexFormat(int offset, String metalName) {
		for (VertexFormatElement element : DistantPipelines.FORMAT_24.getElements()) {
			if (element.offset() == offset) {
				GpuFormat fmt = element.format();
				// If multiple attributes share an offset (e.g., LIGHTMAP and TEXCOORD2 at offset 6), they share R16_UINT.
				return MetalBridge.vertexFormat(fmt);
			}
		}
		throw new IllegalArgumentException("no element at offset " + offset + " (" + metalName + ")");
	}

	private static float[][] drawVertex(HeadlessGpu gpu, long enc, long ctx, long[] targets, long pipeline,
			long vertexBuffer, int vertex) {
		float[][] clears = new float[targets.length][];
		Arrays.fill(clears, MetalBridge.DONT_CARE);
		MetalBridge.renderBegin(enc, targets, clears, 0, false, 0, 1, 1);
		MetalBridge.renderPipeline(enc, pipeline, 0, false, false, 0, 0, 0);
		MetalBridge.vertexBuffer(enc, VERTEX_DATA, vertexBuffer, 0);
		MetalBridge.renderDraw(enc, 1, 1, vertex, 0);
		MetalBridge.endEncoders(enc);
		float[][] out = new float[targets.length][4];
		long readback = 0;
		try {
			readback = MetalBridge.newBuffer(ctx, 16);
			for (int t = 0; t < targets.length; t++) {
				MetalBridge.readTexture(enc, targets[t], 1, 1, 16, readback);
				MetalBridge.commitAndWait(enc);
				byte[] bytes = MemorySegment.ofAddress(MetalBridge.bufferContents(readback)).reinterpret(16)
					.toArray(ValueLayout.JAVA_BYTE);
				ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out[t]);
			}
		} finally {
			MetalBridge.release(readback);
		}
		return out;
	}

	private static long upload(long ctx, byte[] bytes) {
		long buffer = MetalBridge.newBuffer(ctx, bytes.length);
		MemorySegment.ofAddress(MetalBridge.bufferContents(buffer)).reinterpret(bytes.length)
			.copyFrom(MemorySegment.ofArray(bytes));
		return buffer;
	}
}
