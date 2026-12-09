// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.mixin;

import dev.mcms.shaders.runtime.Engine;
import net.caffeinemc.mods.sodium.client.render.chunk.ShaderChunkRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.shader.ShaderCompilationParameters;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * Keeps Sodium's terrain pipelines off the improved-fog path while the shader engine suppresses improved fog
 * ({@link EngineLevelClearMixin}). In Minecraft 26.4 {@code Options.improvedFog} defaults to {@code true}, and
 * Sodium's {@code ShaderChunkRenderer.begin} reads {@code Minecraft.getInstance().options.improvedFog().get()} directly
 * into {@code ShaderCompilationParameters}. When {@code improvedFog} is true there,
 * {@code SodiumTerrainPipelines.createShader} adds {@code BindGroupLayouts.SKY_SAMPLER} ({@code "SkySampler"}), which
 * neither {@code LevelRenderer} (with {@code optionsRenderState.improvedFog = false}) nor {@code ShadowTerrain} binds.
 */
@Mixin(value = ShaderChunkRenderer.class, remap = false)
abstract class SodiumEngineImprovedFogMixin {

	@ModifyArg(
		method = "begin(Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/TerrainRenderPass;Lnet/minecraft/client/renderer/oit/OitStage;Z)V",
		at = @At(
			value = "INVOKE",
			target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/shader/SodiumTerrainPipelines;compileProgram(Lnet/caffeinemc/mods/sodium/client/render/chunk/shader/ShaderCompilationParameters;)Lcom/mojang/blaze3d/pipeline/RenderPipeline;"
		),
		index = 0
	)
	private ShaderCompilationParameters mcmsMetal$disableImprovedFog(ShaderCompilationParameters params) {
		if (params.improvedFog() && Engine.get().useClassicTransparency()) {
			return new ShaderCompilationParameters(
				params.pass(),
				params.stage(),
				false,
				params.cloudsInFog(),
				params.useWaterMask(),
				params.useSphericalFog(),
				params.vertexType());
		}
		return params;
	}
}
