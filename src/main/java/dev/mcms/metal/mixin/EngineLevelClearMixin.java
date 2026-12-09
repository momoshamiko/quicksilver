// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.mixin;

import dev.mcms.shaders.runtime.Engine;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.state.OptionsRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The engine's clear hook (plan.md E4, "Frame order"): in Minecraft 26.4 the separate frame-graph "clear" pass
 * ({@code lambda$render$0}) was folded into {@code lambda$addMainPass$0}'s main render pass clear, and
 * {@code optionsRenderState.improvedFog} splits sky rendering into an offscreen target blitted after solid terrain.
 *
 * <ul>
 * <li>At {@code LevelRenderer.render} HEAD, while the takeover serves the world ({@link Engine#useClassicTransparency()}),
 * {@code optionsRenderState.improvedFog} is cleared for this frame so sky draws into the main pass before opaque
 * terrain (the game re-extracts {@code OptionsRenderState} every frame).</li>
 * <li>At {@code lambda$addMainPass$0} HEAD, no render pass is open: {@link Engine#clearHook()} clears the pack's
 * targets and depth, runs {@code prepare} passes, primes targets and draws the horizon before the main pass opens.</li>
 * </ul>
 *
 * <p>Inert while no set is active: {@link Engine#clearHook()} and {@link Engine#useClassicTransparency()} return on
 * their state checks. An engine mixin ({@code McmsMetalMixinPlugin}).
 */
@Mixin(LevelRenderer.class)
abstract class EngineLevelClearMixin {

	@Shadow
	@Final
	private OptionsRenderState optionsRenderState;

	@Shadow
	private boolean shouldRenderSky() {
		throw new AssertionError();
	}

	@Inject(method = "render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Z)V",
		at = @At("HEAD"))
	private void mcms$disableImprovedFogWhileActive(CallbackInfo ci) {
		if (Engine.get().useClassicTransparency()) {
			this.optionsRenderState.improvedFog = false;
		}
	}

	@Inject(method = "lambda$addMainPass$0", at = @At("HEAD"))
	private void mcms$engineClear(CallbackInfo ci) {
		Engine.get().clearHook(!this.optionsRenderState.improvedFog && this.shouldRenderSky());
	}
}
