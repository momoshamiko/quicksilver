// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.distant;

import com.mojang.blaze3d.systems.RenderSystem;
import com.seibel.distanthorizons.api.DhApi;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.common.wrappers.McObjectConverter;
import com.seibel.distanthorizons.core.api.internal.ClientApi;
import com.seibel.distanthorizons.core.api.internal.rendering.DhRenderState;
import com.seibel.distanthorizons.core.config.Config;
import dev.mcms.shaders.runtime.Engine;
import dev.mcms.shaders.runtime.distant.DistantFrame;
import dev.mcms.shaders.runtime.distant.HiddenEffects;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The Distant Horizons calls of the shader engine (plan.md E7, "Distant Horizons, as built"). Everything here touches DH's classes, so
 * it runs only while Distant Horizons 3.4.0, 3.4.1 or 3.5.0 runs: the engine calls it only when
 * {@link dev.mcms.shaders.runtime.distant.DistantHorizonsRuntime#active()}, and the mixins that call it are gated to those versions
 * ({@code McmsMetalMixinPlugin}).
 *
 * <p>DH's two terrain calls are the vanilla ones, moved by the engine. Vanilla, {@code MixinLevelRenderer.prepareTranslucents}'s head
 * calls {@code renderLods} (LevelRenderer.lambda$addMainPass$0, bytecode 93: before the solid pass opens at 156 and draws at 174), and
 * {@code executeOutline}'s head calls {@code renderDeferredLodsForShaders} (bytecode 248: after the solid world). While the engine serves
 * DH, {@link #suppressesPostSolid} cancels both, and the engine makes them itself at its hooks:
 * <ul>
 * <li>{@link #renderTerrain}: DH's opaque terrain, from {@code EngineFrame.opaqueHook}'s position (after the sky copies, before the
 * solid pass draws). Transparency is deferred ({@code DhApi.Delayed.renderProxy}'s switch), so the call draws the opaque layer only.</li>
 * <li>{@link #renderTransparent}: DH's deferred call, from {@code EngineFrame.phaseHook} (Iris's order: the water draws after the solid
 * world and before the game's translucent draws and the pack's translucent flips, with the game's pass suspended around it). On the
 * fallback frames (a phase hook that did not run) it runs from the engine's after-level hook instead, where the water blends over the
 * game's translucents.</li>
 * </ul>
 * and {@link #onTerrainRender} (the render head of each terrain pass) tells the engine which pass is which, so the redirect picks the phase.
 */
public final class DistantHorizonsDriver {

	private static final Logger LOG = LoggerFactory.getLogger("Quicksilver");

	/** Whether the engine's own DH call is in progress (that call is not suppressed). Render thread only. */
	private static boolean engineCall;
	private static boolean stateFailureLogged;
	private static boolean clearFailureLogged;

	private DistantHorizonsDriver() {
	}

	/** Whether DH's post-solid terrain calls are suppressed now: the engine serves DH, and the call is not the engine's own. */
	public static boolean suppressesPostSolid() {
		return !engineCall && Engine.get().servesDistant();
	}

	/**
	 * DH's opaque terrain of the frame (plan.md E7, decision 1). Returns false when DH is not ready to render this frame (its reason is
	 * logged once); the frame then has no DH terrain.
	 */
	public static boolean renderTerrain(DistantFrame frame) {
		return renderTerrain(frame, null, null);
	}

	/**
	 * DH's opaque terrain of the frame with optional ADR 0012 camera matrices ({@code gbufferModelView} and pure diagonal
	 * reverse-Z {@code [0, 1]} projection). When either matrix is {@code null}, preserves the pre-ADR matrix flow.
	 */
	public static boolean renderTerrain(DistantFrame frame, @Nullable Matrix4fc modelView,
			@Nullable Matrix4fc pureProjectionRevZ) {
		return renderLayer(frame, false, modelView, pureProjectionRevZ);
	}

	/**
	 * DH's transparent terrain of the frame (plan.md E7, decision 6): DH's deferred call. Returns false when DH is not ready to render.
	 */
	public static boolean renderTransparent(DistantFrame frame) {
		return renderTransparent(frame, null, null);
	}

	/**
	 * DH's transparent terrain of the frame with optional ADR 0012 camera matrices ({@code gbufferModelView} and pure
	 * diagonal reverse-Z {@code [0, 1]} projection). When either matrix is {@code null}, preserves the pre-ADR matrix flow.
	 */
	public static boolean renderTransparent(DistantFrame frame, @Nullable Matrix4fc modelView,
			@Nullable Matrix4fc pureProjectionRevZ) {
		return renderLayer(frame, true, modelView, pureProjectionRevZ);
	}

	private static boolean renderLayer(DistantFrame frame, boolean transparent, @Nullable Matrix4fc modelView,
			@Nullable Matrix4fc pureProjectionRevZ) {
		boolean overrideMatrices = modelView != null && pureProjectionRevZ != null;
		DhRenderState state = ClientApi.RENDER_STATE;
		// When camera-effects override is off (switch-off arm or pre-first-frame), preserve the pre-ADR matrix flow:
		// opaque takes RenderSystem.getModelViewStack() and leaves mcProjectionMatrix untouched; transparent reuses it.
		if (!overrideMatrices && !transparent) {
			frame.setViewRotation(RenderSystem.getModelViewStack());
			state.mcModelViewMatrix = McObjectConverter.convert(RenderSystem.getModelViewStack());
		}
		try {
			state.canRenderOrThrow();
		} catch (IllegalStateException notReady) {
			// DH cannot render this frame (its own reason is in the exception): the engine's DH terrain is skipped, as DH skips it.
			if (!stateFailureLogged) {
				stateFailureLogged = true;
				LOG.info("[mcms-shaders] Distant Horizons is not ready to render this frame ({}); its terrain is skipped",
					notReady.getMessage());
			}
			return false;
		}
		var proxy = DhApi.Delayed.renderProxy;
		if (proxy == null) {
			return false;
		}
		var savedProjection = state.mcProjectionMatrix;
		var savedModelView = state.mcModelViewMatrix;
		boolean previousDefer = proxy.getDeferTransparentRendering();
		try {
			if (overrideMatrices) {
				// ADR 0012: supply gbufferModelView (E * R_cam) and pure diagonal reverse-Z projection for both opaque
				// and deferred transparent passes so RenderUtil.setDhProjectionMatrix keeps dhProjection diagonal and
				// distant draws stay locked to near terrain; DH's render state is restored in finally.
				frame.setViewRotation(modelView);
				state.mcProjectionMatrix = McObjectConverter.convert(pureProjectionRevZ);
				state.mcModelViewMatrix = McObjectConverter.convert(modelView);
			}
			proxy.setDeferTransparentRendering(true);
			engineCall = true;
			if (transparent) {
				ClientApi.INSTANCE.renderDeferredLodsForShaders();
			} else {
				ClientApi.INSTANCE.renderLods();
			}
		} finally {
			engineCall = false;
			proxy.setDeferTransparentRendering(previousDefer);
			if (overrideMatrices) {
				state.mcProjectionMatrix = savedProjection;
				state.mcModelViewMatrix = savedModelView;
			}
			if (!transparent) {
				// ADR 0015: DH 3.4.1's copyToMcTexture marks BlazeDhMcCompositeRenderer pending for MC's
				// executeClassicTransparency / executeOit hooks. While Quicksilver serves DH through the pack's
				// G-buffer, clear the pending composite so DH never draws mc_composite_reverse_z into the pack pass.
				// Isolated in a lazy holder so DH 3.4.0 (which lacks BlazeDhMcCompositeRenderer) stays link-safe.
				clearPendingMcComposite();
			}
		}
		return true;
	}

	/**
	 * DH's terrain render head (the mixin on {@code BlazeDhTerrainRenderer.render}, and {@link PackTerrainRenderer} on DH 3.5.0). Each pass tells
	 * the engine which DH pass the render pass that follows is, so the redirect picks the phase: the opaque one draws into
	 * the DISTANT phase, the transparent one into TRANSLUCENT. The opaque pass also hands the engine DH's projection and clip
	 * planes for the frame's {@code QsDh} block.
	 */
	public static void onTerrainRender(@Nullable DhApiRenderParam params, boolean opaque) {
		onTerrainRender(params, opaque, opaque);
	}

	/**
	 * DH's terrain render head with explicit projection-update control. On DH 3.4.0, opaque terrain draws in two passes
	 * per frame ({@code OPAQUE}, then {@code OPAQUE_WITHOUT_SSAO}); passing {@code updateProjection} true only on
	 * {@code OPAQUE} avoids advancing {@code dhPreviousProjection} twice in the same frame.
	 */
	public static void onTerrainRender(@Nullable DhApiRenderParam params, boolean opaque, boolean updateProjection) {
		Engine engine = Engine.get();
		engine.distantPass(opaque);
		if (updateProjection) {  // the frame's first opaque pass
			engine.distantEffects().terrainStarted(engineCall, engine.replacesDistantPicture());
		}
		if (updateProjection && params != null && params.dhProjectionMatrix != null) {
			engine.distantProjection(params.dhProjectionMatrix.getValuesAsArray(), params.nearClipPlane,
				params.farClipPlane, renderDistanceBlocks());
		}
	}

	/**
	 * Whether a DH 3.4.0 {@code EDhApiTerrainRenderPass} argument represents an opaque terrain pass
	 * ({@code OPAQUE} or {@code OPAQUE_WITHOUT_SSAO}); only {@code TRANSPARENT} is transparent.
	 */
	public static boolean isOpaquePass(@Nullable Object pass) {
		return !(pass instanceof Enum<?> e && "TRANSPARENT".equals(e.name()));
	}

	/**
	 * Whether a DH 3.4.0 {@code EDhApiTerrainRenderPass} argument should advance the frame's DH projection
	 * ({@code OPAQUE} only; {@code OPAQUE_WITHOUT_SSAO} runs later in the same frame and must not overwrite
	 * {@code dhPreviousProjection}).
	 */
	public static boolean updatesProjection(@Nullable Object pass) {
		return pass instanceof Enum<?> e && "OPAQUE".equals(e.name());
	}

	/** Whether one of DH's own screen effects is skipped now, because the pack overwrites what it draws (ADR 0018). */
	public static boolean skips(HiddenEffects.Effect effect) {
		return Engine.get().distantEffects().skips(effect, engineCall);
	}

	/** DH's model position of the draw about to run (the mixin on the event parameter's update, or {@link PackTerrainRenderer}; once per draw). */
	public static void onDrawOffset(float x, float y, float z) {
		Engine.get().distantDrawOffset(x, y, z);
	}

	/**
	 * Drops DH's cached render data ({@code IDhApiRenderProxy.clearRenderDataCache}, DH 3.3.4 and 3.4.0), so DH builds its LOD buffers again: called
	 * when the face shade DH bakes into its colours changes (TerrainEngine.distantFlatShade, DistantHorizonsShadeMixin). It runs at the head
	 * of Sodium's terrain setup, so DH's refusal or a throw from DH is logged once and the frame goes on.
	 */
	public static void clearRenderData() {
		var proxy = DhApi.Delayed.renderProxy;
		if (proxy == null) {
			return;
		}
		try {
			var result = proxy.clearRenderDataCache();
			if (!result.success && !clearFailureLogged) {
				clearFailureLogged = true;
				LOG.info("[mcms-shaders] Distant Horizons kept its render data ({}); LOD colours built before keep their shade", result.message);
			}
		} catch (RuntimeException failure) {
			if (!clearFailureLogged) {
				clearFailureLogged = true;
				LOG.warn("[mcms-shaders] Distant Horizons' render data clear failed; LOD colours built before keep their shade", failure);
			}
		}
	}

	/** DH's render distance in blocks: its radius in chunks, 16 blocks each. */
	private static int renderDistanceBlocks() {
		return Config.Client.Advanced.Graphics.Quality.lodChunkRenderDistanceRadius.get() * 16;
	}

	/** Clears DH 3.4.1's pending MC composite draw when present, without eagerly linking the class on DH 3.4.0. */
	private static void clearPendingMcComposite() {
		try {
			McCompositeClear.clear();
		} catch (LinkageError ignored) {
			// DH 3.4.0 has no BlazeDhMcCompositeRenderer.
		}
	}

	private static final class McCompositeClear {
		private McCompositeClear() {
		}

		static void clear() {
			com.seibel.distanthorizons.common.render.blaze.apply.BlazeDhMcCompositeRenderer.INSTANCE.clearPending();
		}
	}
}
