// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.mixin;

import com.seibel.distanthorizons.core.api.internal.ClientApi;
import dev.mcms.metal.distant.DistantHorizonsDriver;
import dev.mcms.shaders.runtime.distant.HiddenEffects;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Skips Distant Horizons' fade of the game's far chunks while the pack draws DH's terrain and overwrites the main colour the fade writes
 * (ADR 0018, {@link HiddenEffects}). DH's level renderer mixin calls the two methods; {@code renderFadeFromApi}, another mod's explicit call, is
 * left alone. {@code require = 0}: without a hook DH draws that fade as before, and the picture is the same. Distant Horizons 3.4.1 and 3.5.0 only
 * ({@link McmsMetalMixinPlugin}), so these are not in {@link DistantHorizonsClientApiMixin}.
 */
@Mixin(ClientApi.class)
abstract class DistantHorizonsHiddenFadeMixin {

	@Inject(method = "renderFadeOpaque", at = @At("HEAD"), cancellable = true, require = 0)
	private void mcmsMetal$skipHiddenOpaqueFade(CallbackInfo ci) {
		if (DistantHorizonsDriver.skips(HiddenEffects.Effect.VANILLA_FADE)) {
			ci.cancel();
		}
	}

	@Inject(method = "renderFadeTransparent", at = @At("HEAD"), cancellable = true, require = 0)
	private void mcmsMetal$skipHiddenTransparentFade(CallbackInfo ci) {
		if (DistantHorizonsDriver.skips(HiddenEffects.Effect.VANILLA_FADE)) {
			ci.cancel();
		}
	}
}
