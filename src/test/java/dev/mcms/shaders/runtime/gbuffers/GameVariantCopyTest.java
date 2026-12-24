// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.gbuffers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import java.lang.ref.WeakReference;
import java.util.Optional;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

/**
 * The state of a game-variant copy (GbufferPlans.copyWithTargets): attachment 0 keeps the game's blend and write mask,
 * every other attachment is masked (no blend, no write), so a pass that binds the group's targets keeps their contents
 * there. The copy's colour target states are what Metal compiles, so the check is on the state the copy carries. And the
 * copy a later build asks for is the earlier build's object (GbufferPlans.sharedCopy), because the game's pipeline cache
 * keys its compiled pipelines by object.
 */
class GameVariantCopyTest {

	private static RenderPipeline game(ColorTargetState target) {
		return game("copy_test_game", target);
	}

	private static RenderPipeline game(String name, ColorTargetState target) {
		return RenderPipeline.builder()
			.withLocation(Identifier.fromNamespaceAndPath("minecraft", "pipeline/" + name))
			.withVertexShader(Identifier.fromNamespaceAndPath("minecraft", "core/position_color"))
			.withFragmentShader(Identifier.fromNamespaceAndPath("minecraft", "core/position_color"))
			.withDepthStencilState(DepthStencilState.DEFAULT)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.withColorTargetState(target)
			.build();
	}

	@Test
	void maskedAttachmentsAreNotWrittenAndTheGameBlendStaysOnAttachmentZero() {
		GpuFormat[] formats = new GpuFormat[] {GpuFormat.RGBA8_UNORM, GpuFormat.RGBA16_FLOAT, GpuFormat.RGBA8_UNORM};
		RenderPipeline copy = GbufferPlans.copyWithTargets(
			game(new ColorTargetState(Optional.of(BlendFunction.TRANSLUCENT), -1)),
			formats, "/qs_test");
		ColorTargetState[] targets = copy.getColorTargetStates().toArray(new ColorTargetState[0]);
		assertEquals(3, targets.length, "one target per attachment of the group");
		assertTrue(targets[0].blendFunction().isPresent(), "attachment 0 keeps the game's blend");
		assertEquals(-1, targets[0].writeMask(), "attachment 0 keeps the game's write mask");
		for (int k = 1; k < targets.length; k++) {
			assertFalse(targets[k].blendFunction().isPresent(), "attachment " + k + " has no blend");
			assertEquals(0, targets[k].writeMask(), "attachment " + k + " is masked: no write");
		}
		var subpass = GbufferPlans.subpassFor("/qs_test", formats, true);
		assertEquals(GpuFormat.RGBA8_UNORM, subpass.renderPassLayout().attachmentFormats().get(0));
		assertEquals(GpuFormat.RGBA16_FLOAT, subpass.renderPassLayout().attachmentFormats().get(1),
			"each masked attachment keeps its group's format on the subpass");
	}

	@Test
	void aLaterBuildsEqualRequestGetsTheSameCopyObject() {
		RenderPipeline game = game(ColorTargetState.DEFAULT);
		GpuFormat[] formats = {GpuFormat.RGBA8_UNORM, GpuFormat.RGBA16_FLOAT};
		RenderPipeline first = GbufferPlans.sharedCopy(game, formats, "/qs_shared");
		RenderPipeline again = GbufferPlans.sharedCopy(game, formats.clone(), "/qs_shared");
		assertSame(first, again, "a new object would add one more compiled pipeline to the game's cache at each pack switch");
		RenderPipeline sameName = game(ColorTargetState.DEFAULT);
		assertNotSame(first, GbufferPlans.sharedCopy(sameName, formats, "/qs_shared"),
			"another game pipeline object with the same name gets its own copy");
		assertSame(first, GbufferPlans.sharedCopy(game, formats, "/qs_shared"), "and does not take the first one's place");
	}

	@Test
	void aCopyLivesNoLongerThanItsGamePipeline() throws InterruptedException {
		// A mod can make pipelines for as long as the game runs (ADR 0017): the session must not hold on to each one.
		GpuFormat[] formats = {GpuFormat.RGBA8_UNORM, GpuFormat.RGBA16_FLOAT};
		RenderPipeline game = game("copy_test_short_lived", ColorTargetState.DEFAULT);
		WeakReference<RenderPipeline> gameGone = new WeakReference<>(game);
		WeakReference<RenderPipeline> copyGone = new WeakReference<>(GbufferPlans.sharedCopy(game, formats, "/qs_weak"));
		game = null;
		for (int i = 0; i < 100 && (gameGone.get() != null || copyGone.get() != null); i++) {
			System.gc();
			GbufferPlans.sharedCopy(game(ColorTargetState.DEFAULT), formats, "/qs_weak");  // a weak map lets go at its next use
			Thread.sleep(10);
		}
		assertNull(gameGone.get(), "the game pipeline is let go");
		assertNull(copyGone.get(), "and its copy with it");
	}
}
