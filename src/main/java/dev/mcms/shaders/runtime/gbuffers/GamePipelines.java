// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.gbuffers;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import dev.mcms.metal.mixin.EnginePipelineCacheAccessor;
import dev.mcms.metal.mixin.EngineRenderSystemAccessor;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The game pipeline a compiled one came from (ADR 0017). A pass binds the backend's object, which knows a name and strides
 * but not its game pipeline; the game's own pipeline caches hold both.
 */
public final class GamePipelines {

	private GamePipelines() {
	}

	/** The game pipeline of a backend pipeline object, or null when neither of the game's caches holds it. Render thread. */
	public static @Nullable RenderPipeline of(Object backend) {
		RenderPipeline current = of(backend, EngineRenderSystemAccessor.mcmsMetal$currentPipelineCache());
		return current != null ? current : of(backend, EngineRenderSystemAccessor.mcmsMetal$fallbackPipelineCache());
	}

	private static @Nullable RenderPipeline of(Object backend, @Nullable PipelineCache cache) {
		return cache == null ? null : find(backend, ((EnginePipelineCacheAccessor) cache).mcmsMetal$cache());
	}

	static @Nullable RenderPipeline find(Object backend, Map<PipelineCache.Key, CompiledRenderPipeline> compiled) {
		for (Map.Entry<PipelineCache.Key, CompiledRenderPipeline> entry : compiled.entrySet()) {
			if (GbufferPlans.backendOf(entry.getValue()) == backend) {
				return entry.getKey().pipeline();
			}
		}
		return null;
	}
}
