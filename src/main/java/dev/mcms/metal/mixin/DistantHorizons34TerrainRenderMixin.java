// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.mixin;

import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.common.render.blaze.BlazeDhTerrainRenderer;
import dev.mcms.metal.distant.DistantHorizonsDriver;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The head of Distant Horizons 3.4.x's terrain render ({@code BlazeDhTerrainRenderer.render(DhApiRenderParam,
 * EDhApiTerrainRenderPass, IDhApiReadOnlyList)}). The handler tells the engine which pass is starting
 * ({@link DistantHorizonsDriver#onTerrainRender}), and takes DH's projection from the opaque pass. It does nothing while
 * the engine does not serve DH, so DH's own rendering is unchanged then. Gated to DH 3.4.0 and 3.4.1 by
 * {@link McmsMetalMixinPlugin}; DH 3.3.4 uses {@link DistantHorizonsTerrainRenderMixin}.
 */
@Mixin(BlazeDhTerrainRenderer.class)
abstract class DistantHorizons34TerrainRenderMixin {

	@Inject(method = "render", at = @At("HEAD"))
	private void mcmsMetal$distantTerrainRender34(DhApiRenderParam params, @Coerce Object pass, @Coerce Object containers,
			CallbackInfo ci) {
		DistantHorizonsDriver.onTerrainRender(params, DistantHorizonsDriver.isOpaquePass(pass),
			DistantHorizonsDriver.updatesProjection(pass));
	}
}
