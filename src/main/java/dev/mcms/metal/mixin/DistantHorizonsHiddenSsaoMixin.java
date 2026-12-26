// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.mixin;

import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.common.render.blaze.postProcessing.BlazeDhSsaoRenderer;
import dev.mcms.metal.distant.DistantHorizonsDriver;
import dev.mcms.shaders.runtime.distant.HiddenEffects;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Skips Distant Horizons' ambient occlusion while the pack draws DH's terrain and
 * overwrites it (ADR 0018, {@link HiddenEffects}). {@code require = 0}: without the hook DH draws the effect as before, and the picture is
 * the same. Distant Horizons 3.4.1 and 3.5.0 only ({@link McmsMetalMixinPlugin}).
 */
@Mixin(BlazeDhSsaoRenderer.class)
abstract class DistantHorizonsHiddenSsaoMixin {

	@Inject(method = "render", at = @At("HEAD"), cancellable = true, require = 0)
	private void mcmsMetal$skipHiddenSsao(DhApiRenderParam params, CallbackInfo ci) {
		if (DistantHorizonsDriver.skips(HiddenEffects.Effect.SSAO)) {
			ci.cancel();
		}
	}
}
