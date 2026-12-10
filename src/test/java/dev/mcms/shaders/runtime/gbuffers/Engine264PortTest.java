// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.gbuffers;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.mcms.metal.MetalHooks;
import dev.mcms.shaders.pack.DimensionPrograms;
import dev.mcms.shaders.pack.TargetUnion;
import dev.mcms.shaders.runtime.DimensionSet;
import dev.mcms.shaders.runtime.EngineFrame;
import dev.mcms.shaders.runtime.Targets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

/**
 * Targeted unit tests for the Minecraft 26.4 engine adaptations (ADR 0013):
 * <ul>
 * <li>{@link EngineRedirector} reading {@link RenderPassDescriptor#layout()} and {@link RenderPassDescriptor#attachments()},
 * plus the {@code skyInMain} phase switch when {@code LevelRenderer.lambda$addMainPass$0} renders the sky before
 * {@code executeSolid}.</li>
 * <li>{@link GbufferPlans#copyDefines} narrowing {@code OIT_TRANSMITTANCE_TARGET_COUNT} for integer attachments and
 * {@link GbufferPlans#subpassFor} carrying colour + optional depth attachment formats on {@link RenderPassLayout.Subpass}.</li>
 * <li>{@link EngineFrame#opaqueHook(long, Object, Targets)} performing sky-to-opaque copies and splitting the open pass
 * onto opaque attachments.</li>
 * <li>Dynamic MC 26.4 pipeline discovery ({@code sky_disc}, {@code terrain_solid}, {@code clouds_flat}, etc.).</li>
 * </ul>
 */
class Engine264PortTest {

	@Test
	void copyDefinesNarrowsOitTransmittanceTargetCountBeforeIntegerAttachment() {
		RenderPipeline oit = RenderPipeline.builder()
			.withLocation(Identifier.fromNamespaceAndPath("minecraft", "pipeline/oit_transmittance_test"))
			.withVertexShader(Identifier.fromNamespaceAndPath("minecraft", "core/position_color"))
			.withFragmentShader(Identifier.fromNamespaceAndPath("minecraft", "core/position_color"))
			.withDepthStencilState(DepthStencilState.DEFAULT)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.withColorTargetState(ColorTargetState.DEFAULT)
			.withShaderDefine("OIT_TRANSMITTANCE")
			.withShaderDefine("OIT_TRANSMITTANCE_TARGET_COUNT", 2)
			.build();

		ShaderDefines narrowed = GbufferPlans.copyDefines(oit,
			new GpuFormat[] {GpuFormat.RGBA8_UNORM, GpuFormat.RGBA32_UINT});
		assertEquals("1", narrowed.values().get("OIT_TRANSMITTANCE_TARGET_COUNT"),
			"integer attachment at slot 1 narrows OIT_TRANSMITTANCE_TARGET_COUNT from 2 to 1");

		ShaderDefines unchanged = GbufferPlans.copyDefines(oit,
			new GpuFormat[] {GpuFormat.RGBA8_UNORM, GpuFormat.RGBA16_FLOAT, GpuFormat.RGBA32_UINT});
		assertEquals("2", unchanged.values().get("OIT_TRANSMITTANCE_TARGET_COUNT"),
			"integer attachment at slot 2 is at or above count 2 so defines stay unchanged");
	}

	@Test
	void subpassForCarriesColorFormatsAndOptionalDepth() {
		GpuFormat[] formats = {GpuFormat.RGBA8_UNORM, GpuFormat.RGBA16_FLOAT};
		RenderPassLayout.Subpass withDepth = GbufferPlans.subpassFor("test", formats, true);
		assertEquals(2, withDepth.colorAttachments().size());
		assertEquals(GpuFormat.RGBA8_UNORM, withDepth.renderPassLayout().attachmentFormats().get(withDepth.colorAttachments().getByte(0)));
		assertEquals(GpuFormat.RGBA16_FLOAT, withDepth.renderPassLayout().attachmentFormats().get(withDepth.colorAttachments().getByte(1)));
		assertTrue(withDepth.depthStencilAttachment() != RenderPassLayout.ATTACHMENT_UNUSED);
		assertEquals(GpuFormat.D32_FLOAT, withDepth.renderPassLayout().attachmentFormats().get(withDepth.depthStencilAttachment()));

		RenderPassLayout.Subpass withoutDepth = GbufferPlans.subpassFor("test", formats, false);
		assertEquals(2, withoutDepth.colorAttachments().size());
		assertEquals(RenderPassLayout.ATTACHMENT_UNUSED, withoutDepth.depthStencilAttachment());

		GpuFormat[] six = {
			GpuFormat.RGBA8_UNORM, GpuFormat.RGBA16_FLOAT, GpuFormat.RGBA8_UNORM,
			GpuFormat.RGBA16_FLOAT, GpuFormat.RGBA8_UNORM, GpuFormat.RGBA16_FLOAT
		};
		RenderPassLayout.Subpass wide = GbufferPlans.subpassFor("wide", six, true);
		assertEquals(RenderPassLayout.MAX_COLOR_ATTACHMENTS, wide.colorAttachments().size(),
			"RenderPassLayout clamps to MAX_COLOR_ATTACHMENTS while MetalBridge.withExtraColorFormats carries all 6");
		assertTrue(wide.depthStencilAttachment() != RenderPassLayout.ATTACHMENT_UNUSED);
	}

	@Test
	void redirectorDepthOnlyLayoutNeverMatchesMainColour() {
		GbufferDelegate delegate = new GbufferDelegate(GbufferPlans.forTest(Map.of()), null);
		GbufferDelegate.install(delegate);
		try {
			EngineRedirector redirector = new EngineRedirector(
				(phase, group) -> new long[] {100L + phase.ordinal()}, 99L, 0L, 64, 64, null, delegate);
			redirector.mainColour(0L);
			// DEPTH_ONLY has zero color attachments in subpass 0: must never be redirected as main colour.
			RenderPassDescriptor depthOnly = new RenderPassDescriptor(() -> "Solid", RenderPassLayouts.DEPTH_ONLY, List.of(), null);
			assertNull(redirector.redirect(depthOnly), "DEPTH_ONLY layout has no color attachment so must not redirect");
		} finally {
			GbufferDelegate.install(null);
			delegate.close();
		}
	}

	@Test
	void redirectorSkyInMainOpensSolidInSkyPhaseFallsBackToOpaqueAndClearsOneShotFlag() {
		long[] skyColours = {201L, 202L};
		long[] opaqueColours = {301L, 302L};
		boolean[] skyHasTargets = {true};
		EngineRedirector.PhaseColours phaseColours = (phase, group) -> switch (phase) {
			case SKY -> skyHasTargets[0] ? skyColours : null;
			case OPAQUE -> opaqueColours;
			default -> null;
		};
		GpuTextureView mainView = stubView(1001L);
		GpuTextureView otherView = stubView(2002L);
		GpuTextureView depthView = stubView(3003L);
		RenderPassDescriptor solidMain = passDescriptor("Solid", mainView, depthView);
		RenderPassDescriptor solidOther = passDescriptor("Solid", otherView, depthView);
		RenderPassDescriptor mainPass = passDescriptor("Main", mainView, depthView);

		GbufferDelegate delegate = new GbufferDelegate(GbufferPlans.forTest(Map.of()), null);
		GbufferDelegate.install(delegate);
		try {
			EngineRedirector redirector = new EngineRedirector(phaseColours, 99L, 0L, 64, 64, null, delegate,
				view -> ((StubView) view).handle);
			redirector.mainColour(1001L);

			// Non-main attachment must not redirect and must not consume skyInMain.
			redirector.skyInMain(true);
			assertNull(redirector.redirect(solidOther), "non-main attachment must not redirect");

			// Armed skyInMain with SKY targets opens "Solid" on SKY and consumes the one-shot flag.
			MetalHooks.Redirect first = redirector.redirect(solidMain);
			assertNotNull(first);
			assertArrayEquals(skyColours, first.colors(), "skyInMain must open Solid with SKY phase colours");
			assertEquals(GbufferPhase.SKY, delegate.phase(), "delegate phase must be SKY");
			assertTrue(delegate.applyCameraEffects());
			assertFalse(delegate.reversedDepth());

			// Next "Solid" without re-arming opens in OPAQUE (one-shot flag was cleared).
			MetalHooks.Redirect second = redirector.redirect(solidMain);
			assertNotNull(second);
			assertArrayEquals(opaqueColours, second.colors(), "cleared skyInMain must open Solid with OPAQUE colours");
			assertEquals(GbufferPhase.OPAQUE, delegate.phase(), "delegate phase must be OPAQUE");

			// Armed skyInMain when SKY has no targets falls back to OPAQUE and still consumes the flag.
			skyHasTargets[0] = false;
			redirector.skyInMain(true);
			MetalHooks.Redirect fallback = redirector.redirect(mainPass);
			assertNotNull(fallback);
			assertArrayEquals(opaqueColours, fallback.colors(), "null SKY colours must fall back to OPAQUE");
			assertEquals(GbufferPhase.OPAQUE, delegate.phase(), "delegate phase must fall back to OPAQUE");

			// Even once SKY has targets again, the one-shot flag stayed cleared by the fallback call.
			skyHasTargets[0] = true;
			MetalHooks.Redirect afterFallback = redirector.redirect(solidMain);
			assertNotNull(afterFallback);
			assertArrayEquals(opaqueColours, afterFallback.colors(), "fallback must have consumed one-shot skyInMain");
			assertEquals(GbufferPhase.OPAQUE, delegate.phase());
		} finally {
			GbufferDelegate.install(null);
			delegate.close();
		}
	}

	private static RenderPassDescriptor passDescriptor(String label, GpuTextureView color, GpuTextureView depth) {
		return new RenderPassDescriptor(() -> label, RenderPassLayouts.COLOR_DEPTH, List.of(
			new RenderPassDescriptor.Attachment(color, true, true, null),
			new RenderPassDescriptor.Attachment(depth, true, true, null)), null);
	}

	private static final class StubView implements GpuTextureView {
		final long handle;
		StubView(long handle) { this.handle = handle; }
		@Override public GpuTexture texture() { return null; }
		@Override public int baseMipLevel() { return 0; }
		@Override public int mipLevels() { return 1; }
		@Override public int getWidth(int mip) { return 64; }
		@Override public int getHeight(int mip) { return 64; }
		@Override public void close() {}
		@Override public boolean isClosed() { return false; }
	}

	private static GpuTextureView stubView(long handle) {
		return new StubView(handle);
	}

	@Test
	void opaqueHookInPassCopiesSwitchesPhaseAndSplitsToOpaqueAttachments() {
		List<String> events = new ArrayList<>();
		EngineFrame.HookOps recorder = new EngineFrame.HookOps() {
			@Override public void targetClears(long enc, Targets targets) { events.add("targetClears"); }
			@Override public void depthClears(long enc, Targets targets) { events.add("depthClears"); }
			@Override public void depthCopy(long enc, Targets targets, int toIndex) { events.add("depthCopy:" + toIndex); }
			@Override public void loadCopy(long enc, Targets targets, int target) { events.add("load:" + target); }
			@Override public void carryCopy(long enc, Targets targets, int target) { events.add("carry:" + target); }
			@Override public void split(Object encoder, long[] colors, long depth, int width, int height) {
				events.add("split:" + colors.length + ":" + width + "x" + height);
			}
			@Override public void flip(Targets targets, int target) { events.add("flip:" + target); }
			@Override public void worldCopy(long enc, Object encoder, Targets targets, EngineFrame.Main main) {}
			@Override public void showColortex0(long enc, Object encoder, Targets targets, EngineFrame.Main main) {}
			@Override public void setup(long enc, Targets targets, EngineFrame.PassBlocks blocks, int setupIndex) {}
			@Override public void begin(long enc, Targets targets, EngineFrame.PassBlocks blocks, int planIndex) {}
			@Override public void clearImages(long enc, Targets targets) {}
			@Override public void runPass(long enc, Object encoder, Targets targets, EngineFrame.Main main,
					EngineFrame.PassBlocks blocks, int planIndex) {}
			@Override public void endFrame(long enc) {}
		};
		DimensionPrograms empty = new DimensionPrograms("test", Optional.empty(), Optional.of(""), "", List.of(), List.of());
		DimensionSet set = new DimensionSet(empty, List.of(), 0, 0, 0, 0, 0L, 0L, List.of());
		Targets.Textures fakeTextures = new Targets.Textures() {
			long next;
			@Override public long create(int format, int width, int height, int mips) { return ++this.next; }
			@Override public void release(long handle) {}
		};
		TargetUnion union = new TargetUnion(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), List.of());
		Targets targets = new Targets(union, Map.of(), Set.of(0, 1), false, false, 128, 64, fakeTextures, null);
		assertTrue(targets.create());
		List<GbufferPhase> phases = new ArrayList<>();
		EngineFrame.Gbuffers gbuffers = new EngineFrame.Gbuffers(
			new int[] {0}, new int[] {0, 1}, new int[] {0}, true, phases::add, recorder,
			new int[] {1}, new int[] {0}, new int[0]);
		try (EngineFrame frame = new EngineFrame(set, targets, null, 0L, 0L, 0L, (b, o) -> {}, Map.of(), Map.of(), gbuffers)) {
			frame.opaqueHook(0L, new Object(), targets);
		}
		assertEquals(List.of(GbufferPhase.OPAQUE), phases, "in-pass opaqueHook must switch delegate phase to OPAQUE");
		assertEquals(List.of("carry:0", "load:1", "split:2:128x64"), events,
			"in-pass opaqueHook must carry sky outputs, load opaque feedback, then split onto opaque attachments");
	}

	@Test
	void opaqueHookInPassRunsDistantTerrainBeforeSwitchingPhaseAndSplitting() {
		List<String> events = new ArrayList<>();
		EngineFrame.HookOps recorder = new EngineFrame.HookOps() {
			@Override public void targetClears(long enc, Targets targets) { events.add("targetClears"); }
			@Override public void depthClears(long enc, Targets targets) { events.add("depthClears"); }
			@Override public void depthCopy(long enc, Targets targets, int toIndex) { events.add("depthCopy:" + toIndex); }
			@Override public void loadCopy(long enc, Targets targets, int target) { events.add("load:" + target); }
			@Override public void carryCopy(long enc, Targets targets, int target) { events.add("carry:" + target); }
			@Override public void split(Object encoder, long[] colors, long depth, int width, int height) {
				events.add("split:" + colors.length + ":" + width + "x" + height);
			}
			@Override public void flip(Targets targets, int target) { events.add("flip:" + target); }
			@Override public void worldCopy(long enc, Object encoder, Targets targets, EngineFrame.Main main) {}
			@Override public void showColortex0(long enc, Object encoder, Targets targets, EngineFrame.Main main) {}
			@Override public void setup(long enc, Targets targets, EngineFrame.PassBlocks blocks, int setupIndex) {}
			@Override public void begin(long enc, Targets targets, EngineFrame.PassBlocks blocks, int planIndex) {}
			@Override public void clearImages(long enc, Targets targets) {}
			@Override public void runPass(long enc, Object encoder, Targets targets, EngineFrame.Main main,
					EngineFrame.PassBlocks blocks, int planIndex) {}
			@Override public void endFrame(long enc) {}
		};
		DimensionPrograms empty = new DimensionPrograms("test", Optional.empty(), Optional.of(""), "", List.of(), List.of());
		DimensionSet set = new DimensionSet(empty, List.of(), 0, 0, 0, 0, 0L, 0L, List.of());
		Targets.Textures fakeTextures = new Targets.Textures() {
			long next;
			@Override public long create(int format, int width, int height, int mips) { return ++this.next; }
			@Override public void release(long handle) {}
		};
		TargetUnion union = new TargetUnion(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), List.of());
		Targets targets = new Targets(union, Map.of(), Set.of(0, 1), false, false, 128, 64, fakeTextures, null);
		assertTrue(targets.create());
		EngineFrame.Gbuffers gbuffers = new EngineFrame.Gbuffers(
			new int[] {0}, new int[] {0, 1}, new int[] {0}, true, p -> events.add("phase:" + p), recorder,
			new int[] {1}, new int[] {0}, new int[0]);
		try (EngineFrame frame = new EngineFrame(set, targets, null, 0L, 0L, 0L, (b, o) -> {}, Map.of(), Map.of(), gbuffers)) {
			frame.opaqueHook(0L, new Object(), targets, () -> events.add("distantOpaque"));
		}
		assertEquals(List.of("carry:0", "load:1", "distantOpaque", "phase:OPAQUE", "split:2:128x64"), events,
			"in-pass opaqueHook must run DH opaque terrain after sky copies and before switching to OPAQUE and splitting");
	}

	@Test
	void gamePipelinesIncludesMc264DynamicSkyTerrainCloudsAndItems() {
		Set<String> names = GbufferFixtures.gamePipelines().stream()
			.map(p -> p.getLocation().toString())
			.collect(Collectors.toSet());
		assertTrue(names.contains(Horizon.PIPELINE), "must contain MC 26.4 sky_disc pipeline: " + Horizon.PIPELINE);
		assertTrue(names.contains("minecraft:pipeline/terrain_solid"));
		assertTrue(names.contains("minecraft:pipeline/terrain_cutout"));
		assertTrue(names.contains("minecraft:pipeline/terrain_translucent"));
		assertTrue(names.contains("minecraft:pipeline/clouds"));
		assertTrue(names.contains("minecraft:pipeline/clouds_flat"));
		assertTrue(names.contains("minecraft:pipeline/item_cutout"));
		assertTrue(names.contains("minecraft:pipeline/entity_cutout"));
		assertTrue(names.contains("minecraft:pipeline/particles_weather"));
		assertTrue(names.contains("minecraft:pipeline/beacon_beam__opaque"));
		assertTrue(names.contains("minecraft:pipeline/beacon_beam__translucent"));
		assertTrue(names.contains("minecraft:pipeline/additive_visual_effect__quads"));
		assertTrue(names.contains("minecraft:pipeline/additive_visual_effect__triangles"));
		assertEquals("beacon_beam_opaque", GbufferMapping.locationOf("pipeline/beacon_beam__opaque"));
		assertEquals("additive_visual_effect_quads", GbufferMapping.locationOf("pipeline/additive_visual_effect__quads"));
		assertNotNull(GbufferFixtures.gamePipeline(Horizon.PIPELINE));
	}
}
