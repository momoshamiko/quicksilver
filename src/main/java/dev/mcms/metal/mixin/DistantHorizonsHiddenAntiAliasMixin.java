// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.mixin;

import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.common.render.blaze.postProcessing.BlazeDhTaaRenderer;
import com.seibel.distanthorizons.common.render.blaze.wrappers.texture.BlazeTextureWrapper;
import com.seibel.distanthorizons.coreapi.util.ColorUtil;
import dev.mcms.metal.distant.DistantHorizonsDriver;
import dev.mcms.shaders.runtime.Engine;
import dev.mcms.shaders.runtime.distant.HiddenEffects;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Skips Distant Horizons' anti-aliasing (and the sharpening it ends with) while the pack draws DH's terrain and overwrites it (ADR 0018,
 * {@link HiddenEffects}). DH blends each frame with the picture it kept from the last one, so the first frame that runs again clears both of
 * its history textures to DH's transparent colour. The skip and the clear are one handler: with {@code require = 0} neither can be there
 * without the other. {@code clearColor} does nothing for a texture DH has not made yet. Distant Horizons 3.4.1 and 3.5.0 only
 * ({@link McmsMetalMixinPlugin}).
 */
@Mixin(BlazeDhTaaRenderer.class)
abstract class DistantHorizonsHiddenAntiAliasMixin {

	@Shadow
	@Final
	private BlazeTextureWrapper colorTextureA;
	@Shadow
	@Final
	private BlazeTextureWrapper colorTextureB;

	@Unique
	private void mcmsMetal$clearHistory() {
		this.colorTextureA.clearColor(ColorUtil.INVISIBLE);
		this.colorTextureB.clearColor(ColorUtil.INVISIBLE);
	}

	@Inject(method = "render", at = @At("HEAD"), cancellable = true, require = 0)
	private void mcmsMetal$skipHiddenAntiAlias(DhApiRenderParam params, CallbackInfo ci) {
		if (DistantHorizonsDriver.skips(HiddenEffects.Effect.ANTI_ALIAS)) {
			ci.cancel();
		} else {
			Engine.get().distantEffects().beforeAntiAlias(this::mcmsMetal$clearHistory);
		}
	}
}
