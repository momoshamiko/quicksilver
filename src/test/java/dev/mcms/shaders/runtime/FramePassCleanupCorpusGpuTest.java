// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.mcms.metal.MetalBridge;
import dev.mcms.shaders.metal.HeadlessGpu;
import dev.mcms.shaders.metal.translator.CorpusTranslatorTest;
import dev.mcms.shaders.pack.DimensionPrograms;
import dev.mcms.shaders.pack.PackModel;
import dev.mcms.shaders.pack.StandardMacros;
import dev.mcms.shaders.runtime.gbuffers.GbufferDelegate;
import dev.mcms.shaders.runtime.gbuffers.GbufferPhase;
import dev.mcms.shaders.runtime.gbuffers.GbufferPlans;
import dev.mcms.shaders.runtime.gbuffers.Horizon;
import dev.mcms.shaders.runtime.gbuffers.VertexLayoutRegistry;
import dev.mcms.shaders.runtime.shadow.ShadowTargets;
import dev.mcms.shaders.runtime.terrain.TerrainLayout;
import dev.mcms.shaders.runtime.uniforms.CustomUniforms;
import dev.mcms.shaders.runtime.uniforms.FrameUniforms;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Corpus GPU test for ADR 0014 on {@code ComplementaryReimagined_r5.9.3.zip}: compares {@link EngineFrame} and
 * {@link Engine#newTargets} with {@code framePassCleanup=false} vs {@code framePassCleanup=true} and prints +
 * asserts the exact before/after pass-consolidation statistics.
 */
@Tag("gpu")
@Tag("corpus")
class FramePassCleanupCorpusGpuTest {

	private static final String ZIP = "ComplementaryReimagined_r5.9.3.zip";
	private static final int RGBA8 = 70;
	private static final int W = 320, H = 180;

	@Test
	void complementaryReimaginedBeforeAndAfterFramePassCleanupStats() throws IOException {
		String corpus = System.getProperty("mcms.test.corpus");
		assumeTrue(corpus != null, "no corpus folder given");
		Path zip = Path.of(corpus, ZIP);
		assumeTrue(Files.isRegularFile(zip), zip + " is missing");

		PackModel model = CorpusTranslatorTest.loadModel(zip, StandardMacros.engine(), new Properties());
		DimensionPrograms overworld = GbufferBuildSupport.overworld(model);
		VertexLayoutRegistry.register(GbufferRoutingGpuTest.EXTENDED, TerrainLayout.layout(0), GbufferBuildSupport.TERRAIN_FACTS);
		try (HeadlessGpu gpu = new HeadlessGpu()) {
			long ctx = gpu.context();
			var gamePipelines = Engine.gamePipelines();
			DimensionSet set = DimensionSet.load(ctx, ZIP, model, overworld, CustomUniforms.of(model), RGBA8,
				overworld.union().colorFormats(), gamePipelines, Engine.COPIES_NOT_COMPILED);
			GbufferPlans plans = set.plans();
			assertNotNull(plans, "Complementary gbuffers plans must build");
			ShadowTargets shadow = ShadowTargets.of(overworld);
			EngineFrame.Gbuffers gbuffers = Engine.gbuffersOf(plans, phase -> { });
			Targets targetsBefore = Engine.newTargets(set, model, W, H, ctx, false, false);
			Targets targetsAfter = Engine.newTargets(set, model, W, H, ctx, false, true);
			GbufferDelegate delegate = new GbufferDelegate(plans, null);
			Horizon horizon = new Horizon(ctx, gamePipelines, plans.groups(GbufferPhase.SKY), new FrameUniforms());
			try (EngineFrame before = new EngineFrame(set, targetsBefore, shadow, 0L, 0L, 0L, (b, o) -> { },
					model.properties().flips(), model.properties().scales(), gbuffers, null, null, false);
					EngineFrame after = new EngineFrame(set, targetsAfter, shadow, 0L, 0L, 0L, (b, o) -> { },
					model.properties().flips(), model.properties().scales(), gbuffers, null, null, true)) {
				boolean horizonInline = horizon.canInline(delegate, after.skyTargets());
				StringBuilder perTarget = new StringBuilder();
				for (int t = 0; t < targetsAfter.count(); t++) {
					if (targetsAfter.made(t) && targetsAfter.clears(t)) {
						if (!perTarget.isEmpty()) {
							perTarget.append(", ");
						}
						perTarget.append("colortex").append(t).append('=')
							.append(after.needsReadClear(t) ? "both" : "write-only");
					}
				}
				System.out.printf(
					"[ADR-0014 ComplementaryReimagined_r5.9.3] "
						+ "clearChunks: %d -> %d | clearAttachments: %d -> %d | "
						+ "clearDepth1Needed: %s -> %s | clearDepth2Needed: %s -> %s | "
						+ "deferDepth0Clear: %s -> %s | "
						+ "depthWanted(1): %s -> %s (readsDepth(1)=%s) | "
						+ "depthWanted(2): %s -> %s (readsDepth(2)=%s) | "
						+ "horizonCanInline: %s | targets: [%s]%n",
					before.clearChunkCount(), after.clearChunkCount(),
					before.clearAttachmentCount(), after.clearAttachmentCount(),
					before.clearDepth1Needed(), after.clearDepth1Needed(),
					before.clearDepth2Needed(), after.clearDepth2Needed(),
					before.deferDepth0Clear(), after.deferDepth0Clear(),
					targetsBefore.depthWanted(1), targetsAfter.depthWanted(1), set.readsDepth(1),
					targetsBefore.depthWanted(2), targetsAfter.depthWanted(2), set.readsDepth(2),
					horizonInline, perTarget);

				// Before arm assertions (pre-ADR-0014 baseline on default options: 6 clearing targets x 2 sides = 12 handles).
				assertEquals(2, before.clearChunkCount(), "before: 6 clearing targets x 2 sides = 12 handles -> 2 chunks");
				assertEquals(12, before.clearAttachmentCount(), "before: 6 clearing targets x 2 sides = 12 handles");
				assertTrue(before.clearDepth1Needed(), "before: depthtex1 always cleared");
				assertTrue(before.clearDepth2Needed(), "before: depthtex2 always cleared");
				assertFalse(before.deferDepth0Clear(), "before: depthtex0 cleared in standalone pass");

				// After arm assertions (ADR 0014 active: colortex0/3/6/13 write-only + colortex8/12 both = 8 handles -> 1 chunk).
				assertEquals(1, after.clearChunkCount(), "after: clearing targets pack into 1 clear pass (<= 8 handles)");
				assertEquals(8, after.clearAttachmentCount(), "after: 4 write-only + 2 both-side targets = 8 handles");
				assertFalse(after.needsReadClear(0), "colortex0 must be write-only");
				assertFalse(after.needsReadClear(3), "colortex3 must be write-only");
				assertFalse(after.needsReadClear(6), "colortex6 must be write-only");
				assertFalse(after.needsReadClear(13), "colortex13 must be write-only");
				assertFalse(after.clearDepth1Needed(), "after: dead depthtex1 clear eliminated");
				assertFalse(after.clearDepth2Needed(), "after: dead depthtex2 clear eliminated");
				assertTrue(after.deferDepth0Clear(), "after: depthtex0 clear deferred into first redirected depth pass");
				assertTrue(set.readsDepth(1), "Complementary samples depthtex1");
				assertTrue(targetsAfter.depthWanted(1), "Complementary needs depthtex1 copy");
				assertFalse(set.readsDepth(2), "Complementary does not sample depthtex2 in built programs");
				assertFalse(targetsAfter.depthWanted(2), "after: unused depthtex2 not allocated");
				assertTrue(horizonInline, "Complementary sky_disc/gbuffers_skybasic must allow inline Horizon");
			} finally {
				horizon.close();
				delegate.close();
				targetsBefore.release();
				targetsAfter.release();
				for (CompiledProgram pass : set.passes()) {
					if (pass.pipeline() != 0L) {
						MetalBridge.release(pass.pipeline());
					}
					DimensionSet.releaseKernels(pass.kernels());
				}
				plans.close();
			}
		} finally {
			VertexLayoutRegistry.unregister(GbufferRoutingGpuTest.EXTENDED);
		}
	}
}
