// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.commands.RenderPass;
import dev.mcms.shaders.runtime.Engine;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.state.OptionsRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The engine's phase hooks (plan.md E4, "Phases"), in {@code LevelRenderer.lambda$addMainPass$0} (javap of
 * minecraft-merged-deobf-26.4.jar):
 *
 * <ul>
 * <li>Before {@code CommandEncoder.createRenderPass} (6-arg overload with {@code RenderPassLayout}, bytecode 257):
 * checks whether {@code SkyRenderer.render} will draw inside this main pass ({@code !improvedFog && shouldRenderSky}).
 * When true, tells the redirector to open the pass on {@code GbufferPhase.SKY}; when false, runs
 * {@link Engine#opaqueHook()} immediately before the pass opens on {@code GbufferPhase.OPAQUE}.</li>
 * <li>Before {@code executeSolid} (5-arg overload, bytecode 332): after {@code SkyRenderer.render} finishes inside the
 * open main pass, {@link Engine#opaqueHookInPass()} runs the sky-to-opaque copies and splits the open pass onto the
 * opaque attachments.</li>
 * <li>After {@code executeSolid} (bytecode 332, before {@code executeClassicTransparency} at bytecode 372): runs
 * {@link Engine#phaseHook} with the open {@code RenderPass} local and the world's {@code PreparedFrame}.</li>
 * </ul>
 *
 * <p>Inert while no set is active or while no world is drawn by the takeover. An engine mixin ({@code McmsMetalMixinPlugin}).
 */
@Mixin(LevelRenderer.class)
abstract class EngineLevelPhaseMixin {

	@Shadow
	@Final
	private OptionsRenderState optionsRenderState;

	@Shadow
	private boolean shouldRenderSky() {
		throw new AssertionError();
	}

	@Inject(method = "lambda$addMainPass$0", at = @At(value = "INVOKE",
		target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;createRenderPass(Ljava/util/function/Supplier;Lcom/mojang/renderpearl/api/pipeline/RenderPassLayout;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/Optional;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/OptionalDouble;)Lcom/mojang/renderpearl/api/commands/RenderPass;",
		shift = At.Shift.BEFORE))
	private void mcms$engineMainPassBegin(CallbackInfo ci) {
		Engine.get().beginMainPass(!this.optionsRenderState.improvedFog && this.shouldRenderSky());
	}

	@Inject(method = "lambda$addMainPass$0", at = @At(value = "INVOKE",
		target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;createRenderPass(Ljava/util/function/Supplier;Lcom/mojang/renderpearl/api/pipeline/RenderPassLayout;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/Optional;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/OptionalDouble;)Lcom/mojang/renderpearl/api/commands/RenderPass;",
		shift = At.Shift.AFTER))
	private void mcms$engineMainPassOpened(CallbackInfo ci) {
		Engine.get().afterMainPassOpen();
	}

	@Inject(method = "lambda$addMainPass$0", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/LevelRenderer;executeSolid(Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender$ImprovedFogTextures;Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;Lcom/mojang/renderpearl/api/commands/RenderPass;Z)V",
		shift = At.Shift.BEFORE))
	private void mcms$engineOpaqueBegin(CallbackInfo ci) {
		Engine.get().opaqueHookInPass();
	}

	@Inject(method = "lambda$addMainPass$0", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/LevelRenderer;executeSolid(Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender$ImprovedFogTextures;Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;Lcom/mojang/renderpearl/api/commands/RenderPass;Z)V",
		shift = At.Shift.AFTER))
	private void mcms$enginePhase(com.mojang.renderpearl.api.buffers.GpuBufferSlice fogBuffer,
			net.minecraft.client.renderer.feature.FeatureRenderDispatcher.PreparedFrame preparedFrame,
			boolean useImprovedTransparency,
			net.minecraft.client.renderer.chunk.ChunkSectionsToRender sections,
			boolean renderOutlines, boolean hasAlwaysOnTop, CallbackInfo ci,
			@Local(type = RenderPass.class) RenderPass renderPass) {
		// The world's prepared frame parameter names the frame the block-entity split draws beside (its identity gates
		// the world-phase draws of EnginePreparedFrameMixin).
		Engine.get().phaseHook(renderPass, preparedFrame);
	}
}
