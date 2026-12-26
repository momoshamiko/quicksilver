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
 * The head of Distant Horizons 3.3.4's terrain render ({@code BlazeDhTerrainRenderer.render(RenderParams, boolean, SortedArraySet,
 * IProfilerWrapper)}, javap 2026-11-15; the boolean is the opaque pass). The handler tells the engine which pass is starting
 * ({@link DistantHorizonsDriver#onTerrainRender}), and takes DH's projection from the opaque pass. It does nothing while the engine does not
 * serve DH, so DH's own rendering is unchanged then. Gated to DH 3.3.4 by {@link McmsMetalMixinPlugin}; DH 3.4.x uses
 * {@link DistantHorizons34TerrainRenderMixin} and DH 3.5.0 {@link DistantHorizons35TerrainRenderMixin}.
 *
 * <p>DH 3.5.0, the release this mod compiles against, has no {@code RenderParams}. It extends {@code DhApiRenderParam}, which holds all the
 * engine reads, so the handler names that type.
 */
@Mixin(BlazeDhTerrainRenderer.class)
abstract class DistantHorizonsTerrainRenderMixin {

	@Inject(method = "render", at = @At("HEAD"))
	private void mcmsMetal$distantTerrainRender(@Coerce DhApiRenderParam params, boolean opaque, @Coerce Object containers,
			@Coerce Object profiler, CallbackInfo ci) {
		DistantHorizonsDriver.onTerrainRender(params, opaque);
	}
}
