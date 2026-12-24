// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.mixin;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.blaze3d.systems.RenderSystem;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * The two pipeline caches {@code RenderSystem.getCompiledPipelineNullable} asks, in its order (private static; javap of the
 * 26.4 client jar, 2026-12-23): the current resources' cache, then the fallback one. Either is null before the game sets it.
 */
@Mixin(RenderSystem.class)
public interface EngineRenderSystemAccessor {
	@Accessor("currentPipelineCache")
	static @Nullable PipelineCache mcmsMetal$currentPipelineCache() {
		throw new AssertionError("replaced by Mixin");
	}

	@Accessor("fallbackPipelineCache")
	static @Nullable PipelineCache mcmsMetal$fallbackPipelineCache() {
		throw new AssertionError("replaced by Mixin");
	}
}
