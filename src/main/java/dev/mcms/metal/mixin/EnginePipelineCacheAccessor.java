// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.mixin;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import java.util.Map;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * The compiled pipelines of a game pipeline cache by (pipeline, subpass) ({@code private final Map cache}; javap of the 26.4
 * client jar, 2026-12-23). A plain hash map the game fills on the render thread, so only the render thread may read it.
 */
@Mixin(PipelineCache.class)
public interface EnginePipelineCacheAccessor {
	@Accessor("cache")
	Map<PipelineCache.Key, CompiledRenderPipeline> mcmsMetal$cache();
}
