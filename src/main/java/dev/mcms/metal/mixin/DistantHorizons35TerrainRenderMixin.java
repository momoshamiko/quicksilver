// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.mixin;

import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.common.render.blaze.BlazeDhTerrainRenderer;
import dev.mcms.metal.distant.DistantHorizonsDriver;
import dev.mcms.shaders.runtime.Engine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Distant Horizons 3.5.0's own terrain draw while a pack draws DH (ADR 0019). It has no vertex buffer that a {@code dh_} program could read, and
 * {@code PackTerrainRenderer} takes its place as soon as DH has made the switch ({@code DistantDefinitionSwitch}). Until then this
 * skips the draw and gives the engine the frame's projection, as the other renderer does. Without a pack DH draws as always. Gated to DH 3.5.0
 * by {@link McmsMetalMixinPlugin}.
 */
@Mixin(BlazeDhTerrainRenderer.class)
abstract class DistantHorizons35TerrainRenderMixin {

	@Inject(method = "render", at = @At("HEAD"), cancellable = true)
	private void mcmsMetal$distantTerrainRender35(DhApiRenderParam params, @Coerce Object pass, @Coerce Object containers,
			CallbackInfo ci) {
		if (Engine.get().servesDistant()) {
			DistantHorizonsDriver.onTerrainRender(params, DistantHorizonsDriver.isOpaquePass(pass),
				DistantHorizonsDriver.updatesProjection(pass));
			ci.cancel();
		}
	}
}
