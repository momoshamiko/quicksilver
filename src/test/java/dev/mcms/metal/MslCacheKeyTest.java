// Quicksilver: original code, Apache-2.0.
package dev.mcms.metal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import java.nio.ByteBuffer;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The MSL disk cache must never hand back a translation made with other sampler decisions. The sampler slots and SpirvResources'
 * reading of a module (sampled, fetched only, depth image) come from code outside MetalPipeline, whose class bytes alone salt the
 * key, so they are part of the key itself: a release that changes only that code must miss the old files (review of 0.3.1,
 * finding 3).
 */
final class MslCacheKeyTest {

	@BeforeAll
	static void noDiskCache() {
		// MetalPipeline's static setup looks for the game's folder when the disk cache is on
		System.setProperty("mcms.metal.mslCache", "false");
	}

	private static final int[] UNIFORMS = {0, 1, 2};

	private static String key(int[] samplerSlots, List<SpirvResources.Combined> combined) throws Exception {
		ByteBuffer spv = ByteBuffer.wrap(new byte[] {3, 2, 35, 7, 0, 0, 1, 0});
		return MetalPipeline.mslKey("salt", ShaderType.FRAGMENT, "main", spv, UNIFORMS.clone(), 3, samplerSlots, combined, false);
	}

	private static SpirvResources.Combined texture(int binding, boolean depth, boolean sampled) {
		return new SpirvResources.Combined(0, binding, depth, sampled, false, "t" + binding);
	}

	/** Equal inputs in new arrays and lists hit the same file (a key built from identities would never hit). */
	@Test
	void equalInputsGiveTheSameKey() throws Exception {
		assertEquals(key(new int[] {-1, 0, 1}, List.of(texture(1, false, true), texture(2, false, true))),
			key(new int[] {-1, 0, 1}, List.of(texture(1, false, true), texture(2, false, true))));
	}

	@Test
	void otherSamplerSlotsGiveAnotherKey() throws Exception {
		List<SpirvResources.Combined> two = List.of(texture(1, false, true), texture(2, false, true));
		assertNotEquals(key(new int[] {-1, 0, 1}, two), key(new int[] {-1, 1, 0}, two));
	}

	/**
	 * A texture the module only fetches from gets a constant sampler, and a depth image the comparison sampler: both leave its
	 * slot at -1, so the slots alone cannot tell the two translations apart.
	 */
	@Test
	void anotherSamplerDecisionAtTheSameSlotsGivesAnotherKey() throws Exception {
		int[] noSlots = {-1, -1, -1};
		assertNotEquals(key(noSlots, List.of(texture(1, false, false))), key(noSlots, List.of(texture(1, true, false))));
	}

	/** Only set 0 gets sampler slots; a texture in another set takes none and no constant sampler. */
	@Test
	void anotherDescriptorSetGivesAnotherKey() throws Exception {
		int[] noSlots = {-1, -1, -1};
		assertNotEquals(key(noSlots, List.of(new SpirvResources.Combined(0, 1, false, false, false, "tex"))),
			key(noSlots, List.of(new SpirvResources.Combined(1, 1, false, false, false, "tex"))));
	}
}
