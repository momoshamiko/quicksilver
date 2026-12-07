// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.uniforms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.mcms.shaders.runtime.distant.DistantProjection;
import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.joml.Vector3d;
import org.joml.Vector3f;
import org.joml.Vector4d;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

/**
 * Pure math and end-to-end projection invariants for {@link CameraEffects} (ADR 0012): Minecraft 26.3's spin-scale
 * portal/nausea distortion {@code N}, exact vanilla order {@code E = B * N}, aliasing safety of all composition
 * helpers, screen-space lockstep across near terrain, Distant Horizons, and vanilla game-variant draws under
 * simultaneous view bobbing and nausea, {@code projMAD} view-space reconstruction accuracy, and
 * {@code gbufferModelViewInverse * gl_ModelViewMatrix} invariance.
 */
class CameraEffectsTest {

	private static final float TOL = 1e-5f;

	@Test
	void distortionReturnsIdentityWhenIntensityIsZeroNegativeOrNan() {
		Matrix4f dirty = new Matrix4f().translation(3f, -2f, 5f).rotateZ(0.4f);
		Matrix4f identity = new Matrix4f();

		assertMatrixEquals(identity, CameraEffects.distortion(0f, 0f, 1f, 45f, new Matrix4f(dirty)), TOL);
		assertMatrixEquals(identity, CameraEffects.distortion(-0.5f, -0.1f, 1f, 45f, new Matrix4f(dirty)), TOL);
		assertMatrixEquals(identity, CameraEffects.distortion(1f, 1f, 0f, 45f, new Matrix4f(dirty)), TOL);
		assertMatrixEquals(identity, CameraEffects.distortion(Float.NaN, 0f, 1f, 45f, new Matrix4f(dirty)), TOL);
		assertMatrixEquals(identity, CameraEffects.distortion(1f, 0f, Float.NaN, 45f, new Matrix4f(dirty)), TOL);
	}

	@Test
	void distortionMatchesVanillaSpinScaleFormulaAndDeterminant() {
		float angleDeg = 14.720f;
		Matrix4f fromPortal = CameraEffects.distortion(1.0f, 0.0f, 1.0f, angleDeg, new Matrix4f());
		Matrix4f fromNausea = CameraEffects.distortion(0.25f, 1.0f, 1.0f, angleDeg, new Matrix4f());
		// max(portal, nausea) governs intensity.
		assertMatrixEquals(fromPortal, fromNausea, 1e-6f);

		// At d = 1: s = (5 / 6 - 0.04)^2, det(N) = 1 / s ≈ 1.588871.
		float s = 5.0f / 6.0f - 0.04f;
		s *= s;
		float expectedDet = 1.0f / s;
		assertEquals(1.588871f, expectedDet, 1e-5f);
		assertEquals(expectedDet, fromPortal.determinant3x3(), 1e-5f, "determinant must equal 1 / s");

		// Explicit rotate(+angle, (0, sqrt(2)/2, sqrt(2)/2)) * scale(1/s, 1, 1) * rotate(-angle, axis).
		float axis = (float) (Math.sqrt(2.0) * 0.5);
		float rad = (float) Math.toRadians(angleDeg);
		Matrix4f expected = new Matrix4f()
			.rotate(rad, 0f, axis, axis)
			.scale(expectedDet, 1f, 1f)
			.rotate(-rad, 0f, axis, axis);
		assertMatrixEquals(expected, fromPortal, 1e-6f);

		// Zero translation and exact affine bottom row.
		assertEquals(0f, fromPortal.m30(), 1e-7f);
		assertEquals(0f, fromPortal.m31(), 1e-7f);
		assertEquals(0f, fromPortal.m32(), 1e-7f);
		assertEquals(1f, fromPortal.m33(), 1e-7f);
		assertEquals(0f, fromPortal.m03(), 1e-7f);
		assertEquals(0f, fromPortal.m13(), 1e-7f);
		assertEquals(0f, fromPortal.m23(), 1e-7f);

		// screenEffectScale scales intensity quadratically: scale = 0.5 -> d = 0.25.
		Matrix4f scaled = CameraEffects.distortion(0f, 1.0f, 0.5f, 30f, new Matrix4f());
		float dHalf = 0.25f;
		float sHalf = 5.0f / (dHalf * dHalf + 5.0f) - dHalf * 0.04f;
		sHalf *= sHalf;
		assertEquals(1.0f / sHalf, scaled.determinant3x3(), 1e-5f);
	}

	@Test
	void composeEffectsAppliesBobBeforeDistortionAndIsAliasingSafe() {
		Matrix4f bob = rigidBob();
		Matrix4f nausea = CameraEffects.distortion(0f, 1.0f, 1.0f, 25f, new Matrix4f());

		Matrix4f e = CameraEffects.composeEffects(bob, nausea, new Matrix4f());
		Matrix4f expectedBN = new Matrix4f(bob).mul(nausea);
		Matrix4f wrongNB = new Matrix4f(nausea).mul(bob);

		assertMatrixEquals(expectedBN, e, 1e-6f);
		// Non-commutativity check: B has pure XY translation (m32 == 0) and N has zero translation, so (B * N).m32 == 0
		// exactly, whereas N * B stretches B's XY translation into a non-zero Z component via the tilted (0, y, z) axis.
		assertEquals(0f, e.m32(), 1e-7f, "B * N must keep Z translation zero");
		assertTrue(Math.abs(wrongNB.m32()) > 0.005f,
			"premise: N * B must produce non-zero Z translation (got " + wrongNB.m32() + ")");

		// Aliasing safety: out == bobAndHurt and out == distortion.
		Matrix4f aliasFirst = new Matrix4f(bob);
		assertMatrixEquals(expectedBN, CameraEffects.composeEffects(aliasFirst, nausea, aliasFirst), 1e-6f);
		Matrix4f aliasSecond = new Matrix4f(nausea);
		assertMatrixEquals(expectedBN, CameraEffects.composeEffects(bob, aliasSecond, aliasSecond), 1e-6f);
	}

	@Test
	void composeModelViewAndGameProjectionRespectToggleAndAreAliasingSafe() {
		Matrix4f effects = CameraEffects.composeEffects(rigidBob(),
			CameraEffects.distortion(0f, 1.0f, 1.0f, 18f, new Matrix4f()), new Matrix4f());
		Matrix4f view = new Matrix4f().rotateX((float) Math.toRadians(15f)).rotateY((float) Math.toRadians(-40f));
		Matrix4f proj = new Matrix4f().setPerspective((float) Math.toRadians(70f), 16f / 9f, 0.05f, 512f);

		Matrix4f expectedMv = new Matrix4f(effects).mul(view);
		Matrix4f expectedGameProj = new Matrix4f(proj).mul(effects);

		// Enabled.
		assertMatrixEquals(expectedMv, CameraEffects.composeModelView(effects, view, true, new Matrix4f()), 1e-6f);
		assertMatrixEquals(expectedGameProj, CameraEffects.composeGameProjection(proj, effects, true, new Matrix4f()), 1e-6f);

		// Disabled.
		assertMatrixEquals(view, CameraEffects.composeModelView(effects, view, false, new Matrix4f()), 1e-6f);
		assertMatrixEquals(proj, CameraEffects.composeGameProjection(proj, effects, false, new Matrix4f()), 1e-6f);

		// Aliasing safety for both first and second arguments, enabled and disabled.
		Matrix4f mvAliasFirst = new Matrix4f(effects);
		assertMatrixEquals(expectedMv, CameraEffects.composeModelView(mvAliasFirst, view, true, mvAliasFirst), 1e-6f);
		Matrix4f mvAliasSecond = new Matrix4f(view);
		assertMatrixEquals(expectedMv, CameraEffects.composeModelView(effects, mvAliasSecond, true, mvAliasSecond), 1e-6f);
		Matrix4f mvOffAliasSecond = new Matrix4f(view);
		assertMatrixEquals(view, CameraEffects.composeModelView(effects, mvOffAliasSecond, false, mvOffAliasSecond), 1e-6f);

		Matrix4f gpAliasFirst = new Matrix4f(proj);
		assertMatrixEquals(expectedGameProj, CameraEffects.composeGameProjection(gpAliasFirst, effects, true, gpAliasFirst), 1e-6f);
		Matrix4f gpAliasSecond = new Matrix4f(effects);
		assertMatrixEquals(expectedGameProj, CameraEffects.composeGameProjection(proj, gpAliasSecond, true, gpAliasSecond), 1e-6f);
		Matrix4f gpOffAliasFirst = new Matrix4f(proj);
		assertMatrixEquals(proj, CameraEffects.composeGameProjection(gpOffAliasFirst, effects, false, gpOffAliasFirst), 1e-6f);
	}

	/**
	 * End-to-end screen-space lockstep and shader invariants under simultaneous view bobbing ({@code B}) and full
	 * Nausea ({@code N}): near terrain, Distant Horizons terrain, and vanilla game-variant draws land at the exact same
	 * NDC (x, y); {@code projMAD} depth reconstruction stays accurate for both {@code gbufferProjectionInverse} and
	 * {@code dhProjectionInverse}; {@code gbufferModelViewInverse * gl_ModelViewMatrix * v} is invariant; and reverse-Z
	 * conversion over all four columns of {@code P_gl * E} is exact.
	 */
	@Test
	void nearDistantAndVanillaProjectionsStayInLockstepWithExactProjMadAndWorldInvariance() {
		float aspect = 3456f / 2234f;
		float near = 0.05f, far = 512f;
		Matrix4f pGl = new Matrix4f().setPerspective((float) Math.toRadians(70f), aspect, near, far);
		Matrix4f pRevZ = toReversedZeroToOne(pGl);

		// Simulate DH's RenderUtil.setDhProjectionMatrix (copies pure diagonal reverse-Z P_revZ and replaces only m22/m23
		// for DH's near/far clip planes), then converts back to OpenGL via DistantProjection.toOpenGl.
		float dhNear = 10f, dhFar = 4096f;
		Matrix4f pDhRevZ = new Matrix4f(pRevZ);
		pDhRevZ.m22(dhNear / (dhFar - dhNear));
		pDhRevZ.m32((dhFar * dhNear) / (dhFar - dhNear));
		Matrix4f pDhGl = DistantProjection.toOpenGl(pDhRevZ);

		// Both gbufferProjection and dhProjection stay strictly pure diagonal perspective.
		assertPureDiagonalPerspective(pGl);
		assertPureDiagonalPerspective(pDhGl);

		Matrix4f rCam = new Matrix4f()
			.rotateX((float) Math.toRadians(11f))
			.rotateY((float) Math.toRadians(-23f));
		Matrix4f bob = rigidBob();
		Matrix4f nausea = CameraEffects.distortion(0f, 1.0f, 1.0f, 27f, new Matrix4f());
		Matrix4f effects = CameraEffects.composeEffects(bob, nausea, new Matrix4f());
		Matrix4f gbufferMv = CameraEffects.composeModelView(effects, rCam, true, new Matrix4f());
		Matrix4f gbufferMvInv = new Matrix4f(gbufferMv).invert();

		// A seam point in player space, split into DH section offset + local vertex.
		Vector3f vPlayer = new Vector3f(12f, 8f, -200f);
		Vector3f dhOffset = new Vector3f(10f, 0f, -180f);
		Vector3f vDhLocal = new Vector3f(vPlayer).sub(dhOffset);

		Matrix4f dhDrawMv = new Matrix4f(gbufferMv).translate(dhOffset);
		Matrix4f vanillaGameProjGl = CameraEffects.composeGameProjection(pGl, effects, true, new Matrix4f());
		Matrix4f vanillaGameProjRevZ = toReversedZeroToOne(vanillaGameProjGl);

		// 1. Verify toReversedZeroToOne(P_gl * E) == D_rev * (P_gl * E) across all 4 columns.
		Matrix4f dRev = new Matrix4f()
			.m22(-0.5f)
			.m32(0.5f);
		Matrix4f expectedRevZGameProj = new Matrix4f(dRev).mul(vanillaGameProjGl);
		assertMatrixEquals(expectedRevZGameProj, vanillaGameProjRevZ, 1e-6f);

		// 2. Near terrain, DH terrain, and vanilla game-variant draws all project to the exact same NDC (x, y).
		Vector3f ndcNear = projectNdc(pGl, gbufferMv, vPlayer);
		Vector3f ndcDh = projectNdc(pDhGl, dhDrawMv, vDhLocal);
		Vector3f ndcVanilla = projectNdc(vanillaGameProjRevZ, rCam, vPlayer);
		Vector3f ndcUnbobbed = projectNdc(pGl, rCam, vPlayer);

		assertEquals(ndcNear.x, ndcDh.x, 1e-5f, "near vs DH NDC x");
		assertEquals(ndcNear.y, ndcDh.y, 1e-5f, "near vs DH NDC y");
		assertEquals(ndcNear.x, ndcVanilla.x, 1e-5f, "near vs vanilla fallback NDC x");
		assertEquals(ndcNear.y, ndcVanilla.y, 1e-5f, "near vs vanilla fallback NDC y");
		// Premise check: effects must actually move the projected pixel significantly.
		assertTrue(Math.hypot(ndcNear.x - ndcUnbobbed.x, ndcNear.y - ndcUnbobbed.y) > 0.02,
			"premise: simultaneous bob and nausea must move NDC noticeably");

		// 3. projMAD view-space reconstruction from depth stays accurate (< 1e-4) for both near and DH:
		// verify float32 DH seam point, float32 near point (where float32 depth ULP is tiny), exact equality of projMAD
		// to full inverse projection at the -200 seam (zero off-diagonal loss), and double-precision seam accuracy.
		Vector3f trueView = gbufferMv.transformPosition(new Vector3f(vPlayer));
		Matrix4f pGlInv = new Matrix4f(pGl).invert();
		Matrix4f pDhGlInv = new Matrix4f(pDhGl).invert();
		Vector3f reconNear = projMadViewPos(pGlInv, ndcNear);
		Vector3f fullUnprojNear = unprojectFull(pGlInv, ndcNear);
		Vector3f reconDh = projMadViewPos(pDhGlInv, ndcDh);
		Vector3f fullUnprojDh = unprojectFull(pDhGlInv, ndcDh);
		assertEquals(0f, reconNear.distance(fullUnprojNear), 1e-5f, "near projMAD must match full P_gl^-1 with zero off-diagonal error");
		assertEquals(0f, reconDh.distance(fullUnprojDh), 1e-5f, "DH projMAD must match full P_dh_gl^-1 with zero off-diagonal error");
		assertEquals(0f, reconDh.distance(trueView), 5e-4f, "float32 DH projMAD within 2 depth ULPs at -200");

		Vector3f vClose = new Vector3f(2.5f, 1.5f, -10f);
		Vector3f trueCloseView = gbufferMv.transformPosition(new Vector3f(vClose));
		Vector3f reconClose = projMadViewPos(pGlInv, projectNdc(pGl, gbufferMv, vClose));
		assertEquals(0f, reconClose.distance(trueCloseView), 1e-4f, "near projMAD view-space error");

		// Double-precision check at the -200 seam eliminates float32 depth quantization: both near and DH projMAD are exact.
		Matrix4d pGlD = new Matrix4d().setPerspective(Math.toRadians(70.0), aspect, near, far);
		Matrix4d pDhGlD = new Matrix4d().setPerspective(Math.toRadians(70.0), aspect, dhNear, dhFar);
		Matrix4d mvD = new Matrix4d(gbufferMv);
		Vector3d trueSeamD = mvD.transformPosition(new Vector3d(vPlayer));
		Vector4d clipD = new Vector4d(trueSeamD, 1.0).mul(pGlD);
		Vector3d ndcD = new Vector3d(clipD.x / clipD.w, clipD.y / clipD.w, clipD.z / clipD.w);
		Vector4d clipDhD = new Vector4d(trueSeamD, 1.0).mul(pDhGlD);
		Vector3d ndcDhD = new Vector3d(clipDhD.x / clipDhD.w, clipDhD.y / clipDhD.w, clipDhD.z / clipDhD.w);
		assertEquals(0.0, projMadViewPos(new Matrix4d(pGlD).invert(), ndcD).distance(trueSeamD), 1e-6,
			"double-precision near projMAD at -200 seam");
		assertEquals(0.0, projMadViewPos(new Matrix4d(pDhGlD).invert(), ndcDhD).distance(trueSeamD), 1e-6,
			"double-precision DH projMAD at -200 seam");

		// Contrast check: putting E into P_gl breaks diagonal projMAD by tens of blocks.
		Matrix4f pollutedProjInv = new Matrix4f(vanillaGameProjGl).invert();
		Vector3f brokenRecon = projMadViewPos(pollutedProjInv, ndcNear);
		assertTrue(brokenRecon.distance(trueView) > 10f,
			"premise: putting E into gbufferProjection must break projMAD (got err=" + brokenRecon.distance(trueView) + ")");

		// 4. gbufferModelViewInverse * gl_ModelViewMatrix * v is invariant under B and N.
		Vector3f playerFromNear = gbufferMvInv.transformPosition(gbufferMv.transformPosition(new Vector3f(vPlayer)));
		Vector3f playerFromDh = gbufferMvInv.transformPosition(dhDrawMv.transformPosition(new Vector3f(vDhLocal)));
		assertEquals(0f, playerFromNear.distance(vPlayer), 1e-4f, "near world invariance");
		assertEquals(0f, playerFromDh.distance(vPlayer), 1e-4f, "DH world invariance");
	}

	/** Realistic rigid {@code bobHurt * bobView} transform (XY translation + roll/pitch tilt, zero Z translation). */
	private static Matrix4f rigidBob() {
		return new Matrix4f()
			.rotateZ((float) Math.toRadians(2.4f))
			.translate(0.05f, -0.06f, 0f)
			.rotateZ((float) Math.toRadians(1.8f))
			.rotateX((float) Math.toRadians(3.1f));
	}

	/** OpenGL-to-reversed-zero-to-one conversion matching {@code GbufferDelegate.toReversedZeroToOne} on all 4 columns. */
	private static Matrix4f toReversedZeroToOne(Matrix4f openGl) {
		float[] m = new float[16];
		openGl.get(m);
		for (int c = 0; c < 4; c++) {
			m[4 * c + 2] = 0.5f * (m[4 * c + 3] - m[4 * c + 2]);
		}
		return new Matrix4f().set(m);
	}

	private static Vector3f projectNdc(Matrix4f proj, Matrix4f mv, Vector3f point) {
		Vector4f clip = new Vector4f(point, 1f).mul(mv).mul(proj);
		return new Vector3f(clip.x / clip.w, clip.y / clip.w, clip.z / clip.w);
	}

	/** Pack-standard diagonal {@code projMAD(invProj, ndc)} view-space reconstruction. */
	private static Vector3f projMadViewPos(Matrix4f invProj, Vector3f ndc) {
		float x = invProj.m00() * ndc.x + invProj.m30();
		float y = invProj.m11() * ndc.y + invProj.m31();
		float z = invProj.m22() * ndc.z + invProj.m32();
		float w = invProj.m23() * ndc.z + invProj.m33();
		return new Vector3f(x / w, y / w, z / w);
	}

	private static Vector3d projMadViewPos(Matrix4d invProj, Vector3d ndc) {
		double x = invProj.m00() * ndc.x + invProj.m30();
		double y = invProj.m11() * ndc.y + invProj.m31();
		double z = invProj.m22() * ndc.z + invProj.m32();
		double w = invProj.m23() * ndc.z + invProj.m33();
		return new Vector3d(x / w, y / w, z / w);
	}

	private static Vector3f unprojectFull(Matrix4f invProj, Vector3f ndc) {
		Vector4f v = new Vector4f(ndc, 1f).mul(invProj);
		return new Vector3f(v.x / v.w, v.y / v.w, v.z / v.w);
	}

	private static void assertPureDiagonalPerspective(Matrix4f m) {
		assertEquals(0f, m.m01(), 1e-7f);
		assertEquals(0f, m.m02(), 1e-7f);
		assertEquals(0f, m.m03(), 1e-7f);
		assertEquals(0f, m.m10(), 1e-7f);
		assertEquals(0f, m.m12(), 1e-7f);
		assertEquals(0f, m.m13(), 1e-7f);
		assertEquals(0f, m.m20(), 1e-7f);
		assertEquals(0f, m.m21(), 1e-7f);
		assertEquals(0f, m.m30(), 1e-7f);
		assertEquals(0f, m.m31(), 1e-7f);
		assertEquals(0f, m.m33(), 1e-7f);
	}

	private static void assertMatrixEquals(Matrix4f expected, Matrix4f actual, float tol) {
		for (int c = 0; c < 4; c++) {
			for (int r = 0; r < 4; r++) {
				assertEquals(expected.get(c, r), actual.get(c, r), tol, "element (" + c + "," + r + ")");
			}
		}
	}
}
