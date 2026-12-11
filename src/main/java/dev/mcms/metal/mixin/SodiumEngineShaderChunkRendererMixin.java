// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.mixin;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import dev.mcms.shaders.runtime.terrain.TerrainEngine;
import java.util.Map;
import net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import net.minecraft.client.renderer.oit.OitPipelineSet;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Drops Sodium's static terrain pipeline caches whenever a newly created {@code ShaderChunkRenderer} uses a different
 * {@code ChunkVertexType} than the previous one. When shaders toggle on or off, {@link TerrainEngine} flips the format
 * returned by {@code ChunkMeshFormats.getCurrent()} and calls {@code SodiumWorldRenderer.reload()}, which constructs a
 * new {@code DefaultChunkRenderer} with the new vertex type. Because {@code ShaderChunkRenderer} stores compiled
 * pipelines in static maps without keying on {@code ChunkVertexType} or {@code VertexFormat} and leaves {@code delete()}
 * empty, stale pipelines from the previous vertex stride would otherwise remain bound after a reload.
 *
 * <p>Verified across all five allowed Sodium 26.3 releases ({@code 0.9.3-beta.1}, {@code 0.9.3-beta.5}, {@code 0.9.3},
 * {@code 0.9.4-beta.3}, {@code 0.9.4}): constructor {@code ShaderChunkRenderer(ChunkVertexType)} and static fields
 * {@code programs} and {@code oitPrograms} have identical names and descriptors.
 */
@Mixin(ShaderChunkRenderer.class)
abstract class SodiumEngineShaderChunkRendererMixin {
	@Shadow
	@Final
	private static Map<TerrainRenderPass, RenderPipeline> programs;

	@Shadow
	@Final
	private static Map<TerrainRenderPass, OitPipelineSet> oitPrograms;

	@Unique
	private static @Nullable ChunkVertexType mcmsMetal$cachedVertexType;

	@Inject(method = "<init>", at = @At("TAIL"))
	private void mcmsMetal$clearStaleTerrainPipelines(ChunkVertexType vertexType, CallbackInfo ci) {
		TerrainEngine.clearStaleTerrainPipelines(mcmsMetal$cachedVertexType, vertexType, programs, oitPrograms);
		mcmsMetal$cachedVertexType = vertexType;
	}
}
