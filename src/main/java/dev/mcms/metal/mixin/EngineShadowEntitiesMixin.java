// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.mcms.shaders.runtime.Engine;
import dev.mcms.shaders.runtime.shadow.ShadowEntities;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The shadow entity list's hook (plan.md E5, "Entities for the shadow"): hooks
 * {@code LevelExtractor.extractVisibleEntities(Camera, Frustum, DeltaTracker, LevelRenderState)V}, a private void method
 * with one {@code return} (javap of minecraft-merged-deobf-26.3.jar, 2026-11-14, bytecode 331) and one
 * {@code extractEntity(Entity, float)} call (bytecode 295). At HEAD, begins capturing camera-extracted
 * {@link EntityRenderState}s for the active shadow pass; wraps {@code extractEntity} to record each camera-extracted
 * state by entity identity; at RETURN, runs {@link ShadowEntities#extract} (which reuses recorded camera states and
 * clears the cache in {@code finally}). The game's list is untouched.
 *
 * <p>No invoker calls this method (the audit checks it), so the injection cannot recurse. Inert while no shadow pass is
 * attached: the hooks return before any work. A throw in the extraction would end the game's extraction of the frame; the
 * extraction is guarded, logs once and detaches the light's lists. An engine mixin ({@code McmsMetalMixinPlugin}).
 */
@Mixin(LevelExtractor.class)
abstract class EngineShadowEntitiesMixin {

	@Shadow
	private Minecraft minecraft;

	@Shadow
	private LevelRenderer levelRenderer;

	@Shadow
	private ClientLevel level;

	@Inject(method = "extractVisibleEntities", at = @At("HEAD"))
	private void mcms$beginCameraEntities(Camera camera, Frustum frustum, DeltaTracker deltaTracker,
			LevelRenderState state, CallbackInfo ci) {
		ShadowEntities entities = ShadowEntities.get();
		if (entities.attached()) {
			entities.beginCameraExtraction();
		}
	}

	@WrapOperation(method = "extractVisibleEntities", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/extract/LevelExtractor;extractEntity(Lnet/minecraft/world/entity/Entity;F)Lnet/minecraft/client/renderer/entity/state/EntityRenderState;"))
	private EntityRenderState mcms$captureCameraEntityState(LevelExtractor instance, Entity entity, float partialTick,
			Operation<EntityRenderState> original) {
		EntityRenderState extracted = original.call(instance, entity, partialTick);
		ShadowEntities entities = ShadowEntities.get();
		if (entities.capturingCameraStates() && extracted != null) {
			entities.recordCameraState(entity, extracted);
		}
		return extracted;
	}

	@Inject(method = "extractVisibleEntities", at = @At("RETURN"))
	private void mcms$shadowEntities(Camera camera, Frustum frustum, DeltaTracker deltaTracker,
			LevelRenderState state, CallbackInfo ci) {
		ShadowEntities entities = ShadowEntities.get();
		if (!entities.attached()) {
			entities.endCameraExtraction();
			return;
		}
		try {
			entities.extract(this.minecraft, this.levelRenderer.entityRenderDispatcher(), camera,
				deltaTracker, this.level);
		} catch (Throwable t) {
			entities.endCameraExtraction();
			Engine.shadowListFailed("the shadow entity list", t);
		}
	}
}
