// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import dev.mcms.metal.BackendPassHarness;
import dev.mcms.metal.MetalBridge;
import dev.mcms.metal.MetalHooks;
import dev.mcms.shaders.metal.HeadlessGpu;
import dev.mcms.shaders.metal.ShaderNative;
import dev.mcms.shaders.pack.PackModel;
import dev.mcms.shaders.pack.PackSource;
import dev.mcms.shaders.pack.StandardMacros;
import dev.mcms.shaders.pack.TargetUnion;
import dev.mcms.shaders.runtime.gbuffers.EngineRedirector;
import dev.mcms.shaders.runtime.gbuffers.GbufferDelegate;
import dev.mcms.shaders.runtime.gbuffers.GbufferPhase;
import dev.mcms.shaders.runtime.gbuffers.GbufferPlans;
import dev.mcms.shaders.runtime.gbuffers.Horizon;
import dev.mcms.shaders.runtime.gbuffers.PassKind;
import dev.mcms.shaders.runtime.gbuffers.PhaseTargets;
import dev.mcms.shaders.runtime.uniforms.CustomUniforms;
import dev.mcms.shaders.runtime.uniforms.FrameInputs;
import dev.mcms.shaders.runtime.uniforms.FrameUniforms;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Headless Metal GPU tests for ADR 0014 frame-head pass consolidation:
 * F3 (built-reflection depth gating vs comment/{@code #ifdef}-off mentions),
 * F1 (inlined {@link Horizon#drawInOpenPass} pixel parity and splitter preservation),
 * F4 ({@code depth0ClearPending} folding into {@link EngineRedirector} and safety flushes),
 * and F2/F5 ({@code !phaseRan} safety clears in {@link EngineFrame#compositeHook}).
 */
@Tag("gpu")
class FramePassCleanupGpuTest {

	private static final int W = 32, H = 24;
	private static final int RGBA8 = 70;
	private static final int RT_READ = ShaderNative.USAGE_SHADER_READ | ShaderNative.USAGE_RENDER_TARGET;

	private static final String FULLSCREEN_VSH = """
		#version 130
		varying vec2 texcoord;
		void main() {
			texcoord = gl_MultiTexCoord0.xy;
			gl_Position = ftransform();
		}
		""";

	private static final String SKY_VSH = """
		#version 130
		varying vec4 color;
		void main() {
			color = gl_Color;
			gl_Position = ftransform();
		}
		""";

	private static final String SKY_FSH = """
		#version 130
		/* DRAWBUFFERS:01 */
		varying vec4 color;
		void main() {
			gl_FragData[0] = vec4(color.rgb, 1.0);
			gl_FragData[1] = vec4(0.25, 0.5, 0.75, 1.0);
		}
		""";

	private static final String TERRAIN_VSH = """
		#version 130
		void main() {
			gl_Position = ftransform();
		}
		""";

	private static final String TERRAIN_FSH = """
		#version 130
		/* DRAWBUFFERS:01 */
		void main() {
			gl_FragData[0] = vec4(0.2, 0.4, 0.6, 1.0);
			gl_FragData[1] = vec4(0.1, 0.3, 0.5, 1.0);
		}
		""";

	private static final EngineFrame.PassBlocks NULL_BLOCKS = new EngineFrame.PassBlocks() {
		@Override
		public long @Nullable [] frameBlock(String program) {
			return null;
		}

		@Override
		public long @Nullable [] customBlock() {
			return null;
		}
	};

	private static PackModel loadPack(Path dir) throws Exception {
		try (PackSource source = PackSource.open(dir)) {
			return PackModel.load(source, StandardMacros.engine(), "en_us", new Properties());
		}
	}

	private static void releaseSet(DimensionSet set) {
		for (CompiledProgram pass : set.passes()) {
			if (pass.pipeline() != 0L) {
				MetalBridge.release(pass.pipeline());
			}
			DimensionSet.releaseKernels(pass.kernels());
		}
		if (set.plans() != null) {
			set.plans().close();
		}
	}

	// ---------------------------------------------------------------- F3: reflection-based depth gating

	@Test
	void commentedAndIfdefOffDepthtex1DoesNotAllocateDepthCopyWhenCleanupEnabled(@TempDir Path dir) throws Exception {
		Path shaders = Files.createDirectories(dir.resolve("shaders"));
		Files.writeString(shaders.resolve("composite.vsh"), FULLSCREEN_VSH);
		Files.writeString(shaders.resolve("composite.fsh"), """
			#version 130
			// Mention depthtex1 and depthtex2 in a comment only.
			uniform sampler2D colortex0;
			#ifdef UNDEFINED_FEATURE_FLAG
			uniform sampler2D depthtex1;
			#endif
			varying vec2 texcoord;
			void main() {
				vec4 c = texture2D(colortex0, texcoord);
				#ifdef UNDEFINED_FEATURE_FLAG
				c.r += texture2D(depthtex1, texcoord).r;
				#endif
				gl_FragData[0] = c;
			}
			""");
		Files.writeString(shaders.resolve("final.vsh"), FULLSCREEN_VSH);
		Files.writeString(shaders.resolve("final.fsh"), """
			#version 130
			uniform sampler2D colortex0;
			varying vec2 texcoord;
			void main() {
				gl_FragColor = texture2D(colortex0, texcoord);
			}
			""");
		PackModel model = loadPack(dir);
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			long ctx = gpu.context();
			DimensionSet set = DimensionSet.load(ctx, "f3-comment-ifdef", model, model.rootFolder(),
				CustomUniforms.of(model), RGBA8, model.rootFolder().union().colorFormats(),
				Engine.gamePipelines(), Engine.COPIES_NOT_COMPILED);
			try {
				assertEquals(0, set.absent(), "every program builds: " + set.notes());
				assertFalse(set.readsDepth(1), "comment/#ifdef-off depthtex1 must not count as read");
				assertFalse(set.readsDepth(2), "commented depthtex2 must not count as read");

				Targets clean = Engine.newTargets(set, model, W, H, ctx, false, true);
				Targets legacy = Engine.newTargets(set, model, W, H, ctx, false, false);
				try {
					assertFalse(clean.depthWanted(1), "cleanup=true skips unused depthtex1 allocation");
					assertFalse(clean.depthWanted(2), "cleanup=true skips unused depthtex2 allocation");
					assertTrue(legacy.depthWanted(1), "cleanup=false preserves regex depthtex1 allocation");
					assertTrue(legacy.depthWanted(2), "cleanup=false preserves regex depthtex2 allocation");
				} finally {
					clean.release();
					legacy.release();
				}
			} finally {
				releaseSet(set);
			}
		}
	}

	@Test
	void combinedGlintOverlayDepthtex1ReadIsIncludedInDepthReadMasks(@TempDir Path dir) throws Exception {
		Path shaders = Files.createDirectories(dir.resolve("shaders"));
		String vsh = """
			#version 130
			varying vec2 texcoord;
			void main() {
				texcoord = gl_MultiTexCoord0.xy;
				gl_Position = ftransform();
			}
			""";
		Files.writeString(shaders.resolve("gbuffers_entities.vsh"), vsh);
		Files.writeString(shaders.resolve("gbuffers_entities.fsh"), """
			#version 130
			/* DRAWBUFFERS:0 */
			uniform sampler2D gtexture;
			varying vec2 texcoord;
			void main() {
				gl_FragData[0] = texture2D(gtexture, texcoord);
			}
			""");
		Files.writeString(shaders.resolve("gbuffers_armor_glint.vsh"), vsh);
		Files.writeString(shaders.resolve("gbuffers_armor_glint.fsh"), """
			#version 130
			/* DRAWBUFFERS:0 */
			uniform sampler2D gtexture;
			uniform sampler2D depthtex1;
			varying vec2 texcoord;
			void main() {
				float d = texture2D(depthtex1, texcoord).r;
				gl_FragData[0] = vec4(texture2D(gtexture, texcoord).rgb * d, 1.0);
			}
			""");
		PackModel model = loadPack(dir);
		List<RenderPipeline> combinedOnly = Engine.gamePipelines().stream()
			.filter(p -> "minecraft:pipeline/entity_armor_cutout_no_cull_glint".equals(p.getLocation().toString()))
			.toList();
		assertFalse(combinedOnly.isEmpty(), "combined glint pipeline must exist in gamePipelines");
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			long ctx = gpu.context();
			DimensionSet set = DimensionSet.load(ctx, "f3-glint-overlay-depth", model, model.rootFolder(),
				CustomUniforms.of(model), RGBA8, model.rootFolder().union().colorFormats(),
				combinedOnly, Engine.COPIES_NOT_COMPILED);
			try {
				assertEquals(0, set.absent(), "every program builds: " + set.notes());
				GbufferPlans plans = set.plans();
				assertNotNull(plans);
				GbufferPlans.Plan plan = plans.planOf("minecraft:pipeline/entity_armor_cutout_no_cull_glint");
				assertNotNull(plan);
				GbufferPlans.PackVariant base = plan.variant(PassKind.GBUFFERS, GbufferPhase.OPAQUE)
					instanceof GbufferPlans.PackVariant pv ? pv : null;
				assertNotNull(base, "combined glint pipeline must resolve to a PackVariant");
				assertEquals("gbuffers_entities", base.program());
				assertNotNull(base.glintOverlay(), "combined glint variant must carry a nested glintOverlay");
				assertEquals("gbuffers_armor_glint", base.glintOverlay().program());

				assertTrue((plans.depthReads(PassKind.GBUFFERS, GbufferPhase.OPAQUE) & (1 << 1)) != 0,
					"depthReads(GBUFFERS, OPAQUE) must include depthtex1 bit from nested glintOverlay");
				assertTrue(plans.readsDepth(1), "plans.readsDepth(1) must report true for glintOverlay depthtex1 read");
				assertTrue(set.readsDepth(1), "set.readsDepth(1) must report true for glintOverlay depthtex1 read");
				assertEquals(0, plans.depthReads(PassKind.GBUFFERS, GbufferPhase.OPAQUE) & (1 << 2),
					"depthReads must not set unused depthtex2 bit");
				assertFalse(plans.readsDepth(2), "plans.readsDepth(2) must remain false");
			} finally {
				releaseSet(set);
			}
		}
	}

	// ---------------------------------------------------------------- F1: Horizon inline pixel parity

	@Test
	void horizonDrawInOpenPassMatchesStandaloneHorizonPixelForPixel(@TempDir Path dir) throws Exception {
		Path shaders = Files.createDirectories(dir.resolve("shaders"));
		Files.writeString(shaders.resolve("gbuffers_skybasic.vsh"), SKY_VSH);
		Files.writeString(shaders.resolve("gbuffers_skybasic.fsh"), SKY_FSH);
		PackModel model = loadPack(dir);

		Matrix4f viewRotation = new Matrix4f().rotationX((float) Math.toRadians(28));
		FrameUniforms uniforms = new FrameUniforms();
		uniforms.update(new FrameInputs(
			W, H, 0.5f, 0, 100, 0, 0, 101.62, 0, 0f, 0f,
			0f, 1f, 0f, viewRotation, 70f, 192f, 12, 6000L, 0f, 0,
			0f, 0f, 0.47f, 0.65f, 0.92f, 0.75f, 0.84f, 0.95f, 10f, 100f,
			90f, 192f, 0, 15, 15, 1f,
			false, true, false, true, false, 0f, 0f, 0f,
			0f, 0f, 0, 0, 0, 0,
			false, false, true, false, false, false, false, false, false, false, false,
			true, false, false, false, false, false, 20f, 20f, 10f, 50f, 300f,
			300f, 20f, 20f, 2, 5, 0, 0.7f, 0f, 0f,
			192f, -64, 384, 384, false, true, 0f,
			0f, 0f, false, 0, 64, 210, 2026, 12,
			9, 12, 30, 15, 1000, 2000, new Matrix4f()));

		try (HeadlessGpu gpu = new HeadlessGpu()) {
			long ctx = gpu.context();
			long enc = gpu.encoder();
			List<Long> owned = new ArrayList<>();
			DimensionSet set = DimensionSet.load(ctx, "f1-horizon", model, model.rootFolder(),
				CustomUniforms.of(model), RGBA8, model.rootFolder().union().colorFormats(),
				Engine.gamePipelines(), Engine.COPIES_NOT_COMPILED);
			GbufferPlans plans = set.plans();
			assertNotNull(plans);
			PhaseTargets sky = PhaseTargets.single(plans.layout(GbufferPhase.SKY));

			Targets standaloneTargets = new Targets(set.dimension().union(), model.properties().bufferSizes(),
				set.usedTargets(), false, false, W, H, Targets.engineTextures(ctx), null);
			Targets inlineTargets = new Targets(set.dimension().union(), model.properties().bufferSizes(),
				set.usedTargets(), false, false, W, H, Targets.engineTextures(ctx), null);
			assertTrue(standaloneTargets.create());
			assertTrue(inlineTargets.create());

			long noise = Engine.makeNoise(ctx, 16);
			owned.add(noise);
			ByteBuffer blockBytes = ByteBuffer.allocate(FrameUniforms.size()).order(ByteOrder.LITTLE_ENDIAN);
			uniforms.write(blockBytes);
			blockBytes.rewind();
			long frameBuf = MetalBridge.newBuffer(ctx, blockBytes.remaining());
			owned.add(frameBuf);
			MemorySegment.ofAddress(MetalBridge.bufferContents(frameBuf)).reinterpret(blockBytes.remaining())
				.copyFrom(MemorySegment.ofBuffer(blockBytes));
			long[] frameSlice = {frameBuf, 0L};

			GbufferDelegate standaloneDelegate = new GbufferDelegate(plans, bindings(standaloneTargets, noise, frameSlice, uniforms));
			GbufferDelegate inlineDelegate = new GbufferDelegate(plans, bindings(inlineTargets, noise, frameSlice, uniforms));
			Horizon horizon = new Horizon(ctx, Engine.gamePipelines(), sky.groups().length, uniforms);
			try {
				assertTrue(horizon.canInline(inlineDelegate, sky), "sky_disc is depth-free and gbuffers_skybasic is on group 0");

				// Clear both target pairs to black + depth 1.0 before drawing.
				float[][] zeros = {{0f, 0f, 0f, 0f}, {0f, 0f, 0f, 0f}};
				MetalBridge.renderBegin(enc, new long[] {standaloneTargets.write(0), standaloneTargets.write(1)},
					zeros, 0, false, 0, W, H);
				MetalBridge.endEncoders(enc);

				// Path A: standalone Horizon.draw (color-only pass).
				horizon.draw(enc, standaloneDelegate, standaloneTargets, sky);
				MetalBridge.endEncoders(enc);

				// Path B: open depth-bearing Sky pass with clear depth=1.0, call Horizon.drawInOpenPass.
				long[] inlineColors = {inlineTargets.write(0), inlineTargets.write(1)};
				MetalBridge.renderBegin(enc, inlineColors, zeros, inlineTargets.depth(0), true, 1.0f, W, H);
				AtomicBoolean splitterUsed = new AtomicBoolean();
				inlineDelegate.phase(GbufferPhase.SKY);
				inlineDelegate.begin(enc, true, colours -> splitterUsed.set(true));
				horizon.drawInOpenPass(enc, inlineDelegate);
				// drawInOpenPass must not call delegate.end() or split the pass: phase stays SKY and no extra split occurred.
				assertEquals(GbufferPhase.SKY, inlineDelegate.phase());
				assertFalse(splitterUsed.get(), "inline horizon on group 0 must not trigger a group split");
				inlineDelegate.end(enc);
				MetalBridge.endEncoders(enc);
				MetalBridge.commitAndWait(enc);

				byte[] a0 = gpu.readTexture(standaloneTargets.write(0), 0, 0, W, H, 1, 4);
				byte[] b0 = gpu.readTexture(inlineTargets.write(0), 0, 0, W, H, 1, 4);
				byte[] a1 = gpu.readTexture(standaloneTargets.write(1), 0, 0, W, H, 1, 4);
				byte[] b1 = gpu.readTexture(inlineTargets.write(1), 0, 0, W, H, 1, 4);
				assertArrayEquals(a0, b0, "colortex0 from drawInOpenPass must match standalone Horizon.draw byte-for-byte");
				assertArrayEquals(a1, b1, "colortex1 from drawInOpenPass must match standalone Horizon.draw byte-for-byte");

				// Verify Horizon actually painted pixels below the horizon (non-vacuous parity check).
				int painted = 0;
				for (int i = 0; i < W * H; i++) {
					if ((a0[i * 4 + 3] & 0xff) == 255) {
						painted++;
					}
				}
				assertTrue(painted > W * H / 4, "expected horizon to paint pixels below the horizon, got " + painted);

				// Verify inline draw wrote no depth (depthtex0 stayed 1.0f everywhere).
				byte[] depthBytes = gpu.readTexture(inlineTargets.depth(0), 0, 0, W, H, 1, 4);
				ByteBuffer depthBuf = ByteBuffer.wrap(depthBytes).order(ByteOrder.LITTLE_ENDIAN);
				for (int i = 0; i < W * H; i++) {
					assertEquals(1.0f, depthBuf.getFloat(i * 4), 0f, "inline horizon must not write depthtex0 at texel " + i);
				}
			} finally {
				horizon.close();
				standaloneDelegate.close();
				inlineDelegate.close();
				standaloneTargets.release();
				inlineTargets.release();
				owned.forEach(MetalBridge::release);
				releaseSet(set);
			}
		}
	}

	// ---------------------------------------------------------------- F4: deferred depthtex0 clear & safety flushes

	@Test
	void deferredDepth0ClearFoldsIntoFirstDepthRedirectAndFlushesSafelyWhenNoDepthPassOpens(@TempDir Path dir) throws Exception {
		Path shaders = Files.createDirectories(dir.resolve("shaders"));
		Files.writeString(shaders.resolve("gbuffers_terrain.vsh"), TERRAIN_VSH);
		Files.writeString(shaders.resolve("gbuffers_terrain.fsh"), TERRAIN_FSH);
		Files.writeString(shaders.resolve("final.vsh"), FULLSCREEN_VSH);
		Files.writeString(shaders.resolve("final.fsh"), """
			#version 130
			uniform sampler2D colortex0;
			varying vec2 texcoord;
			void main() {
				gl_FragColor = texture2D(colortex0, texcoord);
			}
			""");
		PackModel model = loadPack(dir);

		try (HeadlessGpu gpu = new HeadlessGpu()) {
			long ctx = gpu.context();
			long enc = gpu.encoder();
			DimensionSet set = DimensionSet.load(ctx, "f4-defer", model, model.rootFolder(),
				CustomUniforms.of(model), RGBA8, model.rootFolder().union().colorFormats(),
				Engine.gamePipelines(), Engine.COPIES_NOT_COMPILED);
			GbufferPlans plans = set.plans();
			assertNotNull(plans);
			Targets targets = Engine.newTargets(set, model, W, H, ctx, false, true);
			assertTrue(targets.create());
			long noise = Engine.makeNoise(ctx, 16);
			long copy = Engine.copyPipeline(ctx, targets.format(0));
			long finalCopy = Engine.copyPipeline(ctx, RGBA8);
			long main = ShaderNative.textureNew(ctx, RGBA8, ShaderNative.TYPE_2D, W, H, 1, 1, RT_READ,
				ShaderNative.STORAGE_PRIVATE);
			long passBuf = MetalBridge.newBuffer(ctx, 512);

			EngineFrame.Gbuffers gbuffers = new EngineFrame.Gbuffers(
				PhaseTargets.single(plans.layout(GbufferPhase.SKY)),
				PhaseTargets.single(plans.layout(GbufferPhase.OPAQUE)),
				PhaseTargets.single(plans.layout(GbufferPhase.TRANSLUCENT)),
				true, p -> { }, null);
			EngineFrame frame = new EngineFrame(set, targets, null, noise, copy, finalCopy, (b, o) -> {
				o[0] = passBuf;
				o[1] = 0L;
			}, model.properties().flips(), model.properties().scales(), gbuffers, null, null, true);

			CommandEncoderBackend encoder = (CommandEncoderBackend) BackendPassHarness.newEncoder(ctx);
			GbufferDelegate delegate = new GbufferDelegate(plans, null);
			EngineRedirector.PhaseColours phaseColours = new EngineRedirector.PhaseColours() {
				private final long[] handles = {targets.write(0)};

				@Override
				public long @Nullable [] colours(GbufferPhase phase, int group) {
					return group == 0 ? this.handles : null;
				}

				@Override
				public boolean takeDepth0Clear() {
					return targets.takeDepth0Clear();
				}
			};
			EngineRedirector redirectorOn = new EngineRedirector(phaseColours, targets.depth(0), 0L, W, H, null, delegate, true);
			EngineRedirector redirectorOff = new EngineRedirector(phaseColours, targets.depth(0), 0L, W, H, null, delegate, false);
			GbufferDelegate.install(delegate);
			try {
				assertTrue(frame.deferDepth0Clear(), "world pack with no pre-main depthtex0 reader must defer depthtex0 clear");

				// 1. clearHook with active backend encoder arms depth0ClearPending; endFrameHead MUST NOT clear it.
				frame.clearHook(enc, encoder, targets, NULL_BLOCKS);
				assertTrue(targets.depth0ClearPending(), "clearHook must arm depth0ClearPending");
				frame.endFrameHead();
				assertTrue(targets.depth0ClearPending(), "endFrameHead must never clear depth0ClearPending");

				// 2. Redirector with cleanup=false does NOT consume depth0ClearPending and returns NO_CLEAR.
				RenderPassDescriptor skyDesc = BackendPassHarness.passDescriptor(encoder, ctx, "Sky", W, H);
				long mainView = MetalBridge.viewHandle(skyDesc.attachments().get(0).textureView());
				redirectorOff.mainColour(mainView);
				MetalHooks.Redirect offRedirect = redirectorOff.redirect(skyDesc);
				assertNotNull(offRedirect);
				assertTrue(Float.isNaN(offRedirect.depthClear()), "cleanup=false redirector must keep NO_CLEAR");
				assertTrue(targets.depth0ClearPending(), "cleanup=false redirector must not consume pending clear");

				// 3. Redirector with cleanup=true consumes depth0ClearPending on first depth pass (depthClear=1.0f),
				//    and subsequent depth passes get NO_CLEAR.
				redirectorOn.mainColour(mainView);
				MetalHooks.Redirect first = redirectorOn.redirect(skyDesc);
				assertNotNull(first);
				assertEquals(1.0f, first.depthClear(), 0f, "first redirected depth pass must receive depthClear=1.0f");
				assertFalse(targets.depth0ClearPending(), "first redirected depth pass must consume depth0ClearPending");

				RenderPassDescriptor solidDesc = BackendPassHarness.passDescriptor(encoder, ctx, "Solid", W, H);
				redirectorOn.mainColour(MetalBridge.viewHandle(solidDesc.attachments().get(0).textureView()));
				MetalHooks.Redirect second = redirectorOn.redirect(solidDesc);
				assertNotNull(second);
				assertTrue(Float.isNaN(second.depthClear()), "second redirected depth pass must return NO_CLEAR");

				// 4. Safety flush in phaseHook when no depth pass opened: pre-fill depthtex0 to 0.25f, arm, run phaseHook -> 1.0f.
				MetalBridge.renderBegin(enc, new long[0], null, targets.depth(0), true, 0.25f, W, H);
				MetalBridge.endEncoders(enc);
				targets.armDepth0Clear();
				frame.phaseHook(enc, null, targets, NULL_BLOCKS, null, null);
				MetalBridge.endEncoders(enc);
				MetalBridge.commitAndWait(enc);
				assertFalse(targets.depth0ClearPending(), "phaseHook must flush pending depthtex0 clear");
				assertDepthAll(gpu, targets.depth(0), 1.0f, "phaseHook flushed depthtex0");

				// 5. Safety flush in compositeHook when neither depth pass nor phaseHook ran: pre-fill 0.25f, arm, run compositeHook -> 1.0f.
				MetalBridge.renderBegin(enc, new long[0], null, targets.depth(0), true, 0.25f, W, H);
				MetalBridge.endEncoders(enc);
				targets.armDepth0Clear();
				EngineFrame.Main mainColour = new EngineFrame.Main();
				mainColour.set(main, RGBA8, W, H, null);
				frame.compositeHook(enc, null, targets, mainColour, NULL_BLOCKS);
				MetalBridge.commitAndWait(enc);
				assertFalse(targets.depth0ClearPending(), "compositeHook must flush pending depthtex0 clear");
				assertDepthAll(gpu, targets.depth(0), 1.0f, "compositeHook flushed depthtex0");
			} finally {
				GbufferDelegate.install(null);
				delegate.close();
				frame.close();
				targets.release();
				MetalBridge.release(noise);
				MetalBridge.release(copy);
				MetalBridge.release(finalCopy);
				MetalBridge.release(main);
				MetalBridge.release(passBuf);
				releaseSet(set);
			}
		}
	}

	@Test
	void preparePassWithUnknownSamplerDisablesDeferredDepth0Clear(@TempDir Path dir) throws Exception {
		Path shaders = Files.createDirectories(dir.resolve("shaders"));
		Files.writeString(shaders.resolve("prepare.vsh"), FULLSCREEN_VSH);
		Files.writeString(shaders.resolve("prepare.fsh"), """
			#version 130
			uniform sampler2D unknownSamplerFallback;
			varying vec2 texcoord;
			void main() {
				gl_FragData[0] = texture2D(unknownSamplerFallback, texcoord);
			}
			""");
		Files.writeString(shaders.resolve("gbuffers_terrain.vsh"), TERRAIN_VSH);
		Files.writeString(shaders.resolve("gbuffers_terrain.fsh"), TERRAIN_FSH);
		Files.writeString(shaders.resolve("final.vsh"), FULLSCREEN_VSH);
		Files.writeString(shaders.resolve("final.fsh"), """
			#version 130
			uniform sampler2D colortex0;
			varying vec2 texcoord;
			void main() {
				gl_FragColor = texture2D(colortex0, texcoord);
			}
			""");
		PackModel model = loadPack(dir);
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			long ctx = gpu.context();
			DimensionSet set = DimensionSet.load(ctx, "f4-unknown-sampler", model, model.rootFolder(),
				CustomUniforms.of(model), RGBA8, model.rootFolder().union().colorFormats(),
				Engine.gamePipelines(), Engine.COPIES_NOT_COMPILED);
			GbufferPlans plans = set.plans();
			assertNotNull(plans);
			assertNotNull(plans.stats());
			Targets targets = Engine.newTargets(set, model, W, H, ctx, false, true);
			assertTrue(targets.create());
			EngineFrame.Gbuffers gbuffers = new EngineFrame.Gbuffers(
				PhaseTargets.single(plans.layout(GbufferPhase.SKY)),
				PhaseTargets.single(plans.layout(GbufferPhase.OPAQUE)),
				PhaseTargets.single(plans.layout(GbufferPhase.TRANSLUCENT)),
				true, p -> { }, null);
			try (EngineFrame frame = new EngineFrame(set, targets, null, 0L, 0L, 0L, (b, o) -> { },
					model.properties().flips(), model.properties().scales(), gbuffers, null, null, true)) {
				assertFalse(frame.deferDepth0Clear(),
					"unknown sampler in prepare falls back to SOURCE_DEPTH0 and must disable deferDepth0Clear");
			} finally {
				targets.release();
				releaseSet(set);
			}
		}
	}

	// ---------------------------------------------------------------- F2 & F5: !phaseRan safety clears in compositeHook

	@Test
	void compositeHookClearsSkippedDepth1AndSkippedReadSideColorWhenPhaseHookDidNotRun(@TempDir Path dir) throws Exception {
		Path shaders = Files.createDirectories(dir.resolve("shaders"));
		Files.writeString(shaders.resolve("gbuffers_terrain.vsh"), TERRAIN_VSH);
		Files.writeString(shaders.resolve("gbuffers_terrain.fsh"), TERRAIN_FSH);
		Files.writeString(shaders.resolve("deferred.vsh"), FULLSCREEN_VSH);
		Files.writeString(shaders.resolve("deferred.fsh"), """
			#version 130
			/* DRAWBUFFERS:0 */
			uniform sampler2D colortex0;
			uniform sampler2D colortex1;
			varying vec2 texcoord;
			void main() {
				gl_FragData[0] = texture2D(colortex0, texcoord) * texture2D(colortex1, texcoord);
			}
			""");
		Files.writeString(shaders.resolve("composite.vsh"), FULLSCREEN_VSH);
		Files.writeString(shaders.resolve("composite.fsh"), """
			#version 130
			/* DRAWBUFFERS:0 */
			uniform sampler2D colortex0;
			uniform sampler2D colortex1;
			uniform sampler2D depthtex1;
			varying vec2 texcoord;
			void main() {
				gl_FragData[0] = texture2D(colortex0, texcoord) * texture2D(colortex1, texcoord) * texture2D(depthtex1, texcoord).r;
			}
			""");
		Files.writeString(shaders.resolve("final.vsh"), FULLSCREEN_VSH);
		Files.writeString(shaders.resolve("final.fsh"), """
			#version 130
			uniform sampler2D colortex0;
			varying vec2 texcoord;
			void main() {
				gl_FragColor = texture2D(colortex0, texcoord);
			}
			""");
		PackModel model = loadPack(dir);

		try (HeadlessGpu gpu = new HeadlessGpu()) {
			long ctx = gpu.context();
			long enc = gpu.encoder();
			DimensionSet set = DimensionSet.load(ctx, "f2-f5-safety", model, model.rootFolder(),
				CustomUniforms.of(model), RGBA8, model.rootFolder().union().colorFormats(),
				Engine.gamePipelines(), Engine.COPIES_NOT_COMPILED);
			GbufferPlans plans = set.plans();
			assertNotNull(plans);
			Targets targets = Engine.newTargets(set, model, W, H, ctx, false, true);
			assertTrue(targets.depthWanted(1), "composite samples depthtex1");
			assertTrue(targets.create());
			long noise = Engine.makeNoise(ctx, 16);
			long copy = Engine.copyPipeline(ctx, targets.format(0));
			long finalCopy = Engine.copyPipeline(ctx, RGBA8);
			long main = ShaderNative.textureNew(ctx, RGBA8, ShaderNative.TYPE_2D, W, H, 1, 1, RT_READ,
				ShaderNative.STORAGE_PRIVATE);
			long passBuf = MetalBridge.newBuffer(ctx, 512);

			EngineFrame.Gbuffers gbuffers = new EngineFrame.Gbuffers(
				PhaseTargets.single(plans.layout(GbufferPhase.SKY)),
				PhaseTargets.single(plans.layout(GbufferPhase.OPAQUE)),
				PhaseTargets.single(plans.layout(GbufferPhase.TRANSLUCENT)),
				true, p -> { }, null);
			EngineFrame frame = new EngineFrame(set, targets, null, noise, copy, finalCopy, (b, o) -> {
				o[0] = passBuf;
				o[1] = 0L;
			}, model.properties().flips(), model.properties().scales(), gbuffers, null, null, true);
			try {
				assertFalse(frame.clearDepth1Needed(), "no pre-copy program reads depthtex1 -> clearDepth1Needed must be false");
				assertFalse(frame.needsReadClear(1), "colortex1 is written in opaque and only read after flipBeforeDeferred -> write-only");

				// Seed depthtex1 to 0.25f and colortex1's READ side to sentinel magenta (colortex1 clears to white).
				long colortex1ReadBefore = targets.read(1);
				MetalBridge.renderBegin(enc, new long[0], null, targets.depth(1), true, 0.25f, W, H);
				MetalBridge.renderBegin(enc, new long[] {colortex1ReadBefore}, new float[][] {{0.8f, 0.2f, 0.4f, 1.0f}},
					0, false, 0, W, H);
				MetalBridge.endEncoders(enc);

				// Run clearHook: skips clearing depthtex1 and colortex1's read side.
				frame.clearHook(enc, null, targets, NULL_BLOCKS);
				MetalBridge.commitAndWait(enc);
				assertDepthAll(gpu, targets.depth(1), 0.25f, "clearHook must skip dead depthtex1 clear");
				byte[] readSideAfterClear = gpu.readTexture(colortex1ReadBefore, 0, 0, W, H, 1,
					HeadlessGpu.bytesPerPixel(targets.format(1)));
				// Non-white confirms clearHook skipped clearing read side of colortex1.
				assertFalse(isAllWhite(readSideAfterClear, targets.format(1)),
					"clearHook must skip clearing colortex1's dead read side");

				// Now skip phaseHook (phaseRan == false) and call compositeHook directly!
				EngineFrame.Main mainColour = new EngineFrame.Main();
				mainColour.set(main, RGBA8, W, H, null);
				frame.compositeHook(enc, null, targets, mainColour, NULL_BLOCKS);
				MetalBridge.commitAndWait(enc);

				// Safety clear in compositeHook must have cleared depthtex1 to 1.0f AND cleared colortex1ReadBefore to white!
				assertDepthAll(gpu, targets.depth(1), 1.0f, "compositeHook !phaseRan safety guard must clear depthtex1");
				byte[] readSideAfterComposite = gpu.readTexture(colortex1ReadBefore, 0, 0, W, H, 1,
					HeadlessGpu.bytesPerPixel(targets.format(1)));
				assertTrue(isAllWhite(readSideAfterComposite, targets.format(1)),
					"compositeHook !phaseRan safety guard must clear colortex1's skipped read side to white");
			} finally {
				frame.close();
				targets.release();
				MetalBridge.release(noise);
				MetalBridge.release(copy);
				MetalBridge.release(finalCopy);
				MetalBridge.release(main);
				MetalBridge.release(passBuf);
				releaseSet(set);
			}
		}
	}

	private static void assertDepthAll(HeadlessGpu gpu, long depthTexture, float expected, String label) {
		byte[] bytes = gpu.readTexture(depthTexture, 0, 0, W, H, 1, 4);
		ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
		for (int i = 0; i < W * H; i++) {
			assertEquals(expected, buf.getFloat(i * 4), 1e-5f, label + " at texel " + i);
		}
	}

	private static boolean isAllWhite(byte[] data, int format) {
		int bpp = HeadlessGpu.bytesPerPixel(format);
		if (bpp == 16) {
			// RGBA32Float (colortex1 default format)
			ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
			for (int i = 0; i < W * H * 4; i++) {
				if (Math.abs(buf.getFloat(i * 4) - 1.0f) > 1e-3f) {
					return false;
				}
			}
			return true;
		}
		for (byte b : data) {
			if ((b & 0xff) != 255) {
				return false;
			}
		}
		return true;
	}

	private static GbufferDelegate.Bindings bindings(Targets targets, long noise, long[] frameSlice,
			FrameUniforms uniforms) {
		return new GbufferDelegate.Bindings() {
			@Override
			public long[] frameBlock(String program) {
				return frameSlice;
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
				int index = ProgramRequests.targetIndex(colortexName);
				return index >= 0 && index < targets.count() ? write ? targets.write(index) : targets.read(index) : 0;
			}

			@Override
			public long depth(String name) {
				return switch (name) {
					case "depthtex1" -> targets.depth(1);
					case "depthtex2" -> targets.depth(2);
					default -> targets.depth(0);
				};
			}

			@Override
			public long noise() {
				return noise;
			}

			@Override
			public long defaultTexture(String name) {
				return 0;
			}

			@Override
			public void projection(float[] out) {
				uniforms.gbufferProjection(out);
			}

			@Override
			public void cameraEffects(float[] out) {
				uniforms.cameraEffects(out);
			}
		};
	}
}
