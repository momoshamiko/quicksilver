// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.gbuffers;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import dev.mcms.metal.BackendPassHarness;
import dev.mcms.metal.MetalBridge;
import dev.mcms.shaders.metal.HeadlessGpu;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link EngineRedirector}'s per-pass {@code applyCameraEffects} and {@code reversedDepth} flags across every
 * recognized pass label and window (ADR 0012): world-camera passes enable camera effects; HUD, hand, shadow, and
 * Distant Horizons passes disable them.
 */
@Tag("gpu")
final class EngineRedirectorCameraEffectsTest {

	private static final int W = 32, H = 32;
	private static final long MAIN_DEPTH = 9, DISTANT_DEPTH = 17, SHADOW_DEPTH = 21, OVERLAY_DEPTH = 29;
	private static final long[] COLOURS = {31, 32};

	private static final EngineRedirector.PhaseColours ALL_PHASES = (phase, group) -> group == 0 ? COLOURS : null;

	private static final EngineRedirector.ShadowColours SHADOW = new EngineRedirector.ShadowColours() {
		@Override
		public long[] colours(long[] out) {
			return new long[0];
		}

		@Override
		public long depth() {
			return SHADOW_DEPTH;
		}

		@Override
		public int resolution() {
			return 1024;
		}

		@Override
		public float @Nullable [][] takeClears() {
			return null;
		}
	};

	@Test
	void everyPassLabelAndWindowSetsTheDocumentedCameraEffectsAndDepthFlags() {
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			long ctx = gpu.context();
			CommandEncoderBackend encoder = (CommandEncoderBackend) BackendPassHarness.newEncoder(ctx);
			GbufferDelegate delegate = new GbufferDelegate(GbufferPlans.forTest(Map.of()), null);
			EngineRedirector redirector = new EngineRedirector(ALL_PHASES, MAIN_DEPTH, DISTANT_DEPTH, W, H, SHADOW, delegate);
			GbufferDelegate.install(delegate);
			try {
				// World passes with engine depth: applyCameraEffects=true, reversedDepth=false.
				for (String label : new String[] { "Sky", "Solid", "Main" }) {
					delegate.applyCameraEffects(false);
					delegate.reversedDepth(true);
					assertRedirected(redirector, encoder, ctx, label);
					assertTrue(delegate.applyCameraEffects(), label + " must apply camera effects");
					assertFalse(delegate.reversedDepth(), label + " uses engine depth");
				}

				// "See through features" (no depth attachment): applyCameraEffects=true, reversedDepth=false.
				delegate.applyCameraEffects(false);
				delegate.reversedDepth(true);
				assertRedirected(redirector, encoder, ctx, "See through features");
				assertTrue(delegate.applyCameraEffects(), "See through features must apply camera effects");
				assertFalse(delegate.reversedDepth(), "See through features has no reversed depth");

				// "Always on top features" (world-camera gizmos with own reversed depth): applyCameraEffects=true, reversedDepth=true.
				for (long overlay : new long[] { 0L, OVERLAY_DEPTH }) {
					redirector.overlayDepth(overlay);
					delegate.applyCameraEffects(false);
					delegate.reversedDepth(false);
					assertRedirected(redirector, encoder, ctx, "Always on top features");
					assertTrue(delegate.applyCameraEffects(), "Always on top features must apply camera effects (overlay=" + overlay + ")");
					assertTrue(delegate.reversedDepth(), "Always on top features keeps reversed depth (overlay=" + overlay + ")");
				}

				// 3D HUD passes ("Screen effects", "3d crosshair"): applyCameraEffects=false, reversedDepth=true.
				for (String label : new String[] { "Screen effects", "3d crosshair" }) {
					delegate.applyCameraEffects(true);
					delegate.reversedDepth(false);
					assertRedirected(redirector, encoder, ctx, label);
					assertFalse(delegate.applyCameraEffects(), label + " must not apply camera effects");
					assertTrue(delegate.reversedDepth(), label + " keeps reversed depth");
				}

				// PassKind.HAND window: applyCameraEffects=false, reversedDepth=false.
				delegate.applyCameraEffects(true);
				delegate.reversedDepth(true);
				delegate.passKind(PassKind.HAND, () -> assertRedirected(redirector, encoder, ctx, "Hand"));
				assertFalse(delegate.applyCameraEffects(), "HAND pass must not apply camera effects");
				assertFalse(delegate.reversedDepth(), "HAND pass uses engine depth");

				// PassKind.SHADOW window (through redirect and direct shadowRedirect()): applyCameraEffects=false, reversedDepth=false.
				delegate.applyCameraEffects(true);
				delegate.reversedDepth(true);
				delegate.passKind(PassKind.SHADOW, () -> assertRedirected(redirector, encoder, ctx, "Shadow"));
				assertFalse(delegate.applyCameraEffects(), "SHADOW pass must not apply camera effects");
				assertFalse(delegate.reversedDepth(), "SHADOW pass uses engine depth");

				delegate.applyCameraEffects(true);
				delegate.reversedDepth(true);
				assertNotNull(redirector.shadowRedirect());
				assertFalse(delegate.applyCameraEffects(), "direct shadowRedirect() must disable camera effects");
				assertFalse(delegate.reversedDepth(), "direct shadowRedirect() must disable reversed depth");

				// Distant Horizons pass (through redirect and direct distantRedirect(), opaque + transparent): applyCameraEffects=false.
				for (boolean transparent : new boolean[] { false, true }) {
					redirector.distantPass(transparent);
					delegate.applyCameraEffects(true);
					delegate.reversedDepth(true);
					assertRedirected(redirector, encoder, ctx, EngineRedirector.DISTANT_TERRAIN_PASS);
					assertFalse(delegate.applyCameraEffects(),
						"DH pass (transparent=" + transparent + ") must not apply camera effects");
					assertFalse(delegate.reversedDepth(),
						"DH pass (transparent=" + transparent + ") uses engine DH depth");

					delegate.applyCameraEffects(true);
					delegate.reversedDepth(true);
					assertNotNull(redirector.distantRedirect());
					assertFalse(delegate.applyCameraEffects(),
						"direct distantRedirect() (transparent=" + transparent + ") must disable camera effects");
					assertFalse(delegate.reversedDepth(),
						"direct distantRedirect() (transparent=" + transparent + ") must disable reversed depth");
				}
			} finally {
				GbufferDelegate.install(null);
				delegate.close();
			}
		}
	}

	private static void assertRedirected(EngineRedirector redirector, CommandEncoderBackend encoder, long ctx, String label) {
		RenderPassDescriptor descriptor = BackendPassHarness.passDescriptor(encoder, ctx, label, W, H);
		long viewHandle = MetalBridge.viewHandle(descriptor.colorAttachments().get(0).textureView());
		redirector.mainColour(viewHandle);
		assertNotNull(redirector.redirect(descriptor), "expected redirect for pass " + label);
	}
}
