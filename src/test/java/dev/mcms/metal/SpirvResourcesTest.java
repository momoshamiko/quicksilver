// Quicksilver: original code, Apache-2.0.
package dev.mcms.metal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * An array of combined image samplers ({@code uniform sampler2D t[4]}) takes one texture and one sampler slot per element in
 * SPIRV-Cross's MSL, but this backend binds one texture and one sampler per uniform: the elements after the first would sit on
 * the slots of the next bindings, and the 16-sampler count would miss them. So a stage that declares one is refused with the
 * uniform's name (review of 0.3.1, finding 10). The modules are written word by word (SPIR-V specification, section 3), so the
 * test needs no shader compiler.
 */
final class SpirvResourcesTest {

	@BeforeAll
	static void noDiskCache() {
		// MetalPipeline's static setup looks for the game's folder when the disk cache is on
		System.setProperty("mcms.metal.mslCache", "false");
	}

	private static final int OP_NAME = 5, OP_TYPE_INT = 21, OP_TYPE_FLOAT = 22, OP_TYPE_VECTOR = 23, OP_TYPE_IMAGE = 25,
		OP_TYPE_SAMPLED_IMAGE = 27, OP_TYPE_ARRAY = 28, OP_TYPE_RUNTIME_ARRAY = 29, OP_TYPE_POINTER = 32, OP_CONSTANT = 43,
		OP_VARIABLE = 59, OP_LOAD = 61, OP_DECORATE = 71, OP_IMAGE_SAMPLE_IMPLICIT_LOD = 87;
	private static final int UNIFORM_CONSTANT = 0, DIM_2D = 1, DECORATION_BINDING = 33, DECORATION_DESCRIPTOR_SET = 34;

	/** Without an array: a sampled {@code tex} at binding 0. Otherwise also {@code textures} at binding 1, N long (0: runtime sized). */
	private static ByteBuffer module(int arrayLength) {
		List<Integer> w = new ArrayList<>();
		name(w, 5, "tex");
		op(w, OP_DECORATE, 5, DECORATION_DESCRIPTOR_SET, 0);
		op(w, OP_DECORATE, 5, DECORATION_BINDING, 0);
		if (arrayLength >= 0) {
			name(w, 10, "textures");
			op(w, OP_DECORATE, 10, DECORATION_DESCRIPTOR_SET, 0);
			op(w, OP_DECORATE, 10, DECORATION_BINDING, 1);
		}
		op(w, OP_TYPE_FLOAT, 1, 32);
		op(w, OP_TYPE_VECTOR, 13, 1, 4);
		op(w, OP_TYPE_IMAGE, 2, 1, DIM_2D, 0, 0, 0, 1, 0);
		op(w, OP_TYPE_SAMPLED_IMAGE, 3, 2);
		op(w, OP_TYPE_POINTER, 4, UNIFORM_CONSTANT, 3);
		if (arrayLength > 0) {
			op(w, OP_TYPE_INT, 6, 32, 0);
			op(w, OP_CONSTANT, 6, 7, arrayLength);
			op(w, OP_TYPE_ARRAY, 8, 3, 7);
		} else if (arrayLength == 0) {
			op(w, OP_TYPE_RUNTIME_ARRAY, 8, 3);
		}
		if (arrayLength >= 0) op(w, OP_TYPE_POINTER, 9, UNIFORM_CONSTANT, 8);
		op(w, OP_VARIABLE, 4, 5, UNIFORM_CONSTANT);
		if (arrayLength >= 0) op(w, OP_VARIABLE, 9, 10, UNIFORM_CONSTANT);
		// texture(tex, uv): the load and the sample make tex a sampled texture
		op(w, OP_LOAD, 3, 11, 5);
		op(w, OP_IMAGE_SAMPLE_IMPLICIT_LOD, 13, 12, 11, 14);
		ByteBuffer spv = ByteBuffer.allocate(4 * (5 + w.size())).order(ByteOrder.LITTLE_ENDIAN);
		spv.putInt(0x07230203).putInt(0x00010000).putInt(0).putInt(16).putInt(0);
		for (int word : w) spv.putInt(word);
		return spv.flip();
	}

	private static void op(List<Integer> w, int opcode, int... operands) {
		w.add((operands.length + 1) << 16 | opcode);
		for (int o : operands) w.add(o);
	}

	private static void name(List<Integer> w, int id, String name) {
		byte[] utf8 = name.getBytes(StandardCharsets.UTF_8);
		int[] words = new int[utf8.length / 4 + 1];  // nul-terminated, padded to a word
		for (int i = 0; i < utf8.length; i++) words[i / 4] |= (utf8[i] & 0xFF) << 8 * (i % 4);
		int[] operands = new int[words.length + 1];
		operands[0] = id;
		System.arraycopy(words, 0, operands, 1, words.length);
		op(w, OP_NAME, operands);
	}

	@Test
	void aStageWithoutSamplerArraysKeepsItsSlots() {
		assertArrayEquals(new int[] {0}, MetalPipeline.samplerSlots("test", "fragment", SpirvResources.read(module(-1)), 1));
	}

	@Test
	void anArrayOfSamplersIsRefusedByName() {
		SpirvResources resources = SpirvResources.read(module(4));
		IllegalStateException e = assertThrows(IllegalStateException.class,
			() -> MetalPipeline.samplerSlots("test", "fragment", resources, 2));
		assertTrue(e.getMessage().contains("textures"), e.getMessage());
	}

	@Test
	void aRuntimeSizedArrayOfSamplersIsRefused() {
		SpirvResources resources = SpirvResources.read(module(0));
		IllegalStateException e = assertThrows(IllegalStateException.class,
			() -> MetalPipeline.samplerSlots("test", "fragment", resources, 2));
		assertTrue(e.getMessage().contains("textures"), e.getMessage());
	}
}
