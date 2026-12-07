// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.gbuffers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout.UniformDescription;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import dev.mcms.glsl.msl.ProgramRequest;
import dev.mcms.glsl.msl.ProgramTranslation;
import dev.mcms.metal.BackendPassHarness;
import dev.mcms.metal.MetalBridge;
import dev.mcms.metal.MetalHooks;
import dev.mcms.shaders.metal.HeadlessGpu;
import dev.mcms.shaders.metal.ShaderNative;
import dev.mcms.shaders.runtime.EngineSlots;
import dev.mcms.shaders.runtime.distant.DistantFrame;
import dev.mcms.shaders.runtime.uniforms.CameraEffects;
import dev.mcms.shaders.runtime.uniforms.FrameUniforms;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

/**
 * Verifies {@link GbufferDelegate} camera-effects handling across pack and game-variant draws (ADR 0012):
 * {@code drawThrough} left-multiplying {@code E} on {@code DynamicTransforms} and Sodium terrain (with exact
 * {@code modelViewMatrixInverse} and {@code normalMatrix} under non-orthogonal nausea {@code N}), B1 solid-hand
 * protection inside an open {@code applyCameraEffects=true} pass, shadow / DH / disabled pass exclusions,
 * {@code drawGame} composing {@code P_gl * E} before depth-range conversion only on world gbuffers passes, and B2
 * suspend/resume preservation across in-phase Distant Horizons water.
 */
@Tag("gpu")
final class GbufferCameraEffectsGpuTest {

	private static final int W = 16, H = 16;
	private static final int RGBA8 = 70;
	private static final float TOL = 1e-4f;

	private static final String MINIMAL_MSL = """
		#include <metal_stdlib>
		using namespace metal;
		struct VOut { float4 position [[position]]; };
		vertex VOut vs(uint vid [[vertex_id]]) {
			VOut o;
			o.position = float4(vid == 1 ? 3.0 : -1.0, vid == 2 ? 3.0 : -1.0, 0.5, 1.0);
			return o;
		}
		fragment float4 fs(VOut in [[stage_in]]) {
			return float4(1.0);
		}
		""";

	private record PackStub(long pso, GbufferPlans.DepthBinding depth, String program, PrologueFacts prologue)
			implements GbufferPlans.PackVariant {
		@Override
		public int group() {
			return 0;
		}

		@Override
		public long pipeline(boolean hasDepth) {
			return this.pso;
		}

		@Override
		public GbufferPlans.DepthBinding depth(boolean reversed) {
			return this.depth;
		}

		@Override
		public boolean cull() {
			return false;
		}

		@Override
		public boolean wireframe() {
			return false;
		}

		@Override
		public int primitive() {
			return MetalBridge.primitive(PrimitiveTopology.TRIANGLES);
		}

		@Override
		public float alphaTestRef() {
			return 0.1f;
		}

		@Override
		public boolean alphaTest() {
			return false;
		}

		@Override
		public List<ProgramRequest.TextureBinding> textures() {
			return List.of();
		}

		@Override
		public List<ProgramRequest.BufferBinding> buffers() {
			return List.of();
		}

		@Override
		public ProgramTranslation.Reflection reflection() {
			return new ProgramTranslation.Reflection(List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
				new ProgramTranslation.Reflection.Flags(false, false, false, false, false, false, false, false, false),
				new int[] {1, 1, 1}, 0, List.of(), List.of());
		}

		@Override
		public List<ProgramRequest.ImageBinding> images() {
			return List.of();
		}

		@Override
		public int perVertexIdSlot() {
			return -1;
		}

		@Override
		public int renderStage() {
			return 0;
		}

		@Override
		public int overlaySlot() {
			return -1;
		}
	}

	private record GameStub(GbufferPlans.DepthBinding depth) implements GbufferPlans.GameVariant {
		@Override
		public boolean ownPipeline() {
			return true;
		}

		@Override
		public @Nullable Object copy() {
			return null;
		}

		@Override
		public GbufferPlans.DepthBinding depth(boolean reversed) {
			return this.depth;
		}

		@Override
		public boolean cull() {
			return false;
		}

		@Override
		public boolean wireframe() {
			return false;
		}

		@Override
		public int primitive() {
			return MetalBridge.primitive(PrimitiveTopology.TRIANGLES);
		}
	}

	private static final class TestBindings implements GbufferDelegate.Bindings {
		final float[] projection;
		final float[] cameraEffects;
		@Nullable DistantFrame distantFrame;

		TestBindings(Matrix4f projection, Matrix4f cameraEffects) {
			this.projection = projection.get(new float[16]);
			this.cameraEffects = cameraEffects.get(new float[16]);
		}

		@Override
		public long @Nullable [] frameBlock(String program) {
			return null;
		}

		@Override
		public long @Nullable [] customBlock() {
			return null;
		}

		@Override
		public long @Nullable [] block(String name) {
			return null;
		}

		@Override
		public long texture(String colortexName, boolean write) {
			return 0;
		}

		@Override
		public long depth(String name) {
			return 0;
		}

		@Override
		public long noise() {
			return 0;
		}

		@Override
		public long defaultTexture(String name) {
			return 0;
		}

		@Override
		public @Nullable DistantFrame distantFrame() {
			return this.distantFrame;
		}

		@Override
		public void projection(float[] out) {
			System.arraycopy(this.projection, 0, out, 0, 16);
		}

		@Override
		public void cameraEffects(float[] out) {
			System.arraycopy(this.cameraEffects, 0, out, 0, 16);
		}
	}

	@Test
	void drawThroughAppliesCameraEffectsToDynamicTransformsAndSodiumTerrainWithExactInverseAndNormal() {
		try (HeadlessGpu gpu = new HeadlessGpu(); Arena arena = Arena.ofConfined()) {
			long ctx = gpu.context();
			long enc = gpu.encoder();
			long pso = minimalPipeline(ctx);
			GbufferPlans.DepthBinding depth = depthBinding(ctx);
			long color = MetalBridge.newTexture(ctx, GpuFormat.RGBA8_UNORM, W, H, false);
			long depthTex = MetalBridge.newTexture(ctx, GpuFormat.D32_FLOAT, W, H, false);

			Matrix4f proj = perspectiveProj();
			Matrix4f effects = bobAndNausea();
			Matrix4f rawWorldMv = new Matrix4f()
				.rotateX((float) Math.toRadians(14f))
				.rotateY((float) Math.toRadians(-35f))
				.translate(4.5f, -1.25f, -18f);
			Matrix4f expectedMv = new Matrix4f(effects).mul(rawWorldMv);
			Matrix4f expectedInv = new Matrix4f(expectedMv).invert();
			Matrix3f expectedNormal = expectedMv.get3x3(new Matrix3f()).invert().transpose();

			GbufferDelegate delegate = new GbufferDelegate(GbufferPlans.forTest(Map.of()), new TestBindings(proj, effects));
			GpuBuffer transforms = dynamicTransformsBuffer(ctx, rawWorldMv);
			try {
				MetalBridge.renderBegin(enc, new long[] {color}, new float[][] {{0, 0, 0, 1}}, depthTex, true, 1.0f, W, H);
				delegate.begin(enc, true);
				delegate.applyCameraEffects(true);

				// 1. DynamicTransforms branch (entities, sky, clouds, weather, particles, Horizon).
				PackStub entityVariant = new PackStub(pso, depth, "gbuffers_entities", PrologueFacts.NONE);
				delegate.bindPack(enc, entityVariant, List.of("DynamicTransforms"));
				delegate.uniform(enc, "DynamicTransforms", transforms.slice());
				assertTrue(delegate.beforeDraw(enc));

				assertMatrixEquals(expectedMv, readMat4(delegate.drawScratchAddress() + GbufferDelegate.drawOffset("modelViewMatrix")), TOL);
				assertMatrixEquals(expectedInv, readMat4(delegate.drawScratchAddress() + GbufferDelegate.drawOffset("modelViewMatrixInverse")), TOL);
				Matrix3f actualNormal = readNormalMat3(delegate.drawScratchAddress() + GbufferDelegate.drawOffset("normalMatrix"));
				assertMatrix3Equals(expectedNormal, actualNormal, TOL);
				// Under non-orthogonal nausea N, normalMatrix is inverse-transpose (det != 1), not raw upper-3x3.
				assertTrue(Math.abs(actualNormal.determinant() - 1f) > 0.1f,
					"normalMatrix must reflect non-orthogonal inverse-transpose under nausea");
				assertMatrixEquals(proj, readMat4(delegate.drawScratchAddress() + GbufferDelegate.drawOffset("projectionMatrix")), 1e-6f);

				// 2. Sodium terrain branch (prologue.servesModelView() == true).
				Matrix4f sodiumViewRot = new Matrix4f().rotateX((float) Math.toRadians(8f)).rotateY((float) Math.toRadians(22f));
				Matrix4f expectedSodiumMv = new Matrix4f(effects).mul(sodiumViewRot);
				MemorySegment globals = arena.allocate(256, 16);
				writeMat4(globals, 64, sodiumViewRot);
				delegate.constantBytes(EngineSlots.SODIUM_GLOBALS, globals);
				PrologueFacts sodiumFacts = new PrologueFacts(EngineSlots.PUSH_CONSTANTS, 0, EngineSlots.SODIUM_GLOBALS, -1, 64);
				PackStub terrainVariant = new PackStub(pso, depth, "gbuffers_terrain", sodiumFacts);
				delegate.bindPack(enc, terrainVariant, List.of());
				assertTrue(delegate.beforeDraw(enc));
				assertMatrixEquals(expectedSodiumMv, readMat4(delegate.drawScratchAddress() + GbufferDelegate.drawOffset("modelViewMatrix")), TOL);
				assertMatrixEquals(new Matrix4f(expectedSodiumMv).invert(),
					readMat4(delegate.drawScratchAddress() + GbufferDelegate.drawOffset("modelViewMatrixInverse")), TOL);
				assertMatrix3Equals(expectedSodiumMv.get3x3(new Matrix3f()).invert().transpose(),
					readNormalMat3(delegate.drawScratchAddress() + GbufferDelegate.drawOffset("normalMatrix")), TOL);

				// With applyCameraEffects=false, Sodium terrain receives raw u_ModelViewMatrix.
				delegate.applyCameraEffects(false);
				assertTrue(delegate.beforeDraw(enc));
				assertMatrixEquals(sodiumViewRot, readMat4(delegate.drawScratchAddress() + GbufferDelegate.drawOffset("modelViewMatrix")), TOL);

				MetalBridge.endEncoders(enc);
				MetalBridge.commitAndWait(enc);
			} finally {
				delegate.close();
				MetalBridge.release(MetalBridge.bufferHandle(transforms));
				MetalBridge.release(pso);
				MetalBridge.release(color);
				MetalBridge.release(depthTex);
			}
		}
	}

	/**
	 * B1 regression test: solid hand draws inside the already-open {@code "Solid"} pass where
	 * {@code applyCameraEffects == true}, inside a {@code PassKind.HAND} window. Neither {@code drawThrough} nor
	 * {@code drawGame} may apply {@code cameraEffects} while {@code kind == HAND}.
	 */
	@Test
	void solidHandWindowInsideWorldPassDoesNotApplyCameraEffectsInPackOrGameDraws() {
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			long ctx = gpu.context();
			long enc = gpu.encoder();
			long pso = minimalPipeline(ctx);
			GbufferPlans.DepthBinding depth = depthBinding(ctx);
			long color = MetalBridge.newTexture(ctx, GpuFormat.RGBA8_UNORM, W, H, false);
			long depthTex = MetalBridge.newTexture(ctx, GpuFormat.D32_FLOAT, W, H, false);

			Matrix4f worldProj = perspectiveProj();
			Matrix4f handProj = new Matrix4f().setPerspective((float) Math.toRadians(55f), 16f / 9f, 0.05f, 128f);
			Matrix4f effects = bobAndNausea();
			Matrix4f handMv = new Matrix4f()
				.translate(0.04f, -0.05f, 0f)
				.rotateZ((float) Math.toRadians(2f))
				.translate(0.3f, -0.4f, -0.7f);
			Matrix4f doubleBobbed = new Matrix4f(effects).mul(handMv);
			assertFalse(handMv.equals(doubleBobbed, 1e-3f), "premise: cameraEffects must visibly alter handMv");

			GbufferDelegate delegate = new GbufferDelegate(GbufferPlans.forTest(Map.of()), new TestBindings(worldProj, effects));
			GpuBuffer transforms = dynamicTransformsBuffer(ctx, handMv);
			Object gameBackend = BackendPassHarness.pipelineWithStates("minecraft:pipeline/entity_solid",
				List.of(new UniformDescription("Projection", UniformType.UNIFORM_BUFFER)), pso, pso);
			try {
				MetalBridge.renderBegin(enc, new long[] {color}, new float[][] {{0, 0, 0, 1}}, depthTex, true, 1.0f, W, H);
				delegate.begin(enc, true);
				delegate.reversedDepth(false);
				delegate.applyCameraEffects(true); // Exact state left by EngineRedirector for "Solid".
				delegate.setHandProjection(handProj.get(new float[16]));

				PackStub handPack = new PackStub(pso, depth, "gbuffers_hand", PrologueFacts.NONE);
				GameStub handGame = new GameStub(depth);
				GbufferDelegate.Resolved resolved = delegate.resolve("minecraft:pipeline/entity_solid", null);

				delegate.passKind(PassKind.HAND, () -> {
					assertTrue(delegate.applyCameraEffects(), "premise: outer Solid pass still has applyCameraEffects=true");

					// Pack draw inside PassKind.HAND must NOT left-multiply cameraEffects.
					delegate.bindPack(enc, handPack, List.of("DynamicTransforms"));
					delegate.uniform(enc, "DynamicTransforms", transforms.slice());
					assertTrue(delegate.beforeDraw(enc));
					assertMatrixEquals(handMv,
						readMat4(delegate.drawScratchAddress() + GbufferDelegate.drawOffset("modelViewMatrix")), TOL);

					// Game-variant fallback draw inside PassKind.HAND must NOT right-multiply cameraEffects onto handProj.
					delegate.bindGame(enc, resolved, handGame, gameBackend, List.of("Projection"));
					assertTrue(delegate.beforeDraw(enc));
					float[] expectedHandProj = handProj.get(new float[16]);
					GbufferDelegate.toZeroToOne(expectedHandProj);
					assertMatrixEquals(new Matrix4f().set(expectedHandProj), readMat4(delegate.projectionScratchAddress()), TOL);
				});

				// Once PassKind.HAND closes, world draws in the same pass still receive cameraEffects.
				PackStub worldPack = new PackStub(pso, depth, "gbuffers_entities", PrologueFacts.NONE);
				delegate.bindPack(enc, worldPack, List.of("DynamicTransforms"));
				delegate.uniform(enc, "DynamicTransforms", transforms.slice());
				assertTrue(delegate.beforeDraw(enc));
				assertMatrixEquals(doubleBobbed,
					readMat4(delegate.drawScratchAddress() + GbufferDelegate.drawOffset("modelViewMatrix")), TOL);

				MetalBridge.endEncoders(enc);
				MetalBridge.commitAndWait(enc);
			} finally {
				delegate.close();
				MetalBridge.release(MetalBridge.bufferHandle(transforms));
				MetalBridge.release(pso);
				MetalBridge.release(color);
				MetalBridge.release(depthTex);
			}
		}
	}

	@Test
	void shadowDistantDisabledPassesAndGameVariantsHandleCameraEffectsPerAdr0012() {
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			long ctx = gpu.context();
			long enc = gpu.encoder();
			long pso = minimalPipeline(ctx);
			GbufferPlans.DepthBinding depth = depthBinding(ctx);
			long color = MetalBridge.newTexture(ctx, GpuFormat.RGBA8_UNORM, W, H, false);
			long depthTex = MetalBridge.newTexture(ctx, GpuFormat.D32_FLOAT, W, H, false);

			Matrix4f proj = perspectiveProj();
			Matrix4f effects = bobAndNausea();
			Matrix4f rawMv = new Matrix4f().rotateY((float) Math.toRadians(28f)).translate(1f, 2f, -10f);
			Matrix4f shadowMv = new Matrix4f().rotateX((float) Math.toRadians(45f));
			Matrix4f shadowProj = new Matrix4f().setOrtho(-128f, 128f, -128f, 128f, -128f, 128f);

			DistantFrame distantFrame = new DistantFrame();
			Matrix4f dhRevZ = new Matrix4f(proj);
			float[] dhRevZArr = dhRevZ.get(new float[16]);
			GbufferDelegate.toReversedZeroToOne(dhRevZArr);
			distantFrame.setProjection(new Matrix4f().set(dhRevZArr), 10f, 4096f, 2048);
			Matrix4f gbufferMv = new Matrix4f(effects).mul(new Matrix4f().rotateY((float) Math.toRadians(28f)));
			distantFrame.setViewRotation(gbufferMv);
			distantFrame.setDrawOffset(10f, 0f, -180f);

			TestBindings bindings = new TestBindings(proj, effects);
			bindings.distantFrame = distantFrame;
			GbufferDelegate delegate = new GbufferDelegate(GbufferPlans.forTest(Map.of()), bindings);
			GpuBuffer transforms = dynamicTransformsBuffer(ctx, rawMv);
			Object gameBackend = BackendPassHarness.pipelineWithStates("minecraft:pipeline/lines",
				List.of(new UniformDescription("Projection", UniformType.UNIFORM_BUFFER)), pso, pso);
			GbufferDelegate.Resolved resolved = delegate.resolve("minecraft:pipeline/lines", null);
			GameStub gameVariant = new GameStub(depth);

			try {
				MetalBridge.renderBegin(enc, new long[] {color}, new float[][] {{0, 0, 0, 1}}, depthTex, true, 1.0f, W, H);
				delegate.begin(enc, true);

				// 1. SHADOW: never applies cameraEffects (even if applyCameraEffects were true), in pack or game draw.
				delegate.shadowView(shadowMv, shadowProj);
				delegate.applyCameraEffects(true);
				delegate.reversedDepth(false);
				delegate.passKind(PassKind.SHADOW, () -> {
					PackStub shadowPack = new PackStub(pso, depth, "shadow", PrologueFacts.NONE);
					delegate.bindPack(enc, shadowPack, List.of("DynamicTransforms"));
					delegate.uniform(enc, "DynamicTransforms", transforms.slice());
					assertTrue(delegate.beforeDraw(enc));
					assertMatrixEquals(shadowMv,
						readMat4(delegate.drawScratchAddress() + GbufferDelegate.drawOffset("modelViewMatrix")), TOL);

					delegate.bindGame(enc, resolved, gameVariant, gameBackend, List.of("Projection"));
					assertTrue(delegate.beforeDraw(enc));
					float[] expectedShadowProj = shadowProj.get(new float[16]);
					GbufferDelegate.toZeroToOne(expectedShadowProj);
					assertMatrixEquals(new Matrix4f().set(expectedShadowProj), readMat4(delegate.projectionScratchAddress()), TOL);
				});

				// 2. Distant Horizons: uses distant.drawModelView() directly without re-applying cameraEffects.
				delegate.applyCameraEffects(true);
				PackStub dhPack = new PackStub(pso, depth, "dh_terrain", PrologueFacts.NONE);
				delegate.bindPack(enc, dhPack, List.of());
				assertTrue(delegate.beforeDraw(enc));
				Matrix4f expectedDhMv = new Matrix4f(gbufferMv).translate(10f, 0f, -180f);
				assertMatrixEquals(expectedDhMv,
					readMat4(delegate.drawScratchAddress() + GbufferDelegate.drawOffset("modelViewMatrix")), TOL);

				// 3. applyCameraEffects == false ("Screen effects" / "3d crosshair"): drawThrough leaves rawMv untouched.
				delegate.applyCameraEffects(false);
				PackStub hudPack = new PackStub(pso, depth, "gbuffers_basic", PrologueFacts.NONE);
				delegate.bindPack(enc, hudPack, List.of("DynamicTransforms"));
				delegate.uniform(enc, "DynamicTransforms", transforms.slice());
				assertTrue(delegate.beforeDraw(enc));
				assertMatrixEquals(rawMv,
					readMat4(delegate.drawScratchAddress() + GbufferDelegate.drawOffset("modelViewMatrix")), TOL);

				// 4. drawGame: composes P_gl * E before toZeroToOne / toReversedZeroToOne ONLY when GBUFFERS && applyCameraEffects.
				delegate.bindGame(enc, resolved, gameVariant, gameBackend, List.of("Projection"));

				// 4a. GBUFFERS + applyCameraEffects=true + reversed=false -> toZeroToOne(P_gl * E).
				delegate.applyCameraEffects(true);
				delegate.reversedDepth(false);
				assertTrue(delegate.beforeDraw(enc));
				float[] expectedForward = new Matrix4f(proj).mul(effects).get(new float[16]);
				GbufferDelegate.toZeroToOne(expectedForward);
				assertMatrixEquals(new Matrix4f().set(expectedForward), readMat4(delegate.projectionScratchAddress()), TOL);

				// 4b. GBUFFERS + applyCameraEffects=true + reversed=true ("Always on top features") -> toReversedZeroToOne(P_gl * E).
				delegate.reversedDepth(true);
				assertTrue(delegate.beforeDraw(enc));
				float[] expectedReversed = new Matrix4f(proj).mul(effects).get(new float[16]);
				GbufferDelegate.toReversedZeroToOne(expectedReversed);
				assertMatrixEquals(new Matrix4f().set(expectedReversed), readMat4(delegate.projectionScratchAddress()), TOL);

				// 4c. GBUFFERS + applyCameraEffects=false + reversed=true ("Screen effects", "3d crosshair") -> toReversedZeroToOne(P_gl).
				delegate.applyCameraEffects(false);
				assertTrue(delegate.beforeDraw(enc));
				float[] expectedHud = proj.get(new float[16]);
				GbufferDelegate.toReversedZeroToOne(expectedHud);
				assertMatrixEquals(new Matrix4f().set(expectedHud), readMat4(delegate.projectionScratchAddress()), TOL);

				MetalBridge.endEncoders(enc);
				MetalBridge.commitAndWait(enc);
			} finally {
				delegate.close();
				MetalBridge.release(MetalBridge.bufferHandle(transforms));
				MetalBridge.release(pso);
				MetalBridge.release(color);
				MetalBridge.release(depthTex);
			}
		}
	}

	/**
	 * B2 regression test: a suspended {@code "Solid"} pass ({@code applyCameraEffects == true}) runs an in-phase
	 * Distant Horizons water pass through {@link EngineRedirector#distantRedirect()} (which sets
	 * {@code applyCameraEffects = false}), then resumes and restores pass flags via {@link GbufferDelegate#savePassFlags}
	 * / {@link GbufferDelegate#restorePassFlags}; subsequent translucent draws must still apply {@code cameraEffects}.
	 */
	@Test
	void suspendedSolidPassPreservesApplyCameraEffectsAndReversedDepthAcrossInPhaseDistantWater() {
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			long ctx = gpu.context();
			CommandEncoderBackend encoder = (CommandEncoderBackend) BackendPassHarness.newEncoder(ctx);
			long enc = BackendPassHarness.encoderHandle(encoder);
			long pso = minimalPipeline(ctx);
			GbufferPlans.DepthBinding depth = depthBinding(ctx);
			long color = MetalBridge.newTexture(ctx, GpuFormat.RGBA8_UNORM, W, H, false);
			long depthTex = MetalBridge.newTexture(ctx, GpuFormat.D32_FLOAT, W, H, false);
			long dhDepthTex = MetalBridge.newTexture(ctx, GpuFormat.D32_FLOAT, W, H, false);

			Matrix4f proj = perspectiveProj();
			Matrix4f effects = bobAndNausea();
			Matrix4f translucentMv = new Matrix4f().rotateX((float) Math.toRadians(6f)).translate(0f, -2f, -15f);
			Matrix4f expectedTranslucentMv = new Matrix4f(effects).mul(translucentMv);

			GbufferDelegate delegate = new GbufferDelegate(GbufferPlans.forTest(Map.of()), new TestBindings(proj, effects));
			EngineRedirector redirector = new EngineRedirector((phase, group) -> group == 0 ? new long[] {color} : null,
				depthTex, dhDepthTex, W, H, null, delegate);
			GpuBuffer transforms = dynamicTransformsBuffer(ctx, translucentMv);
			Object suspension = MetalBridge.newPassSuspension();
			GbufferDelegate.install(delegate);
			MetalHooks.setRedirector(redirector);
			try {
				// 1. Open "Solid" pass through the real backend encoder + EngineRedirector.
				RenderPassDescriptor solidDesc = BackendPassHarness.passDescriptor(encoder, ctx, "Solid", W, H);
				redirector.mainColour(MetalBridge.viewHandle(solidDesc.colorAttachments().get(0).textureView()));
				encoder.createRenderPass(solidDesc);
				assertTrue(delegate.applyCameraEffects(), "Solid pass opens with applyCameraEffects=true");
				assertFalse(delegate.reversedDepth(), "Solid pass opens with reversedDepth=false");

				// 2. Suspend the open Solid pass (saving delegate pass flags, exactly as Engine.drawTransparentInPhase does).
				int savedFlags = delegate.savePassFlags();
				MetalBridge.suspendPass(encoder, suspension);

				// 3. Run in-phase Distant Horizons transparent pass: distantRedirect() sets applyCameraEffects=false.
				redirector.distantPass(true);
				RenderPassDescriptor dhDesc = BackendPassHarness.passDescriptor(encoder, ctx,
					EngineRedirector.DISTANT_TERRAIN_PASS, W, H);
				encoder.createRenderPass(dhDesc);
				assertFalse(delegate.applyCameraEffects(), "premise: DH water redirect sets applyCameraEffects=false");
				encoder.submitRenderPass();

				// 4. Resume the Solid pass: resumePass alone does NOT restore applyCameraEffects (confirming B2),
				// and restorePassFlags brings it back before translucent draws execute.
				MetalBridge.resumePass(encoder, suspension);
				assertFalse(delegate.applyCameraEffects(),
					"premise: without restorePassFlags, DH water left applyCameraEffects=false (B2)");
				delegate.restorePassFlags(savedFlags);
				assertTrue(delegate.applyCameraEffects(), "restorePassFlags restores applyCameraEffects=true");
				assertFalse(delegate.reversedDepth(), "restorePassFlags preserves reversedDepth=false");

				// 5. Reopen the native pass on translucent targets (as EngineFrame's phase split does) and verify a
				// subsequent translucent draw on the resumed pass receives E * translucentMv.
				MetalBridge.renderBegin(enc, new long[] {color}, null, depthTex, false, 1.0f, W, H);
				PackStub waterPack = new PackStub(pso, depth, "gbuffers_water", PrologueFacts.NONE);
				delegate.bindPack(enc, waterPack, List.of("DynamicTransforms"));
				delegate.uniform(enc, "DynamicTransforms", transforms.slice());
				assertTrue(delegate.beforeDraw(enc));
				assertMatrixEquals(expectedTranslucentMv,
					readMat4(delegate.drawScratchAddress() + GbufferDelegate.drawOffset("modelViewMatrix")), TOL);
				encoder.submitRenderPass();
				MetalBridge.endEncoders(enc);
				MetalBridge.commitAndWait(enc);

				// 6. Verify savePassFlags/restorePassFlags also preserves reversedDepth=true alongside applyCameraEffects=true.
				delegate.applyCameraEffects(true);
				delegate.reversedDepth(true);
				int savedBoth = delegate.savePassFlags();
				delegate.applyCameraEffects(false);
				delegate.reversedDepth(false);
				delegate.restorePassFlags(savedBoth);
				assertTrue(delegate.applyCameraEffects());
				assertTrue(delegate.reversedDepth());
			} finally {
				MetalHooks.setRedirector(null);
				GbufferDelegate.install(null);
				delegate.close();
				MetalBridge.release(MetalBridge.bufferHandle(transforms));
				MetalBridge.release(pso);
				MetalBridge.release(color);
				MetalBridge.release(depthTex);
				MetalBridge.release(dhDepthTex);
			}
		}
	}

	/** Switch-off arm end-to-end: {@code new FrameUniforms(false)} makes {@code GbufferDelegate} leave world draws un-bobbed. */
	@Test
	void switchOffArmFrameUniformsLeavesDelegatePackAndGameDrawsUnmodified() {
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			long ctx = gpu.context();
			long enc = gpu.encoder();
			long pso = minimalPipeline(ctx);
			GbufferPlans.DepthBinding depth = depthBinding(ctx);
			long color = MetalBridge.newTexture(ctx, GpuFormat.RGBA8_UNORM, W, H, false);
			long depthTex = MetalBridge.newTexture(ctx, GpuFormat.D32_FLOAT, W, H, false);

			Matrix4f viewRot = new Matrix4f().rotateX((float) Math.toRadians(10f));
			Matrix4f effects = bobAndNausea();
			FrameUniforms disabled = new FrameUniforms(false);
			disabled.update(GbufferFixtures.inputs(W, H, viewRot, 70f, 192f, effects));

			GbufferDelegate.Bindings bindings = new GbufferDelegate.Bindings() {
				@Override public long @Nullable [] frameBlock(String program) { return null; }
				@Override public long @Nullable [] customBlock() { return null; }
				@Override public long @Nullable [] block(String name) { return null; }
				@Override public long texture(String colortexName, boolean write) { return 0; }
				@Override public long depth(String name) { return 0; }
				@Override public long noise() { return 0; }
				@Override public long defaultTexture(String name) { return 0; }
				@Override public void projection(float[] out) { disabled.gbufferProjection(out); }
				@Override public void cameraEffects(float[] out) { disabled.cameraEffects(out); }
			};

			GbufferDelegate delegate = new GbufferDelegate(GbufferPlans.forTest(Map.of()), bindings);
			GpuBuffer transforms = dynamicTransformsBuffer(ctx, viewRot);
			Object gameBackend = BackendPassHarness.pipelineWithStates("minecraft:pipeline/lines",
				List.of(new UniformDescription("Projection", UniformType.UNIFORM_BUFFER)), pso, pso);
			GbufferDelegate.Resolved resolved = delegate.resolve("minecraft:pipeline/lines", null);

			try {
				MetalBridge.renderBegin(enc, new long[] {color}, new float[][] {{0, 0, 0, 1}}, depthTex, true, 1.0f, W, H);
				delegate.begin(enc, true);
				delegate.applyCameraEffects(true);
				delegate.reversedDepth(false);

				delegate.bindPack(enc, new PackStub(pso, depth, "gbuffers_entities", PrologueFacts.NONE), List.of("DynamicTransforms"));
				delegate.uniform(enc, "DynamicTransforms", transforms.slice());
				assertTrue(delegate.beforeDraw(enc));
				assertMatrixEquals(viewRot,
					readMat4(delegate.drawScratchAddress() + GbufferDelegate.drawOffset("modelViewMatrix")), TOL);

				delegate.bindGame(enc, resolved, new GameStub(depth), gameBackend, List.of("Projection"));
				assertTrue(delegate.beforeDraw(enc));
				float[] expectedProj = new float[16];
				disabled.gbufferProjection(expectedProj);
				GbufferDelegate.toZeroToOne(expectedProj);
				assertMatrixEquals(new Matrix4f().set(expectedProj), readMat4(delegate.projectionScratchAddress()), TOL);

				MetalBridge.endEncoders(enc);
				MetalBridge.commitAndWait(enc);
			} finally {
				delegate.close();
				MetalBridge.release(MetalBridge.bufferHandle(transforms));
				MetalBridge.release(pso);
				MetalBridge.release(color);
				MetalBridge.release(depthTex);
			}
		}
	}

	private static Matrix4f perspectiveProj() {
		return new Matrix4f().setPerspective((float) Math.toRadians(70f), 16f / 9f, 0.05f, 512f);
	}

	private static Matrix4f bobAndNausea() {
		Matrix4f bob = new Matrix4f()
			.translate(0.06f, -0.07f, 0f)
			.rotateZ((float) Math.toRadians(3.0f))
			.rotateX((float) Math.toRadians(2.5f));
		Matrix4f nausea = CameraEffects.distortion(0f, 1.0f, 1.0f, 32f, new Matrix4f());
		return CameraEffects.composeEffects(bob, nausea, new Matrix4f());
	}

	private static long minimalPipeline(long ctx) {
		ShaderNative.Compiled lib = ShaderNative.libraryNew(ctx, MINIMAL_MSL, ShaderNative.MSL_3_1, ShaderNative.MATH_PACKS, true);
		assertTrue(lib.ok(), "minimal library failed: " + lib.error());
		try {
			int[] descriptor = GbufferPlans.descriptorWords(GbufferPlans.vertexWords(0, List.of()), new int[] {0},
				new int[] {RGBA8}, Set.of(0), target -> null, MetalBridge.topologyClass(PrimitiveTopology.TRIANGLES), true);
			return MetalBridge.pipelineNew(ctx, lib.library(), "vs", lib.library(), "fs", descriptor);
		} finally {
			MetalBridge.release(lib.library());
		}
	}

	private static GbufferPlans.DepthBinding depthBinding(long ctx) {
		DepthStencilState flipped = GameDepth.flipped(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true));
		return new GbufferPlans.DepthBinding(
			MetalBridge.depthStateNew(ctx, MetalBridge.compareWord(flipped.depthTest()), flipped.writeDepth()), 0f, 0f);
	}

	private static GpuBuffer dynamicTransformsBuffer(long ctx, Matrix4f modelView) {
		GpuBuffer buffer = MetalBridge.newGpuBuffer(ctx, 160);
		long addr = MetalBridge.bufferAddress(buffer);
		float[] mv = modelView.get(new float[16]);
		for (int i = 0; i < 16; i++) {
			MemoryUtil.memPutFloat(addr + 4L * i, mv[i]);
			MemoryUtil.memPutFloat(addr + 64L + 4L * i, i % 5 == 0 ? 1f : 0f);
		}
		for (int i = 0; i < 4; i++) {
			MemoryUtil.memPutFloat(addr + 128L + 4L * i, 1f);
		}
		return buffer;
	}

	private static void writeMat4(MemorySegment seg, long offset, Matrix4f m) {
		float[] arr = m.get(new float[16]);
		for (int i = 0; i < 16; i++) {
			seg.set(ValueLayout.JAVA_FLOAT, offset + 4L * i, arr[i]);
		}
	}

	private static Matrix4f readMat4(long address) {
		float[] arr = new float[16];
		for (int i = 0; i < 16; i++) {
			arr[i] = MemoryUtil.memGetFloat(address + 4L * i);
		}
		return new Matrix4f().set(arr);
	}

	/** Reads a std140 mat3 (3 columns, each padded to 16 bytes) from native scratch. */
	private static Matrix3f readNormalMat3(long address) {
		Matrix3f out = new Matrix3f();
		for (int col = 0; col < 3; col++) {
			for (int row = 0; row < 3; row++) {
				out.set(col, row, MemoryUtil.memGetFloat(address + 16L * col + 4L * row));
			}
		}
		return out;
	}

	private static void assertMatrixEquals(Matrix4f expected, Matrix4f actual, float tol) {
		for (int c = 0; c < 4; c++) {
			for (int r = 0; r < 4; r++) {
				assertEquals(expected.get(c, r), actual.get(c, r), tol, "mat4(" + c + "," + r + ")");
			}
		}
	}

	private static void assertMatrix3Equals(Matrix3f expected, Matrix3f actual, float tol) {
		for (int c = 0; c < 3; c++) {
			for (int r = 0; r < 3; r++) {
				assertEquals(expected.get(c, r), actual.get(c, r), tol, "mat3(" + c + "," + r + ")");
			}
		}
	}
}
