// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.uniforms;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * Pure camera-effects matrix math (ADR 0012): Minecraft 26.3's {@code GameRenderer.renderLevel} applies
 * {@code bobHurt}, {@code bobView}, and portal/nausea spin-scale distortion ({@code B * N}) to the level projection,
 * while leaving the model-view stack at the raw camera view rotation ({@code R_cam}). Quicksilver moves
 * {@code E = B * N} into {@code gbufferModelView} ({@code E * R_cam}) and world-draw model-views so
 * {@code gbufferProjection} and {@code dhProjection} stay strictly diagonal perspective matrices (preserving
 * {@code projMAD} depth reconstruction) while near terrain, entities, sky, horizon, fallback game draws, and Distant
 * Horizons move in exact lockstep.
 *
 * <p>All methods are pure, zero-allocation, aliasing-safe, and free of Minecraft imports so every formula and invariant
 * is directly unit-testable.
 */
public final class CameraEffects {

	/** {@code sqrt(2) / 2}, matching {@code Mth.SQRT_OF_TWO / 2.0f} in {@code GameRenderer.renderLevel}. */
	private static final float AXIS_YZ = ((float) Math.sqrt(2.0)) * 0.5f;
	/** {@code pi / 180}, matching {@code Mth.DEG_TO_RAD} in {@code GameRenderer.renderLevel}. */
	private static final float DEG_TO_RAD = (float) (Math.PI / 180.0);

	private CameraEffects() {
	}

	/**
	 * Computes Minecraft 26.3's portal/nausea spin-scale distortion matrix {@code N} ({@code GameRenderer.renderLevel}
	 * bytecodes 142–255) into {@code out}.
	 *
	 * <p>With {@code d = max(portalIntensity, nauseaIntensity) * screenEffectScale^2}: when {@code d <= 0} (or NaN),
	 * writes the identity matrix; otherwise computes {@code s = (5 / (d^2 + 5) - 0.04 * d)^2} and
	 * {@code rotate(+angle, (0, sqrt(2)/2, sqrt(2)/2)) * scale(1/s, 1, 1) * rotate(-angle, (0, sqrt(2)/2, sqrt(2)/2))}.
	 *
	 * @param portalIntensity      {@code PlayerRenderState.portalEffectIntensity}
	 * @param nauseaIntensity      {@code PlayerRenderState.nauseaEffectIntensity}
	 * @param screenEffectScale    {@code OptionsRenderState.screenEffectScale}
	 * @param spinningAngleDegrees {@code PlayerRenderState.spinningEffectAngle} in degrees
	 * @param out                  destination matrix
	 * @return {@code out}
	 */
	public static Matrix4f distortion(float portalIntensity, float nauseaIntensity, float screenEffectScale,
			float spinningAngleDegrees, Matrix4f out) {
		float intensity = Math.max(portalIntensity, nauseaIntensity) * (screenEffectScale * screenEffectScale);
		if (!(intensity > 0f)) {
			return out.identity();
		}
		float s = 5.0f / (intensity * intensity + 5.0f) - intensity * 0.04f;
		s *= s;
		float radians = spinningAngleDegrees * DEG_TO_RAD;
		return out.identity()
			.rotate(radians, 0f, AXIS_YZ, AXIS_YZ)
			.scale(1.0f / s, 1.0f, 1.0f)
			.rotate(-radians, 0f, AXIS_YZ, AXIS_YZ);
	}

	/**
	 * Composes rigid view-bob / hurt-tilt {@code B} and portal/nausea distortion {@code N} in exact vanilla order
	 * {@code E = B * N} into {@code out}. Aliasing-safe when {@code out} is {@code bobAndHurt} or {@code distortion}.
	 *
	 * @param bobAndHurt the rigid {@code bobHurt * bobView} matrix {@code B}
	 * @param distortion the spin-scale distortion matrix {@code N}
	 * @param out        destination matrix
	 * @return {@code out}
	 */
	public static Matrix4f composeEffects(Matrix4fc bobAndHurt, Matrix4fc distortion, Matrix4f out) {
		return bobAndHurt.mul(distortion, out);
	}

	/**
	 * Composes a world-camera model-view matrix: {@code cameraEffects * viewRotation} when {@code applyEffects} is
	 * {@code true}, else {@code viewRotation}. Aliasing-safe when {@code out} aliases either input.
	 *
	 * @param cameraEffects the frame's camera effects matrix {@code E}
	 * @param viewRotation  the raw model-view or camera view rotation matrix
	 * @param applyEffects  whether camera effects apply to this matrix
	 * @param out           destination matrix
	 * @return {@code out}
	 */
	public static Matrix4f composeModelView(Matrix4fc cameraEffects, Matrix4fc viewRotation, boolean applyEffects,
			Matrix4f out) {
		return applyEffects ? cameraEffects.mul(viewRotation, out) : out.set(viewRotation);
	}

	/**
	 * Composes the OpenGL-convention projection for vanilla game-variant fallback draws (which read vanilla un-bobbed
	 * {@code DynamicTransforms.ModelViewMat}): {@code openGlProjection * cameraEffects} when {@code applyEffects} is
	 * {@code true}, else {@code openGlProjection}. Aliasing-safe when {@code out} aliases either input.
	 *
	 * @param openGlProjection the pure OpenGL-convention perspective projection {@code P_gl}
	 * @param cameraEffects    the frame's camera effects matrix {@code E}
	 * @param applyEffects     whether camera effects apply to this pass
	 * @param out              destination matrix
	 * @return {@code out}
	 */
	public static Matrix4f composeGameProjection(Matrix4fc openGlProjection, Matrix4fc cameraEffects,
			boolean applyEffects, Matrix4f out) {
		return applyEffects ? openGlProjection.mul(cameraEffects, out) : out.set(openGlProjection);
	}
}
