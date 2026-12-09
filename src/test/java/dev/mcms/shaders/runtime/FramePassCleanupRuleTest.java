// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.mcms.glsl.msl.ProgramRequest;
import dev.mcms.glsl.msl.ProgramTranslation;
import dev.mcms.shaders.pack.DimensionPrograms;
import dev.mcms.shaders.pack.ProgramCatalog.Phase;
import dev.mcms.shaders.pack.TargetUnion;
import dev.mcms.shaders.runtime.EngineFrame.PassEffect;
import dev.mcms.shaders.runtime.gbuffers.GbufferPlans;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Pure unit tests (no GPU required) for the ADR 0014 frame-head consolidation rules:
 * F2 ({@code clearDepth1Needed} / {@code clearDepth2Needed}), F4 ({@code deferDepth0Clear}),
 * F5 ({@code needsReadClear} ping-pong simulation and attachment-budget {@code <= 8} chunk packing),
 * and F8 ({@code ensurePassBlock} stamp and {@code -1} stub semantics).
 */
class FramePassCleanupRuleTest {

	// ---------------------------------------------------------------- F5: needsReadClear

	private static PassEffect readAndOverwritePass(boolean loadsOnWrite, boolean flips, boolean hasStorage, boolean skip) {
		return new PassEffect(true, skip, true, false, hasStorage, true, true, loadsOnWrite, flips);
	}

	private static PassEffect readOnlyPass() {
		return new PassEffect(true, false, true, false, false, true, false, false, false);
	}

	private static PassEffect writeOnlyPass(boolean loadsOnWrite, boolean flips, boolean hasStorage, boolean skip) {
		return new PassEffect(true, skip, true, false, hasStorage, false, true, loadsOnWrite, flips);
	}

	@Test
	void needsReadClearIsFalseWhenDeferredReadsSide0AndOverwritesSide1WithDontCare() {
		// Standard Complementary-style flow: cleared on write (side 0), flipped before deferred -> (read=0, write=1).
		// Deferred reads side 0 and overwrites side 1 with DONT_CARE (side1Clean becomes true), then flips.
		List<PassEffect> deferred = List.of(readAndOverwritePass(false, true, false, false));
		List<PassEffect> composite = List.of(readAndOverwritePass(true, true, false, false));
		assertFalse(EngineFrame.needsReadClear(
			true, true, true, true,
			false, false, false, true,
			deferred, false, false, false, false, composite));
	}

	@Test
	void needsReadClearIsFalseWhenTargetIsOnlyReadAfterFlipBeforeDeferred() {
		// Target written by opaque, flipped to side 0 before deferred, only ever sampled by deferred/composite/final.
		List<PassEffect> deferred = List.of(readOnlyPass());
		List<PassEffect> composite = List.of(readOnlyPass());
		assertFalse(EngineFrame.needsReadClear(
			true, true, true, true,
			false, false, false, true,
			deferred, false, false, false, false, composite));
	}

	@Test
	void needsReadClearRespectsGuardsForSwitchWorldClearAndBuiltPlans() {
		List<PassEffect> deferred = List.of(readOnlyPass());
		assertTrue(EngineFrame.needsReadClear(
			false, true, true, true,
			false, false, false, true,
			deferred, false, false, false, false, List.of()), "cleanup disabled");
		assertTrue(EngineFrame.needsReadClear(
			true, false, true, true,
			false, false, false, true,
			deferred, false, false, false, false, List.of()), "servesWorld false");
		assertTrue(EngineFrame.needsReadClear(
			true, true, false, true,
			false, false, false, true,
			deferred, false, false, false, false, List.of()), "clears false");
		assertTrue(EngineFrame.needsReadClear(
			true, true, true, false,
			false, false, false, true,
			deferred, false, false, false, false, List.of()), "plansBuilt false");
		assertTrue(EngineFrame.needsReadClear(
			true, true, true, true,
			true, false, false, true,
			deferred, false, false, false, false, List.of()), "pre-deferred reader");
		assertTrue(EngineFrame.needsReadClear(
			true, true, true, true,
			false, true, false, true,
			deferred, false, false, false, false, List.of()), "in primed");
		assertTrue(EngineFrame.needsReadClear(
			true, true, true, true,
			false, false, true, true,
			deferred, false, false, false, false, List.of()), "in feedbackOpaque");
		assertTrue(EngineFrame.needsReadClear(
			true, true, true, true,
			false, false, false, false,
			deferred, false, false, false, false, List.of()), "not in flipBeforeDeferred");
	}

	@Test
	void needsReadClearIsTrueWhenDeferredBlendsOrDiscardsIntoSide1() {
		// loadsOnWrite=true covers blend, discard, scale.<program>, partial viewport, and LOAD_OUTPUTS.
		List<PassEffect> deferred = List.of(readAndOverwritePass(true, true, false, false));
		assertTrue(EngineFrame.needsReadClear(
			true, true, true, true,
			false, false, false, true,
			deferred, false, false, false, false, List.of()),
			"blending or discarding into uncleared side 1 must keep the read clear");
	}

	@Test
	void needsReadClearIsTrueWhenStorageBufferPassWritesWhileSide1IsUnclean() {
		// A pass with storage buffers may be skipped at runtime by unboundStorage, so it cannot be relied on to clean side 1.
		List<PassEffect> deferred = List.of(readAndOverwritePass(false, true, true, false));
		assertTrue(EngineFrame.needsReadClear(
			true, true, true, true,
			false, false, false, true,
			deferred, false, false, false, false, List.of()),
			"storage-buffer pass writing while side1 is unclean must keep the read clear");

		// Once an earlier pass has already cleaned side 1, a later storage-buffer pass is safe.
		List<PassEffect> cleanedThenStorage = List.of(
			readAndOverwritePass(false, true, false, false),
			readAndOverwritePass(false, true, true, false));
		assertFalse(EngineFrame.needsReadClear(
			true, true, true, true,
			false, false, false, true,
			cleanedThenStorage, false, false, false, false, List.of()));
	}

	@Test
	void needsReadClearDoesNotLetSkippedPassCleanSide1() {
		// First deferred pass is plan.skip=true (dead output): it does NOT run and does NOT clean side 1.
		// Second deferred pass blends into side 1 -> must see side 1 still unclean and return true.
		List<PassEffect> deferred = List.of(
			writeOnlyPass(false, false, false, true),
			writeOnlyPass(true, false, false, false));
		assertTrue(EngineFrame.needsReadClear(
			true, true, true, true,
			false, false, false, true,
			deferred, false, false, false, false, List.of()),
			"skipped pass must not mark side 1 clean");
	}

	@Test
	void needsReadClearDoesNotLetFinalOutput0CleanSide1() {
		// Exercise EngineFrame.passEffectOf directly: final output 0 writes main.texture, NOT colortex0.
		// Deleting `if (finalPass && i == 0) continue;` in EngineFrame.passEffectOf must fail these assertions.
		ProgramTranslation.Reflection finalReflection = new ProgramTranslation.Reflection(
			List.of(),
			List.of(new ProgramTranslation.Reflection.ResourceUse("colortex0", 0, "texture2d<float>", "sample")),
			List.of(),
			List.of(),
			List.of(),
			List.of(
				new ProgramTranslation.Reflection.OutputUse("out0", 0, 0, 4),
				new ProgramTranslation.Reflection.OutputUse("out1", 1, 1, 4)),
			new ProgramTranslation.Reflection.Flags(false, false, false, false, false, false, false, false, true),
			new int[] {1, 1, 1}, 0, List.of(), List.of());
		CompiledProgram finalDontCare = new CompiledProgram(
			"final", Phase.FINAL, 1L, false,
			List.of(new ProgramRequest.ColorTarget(0, 0, 4), new ProgramRequest.ColorTarget(1, 1, 4)),
			List.of(false, false),
			List.of(),
			finalReflection,
			null,
			List.of());
		CompiledProgram finalBlendingOutput0 = new CompiledProgram(
			"final", Phase.FINAL, 1L, false,
			List.of(new ProgramRequest.ColorTarget(0, 0, 4)),
			List.of(true),
			List.of(),
			new ProgramTranslation.Reflection(
				List.of(),
				List.of(new ProgramTranslation.Reflection.ResourceUse("colortex0", 0, "texture2d<float>", "sample")),
				List.of(),
				List.of(),
				List.of(),
				List.of(new ProgramTranslation.Reflection.OutputUse("out0", 0, 0, 4)),
				new ProgramTranslation.Reflection.Flags(false, false, false, false, false, false, false, false, true),
				new int[] {1, 1, 1}, 0, List.of(), List.of()),
			null,
			List.of());

		DimensionPrograms dim = new DimensionPrograms("test", Optional.empty(), Optional.of(""), "", List.of(), List.of());
		TargetUnion union = new TargetUnion(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), List.of());
		Targets targets = new Targets(union, Map.of(), Set.of(0, 1), false, false, 16, 16, (f, w, h, m) -> 1L, null);
		EngineFrame.Gbuffers gbuffers = new EngineFrame.Gbuffers(new int[] {0}, new int[] {0}, new int[] {0}, true, p -> { }, null);

		DimensionSet setDontCare = new DimensionSet(dim, List.of(finalDontCare), 1, 0, 0, 0, 0, 0, List.of(), null);
		try (EngineFrame frame = new EngineFrame(setDontCare, targets, null, 0L, 0L, 0L, (b, o) -> { },
				Map.of(), Map.of(), gbuffers, null, null, true)) {
			PassEffect effect0 = frame.passEffectOf(0, 0);
			assertTrue(effect0.finalPass());
			assertTrue(effect0.readsTarget(), "final samples colortex0");
			assertFalse(effect0.writesTarget(), "final output 0 writes main.texture, not colortex0");
			assertFalse(effect0.loadsOnWrite());
			assertFalse(effect0.flipsTarget());

			// Output 1 on final is NOT skipped (exclusion is specific to output 0).
			PassEffect effect1 = frame.passEffectOf(0, 1);
			assertTrue(effect1.writesTarget(), "final output 1 still counts as writing colortex1");

			// Translucent flips (read=1, write=0) while side1 is unclean, and translucent reads it -> true.
			assertTrue(EngineFrame.needsReadClear(
				true, true, true, true,
				false, false, false, true,
				List.of(), false, true, true, true, List.of(effect0)));

			// Because final output 0 does not write colortex0, it must NOT clean side 1 before a following blend.
			assertTrue(EngineFrame.needsReadClear(
				true, true, true, true,
				false, false, false, true,
				List.of(), false, false, false, false, List.of(effect0, writeOnlyPass(true, false, false, false))),
				"final output 0 with DONT_CARE must not mark colortex0 side 1 clean");
		}

		DimensionSet setBlend = new DimensionSet(dim, List.of(finalBlendingOutput0), 1, 0, 0, 0, 0, 0, List.of(), null);
		try (EngineFrame frame = new EngineFrame(setBlend, targets, null, 0L, 0L, 0L, (b, o) -> { },
				Map.of(), Map.of(), gbuffers, null, null, true)) {
			PassEffect blendEffect0 = frame.passEffectOf(0, 0);
			assertTrue(blendEffect0.finalPass());
			assertFalse(blendEffect0.writesTarget(), "blending final output 0 writes main.texture, not colortex0");
			assertFalse(blendEffect0.loadsOnWrite(), "blending final output 0 must not mark colortex0 as loaded on write");
			assertFalse(EngineFrame.needsReadClear(
				true, true, true, true,
				false, false, false, true,
				List.of(), false, false, false, false, List.of(blendEffect0)),
				"blending final output 0 must not force a read clear on colortex0");
		}
	}

	@Test
	void needsReadClearHandlesTranslucentFlipAndTranslucentLoad() {
		// translucentFlip swaps (read=0, write=1) -> (read=1, write=0) with side1 unclean.
		// If a translucent shader reads the target, it reads unclean side 1 -> needsReadClear = true.
		assertTrue(EngineFrame.needsReadClear(
			true, true, true, true,
			false, false, false, true,
			List.of(), false, true, true, true, List.of()),
			"translucentFlip with translucent reader observes unclean side 1");

		// If NO translucent shader reads it, translucent draws into clean write=0, then compositeHook flips back to (read=0, write=1) -> false!
		assertFalse(EngineFrame.needsReadClear(
			true, true, true, true,
			false, false, false, true,
			List.of(), false, true, false, true, List.of(readOnlyPass())),
			"translucentFlip with no translucent reader keeps clean side 0 through translucent and composite");

		// translucentLoad copies clean read=0 into write=1 -> side1Clean becomes true!
		// Both translucent reader (reads side 0) and translucent writer (draws side 1) are clean -> false!
		assertFalse(EngineFrame.needsReadClear(
			true, true, true, true,
			false, false, false, true,
			List.of(), true, false, true, true, List.of(readAndOverwritePass(true, true, false, false))),
			"translucentLoad cleans side 1 from clean side 0");
	}

	// ---------------------------------------------------------------- F2: clearDepth1Needed / clearDepth2Needed

	@Test
	void clearDepthCopyNeededSkipsOnlyWhenCleanupOnAndNoPreCopyReaderExists() {
		// Positive: cleanup on, world drawn, plans built, no pre-copy reader -> false (skip dead clear).
		assertFalse(EngineFrame.clearDepth1Needed(true, true, true, false, 0, 0, 0, 0, 0));
		assertFalse(EngineFrame.clearDepth2Needed(true, true, true, false, 0, 0, 0, 0, 0));

		// Guard checks.
		assertTrue(EngineFrame.clearDepth1Needed(false, true, true, false, 0, 0, 0, 0, 0), "cleanup off");
		assertTrue(EngineFrame.clearDepth1Needed(true, false, true, false, 0, 0, 0, 0, 0), "servesWorld off");
		assertTrue(EngineFrame.clearDepth1Needed(true, true, false, false, 0, 0, 0, 0, 0), "plansBuilt off");
		assertTrue(EngineFrame.clearDepth1Needed(true, true, true, true, 0, 0, 0, 0, 0), "pre-copy plan reads depth1");

		// GBUFFERS/OPAQUE reading depthtex1 (bit 1) blocks depth1 skip but not depth2 skip.
		assertTrue(EngineFrame.clearDepth1Needed(true, true, true, false, 0, 0, 1 << 1, 0, 0));
		assertFalse(EngineFrame.clearDepth2Needed(true, true, true, false, 0, 0, 1 << 1, 0, 0));

		// HAND/OPAQUE reading depthtex1 or depthtex2 blocks the corresponding skip.
		assertTrue(EngineFrame.clearDepth1Needed(true, true, true, false, 0, 0, 0, 0, 1 << 1));
		assertTrue(EngineFrame.clearDepth2Needed(true, true, true, false, 0, 0, 0, 0, 1 << 2));

		// SHADOW, SKY, or DISTANT reading depthtex2 blocks depth2 skip.
		assertTrue(EngineFrame.clearDepth2Needed(true, true, true, false, 1 << 2, 0, 0, 0, 0));
		assertTrue(EngineFrame.clearDepth2Needed(true, true, true, false, 0, 1 << 2, 0, 0, 0));
		assertTrue(EngineFrame.clearDepth2Needed(true, true, true, false, 0, 0, 0, 1 << 2, 0));
	}

	// ---------------------------------------------------------------- F4: deferDepth0Clear

	@Test
	void deferDepth0ClearRequiresCleanupWorldBuiltPlansAndNoPreMainDepth0Reader() {
		// Positive: nothing before or inside sky reads depthtex0 (even if shadow/sky/distant read depthtex1/2).
		assertTrue(EngineFrame.deferDepth0Clear(true, true, true, false, (1 << 1) | (1 << 2), (1 << 1) | (1 << 2), 1 << 1));

		// Negative: guards.
		assertFalse(EngineFrame.deferDepth0Clear(false, true, true, false, 0, 0, 0));
		assertFalse(EngineFrame.deferDepth0Clear(true, false, true, false, 0, 0, 0));
		assertFalse(EngineFrame.deferDepth0Clear(true, true, false, false, 0, 0, 0));

		// Negative: prepare/begin/setup/shadowcomp reads SOURCE_DEPTH0 (including unknown-sampler fallback).
		assertFalse(EngineFrame.deferDepth0Clear(true, true, true, true, 0, 0, 0));

		// Negative: shadow, sky, or active distant reads depthtex0 (bit 0).
		assertFalse(EngineFrame.deferDepth0Clear(true, true, true, false, 1, 0, 0));
		assertFalse(EngineFrame.deferDepth0Clear(true, true, true, false, 0, 1, 0));
		assertFalse(EngineFrame.deferDepth0Clear(true, true, true, false, 0, 0, 1));
	}

	@Test
	void deferDepth0ClearDisabledWhenSkyReadsDepth0() {
		// On tile GPUs, a deferred MTLLoadActionClear on the Sky pass lives in tile memory until the pass stores,
		// so any sky program sampling depthtex0 (bit 0 of skyDepthMask) must disable deferred depthtex0 clear.
		assertFalse(EngineFrame.deferDepth0Clear(true, true, true, false, 0, 1, 0));
		assertFalse(EngineFrame.deferDepth0Clear(true, true, true, false, 0, 1 | (1 << 1), 0));
		assertTrue(EngineFrame.deferDepth0Clear(true, true, true, false, 0, 1 << 1, 0));
	}

	@Test
	void deferDepth0ClearRejectsPreparePassWithUnknownSamplerFallbackToDepth0() {
		// End-to-end coverage with real non-null GbufferPlans (stats() != null) lives in
		// FramePassCleanupGpuTest.preparePassWithUnknownSamplerDisablesDeferredDepth0Clear.
		// This plain unit test exercises the plans == null fallback path AND verifies EngineFrame.preDeferredReadsDepth0()
		// directly for an unknown sampler ("mysteryTex" -> SOURCE_DEPTH0) vs a clean prepare pass ("colortex0").
		CompiledProgram unknownSamplerPrepare = new CompiledProgram(
			"prepare", Phase.PREPARE, 1L, false,
			List.of(new ProgramRequest.ColorTarget(0, 0, 4)),
			List.of(false),
			List.of(),
			new ProgramTranslation.Reflection(
				List.of(),
				List.of(new ProgramTranslation.Reflection.ResourceUse("mysteryTex", 0, "texture2d<float>", "sample")),
				List.of(),
				List.of(),
				List.of(),
				List.of(new ProgramTranslation.Reflection.OutputUse("out0", 0, 0, 4)),
				new ProgramTranslation.Reflection.Flags(false, false, false, false, false, false, false, false, true),
				new int[] {1, 1, 1}, 0, List.of(), List.of()),
			null,
			List.of());
		CompiledProgram cleanPrepare = new CompiledProgram(
			"prepare", Phase.PREPARE, 1L, false,
			List.of(new ProgramRequest.ColorTarget(0, 0, 4)),
			List.of(false),
			List.of(),
			new ProgramTranslation.Reflection(
				List.of(),
				List.of(new ProgramTranslation.Reflection.ResourceUse("colortex0", 0, "texture2d<float>", "sample")),
				List.of(),
				List.of(),
				List.of(),
				List.of(new ProgramTranslation.Reflection.OutputUse("out0", 0, 0, 4)),
				new ProgramTranslation.Reflection.Flags(false, false, false, false, false, false, false, false, true),
				new int[] {1, 1, 1}, 0, List.of(), List.of()),
			null,
			List.of());
		DimensionPrograms dim = new DimensionPrograms("test", Optional.empty(), Optional.of(""), "", List.of(), List.of());
		TargetUnion union = new TargetUnion(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), List.of());
		Targets targets = new Targets(union, Map.of(), Set.of(0), false, false, 16, 16, (f, w, h, m) -> 1L, null);
		EngineFrame.Gbuffers gbuffers = new EngineFrame.Gbuffers(new int[] {0}, new int[] {0}, new int[] {0}, true, p -> { }, null);

		DimensionSet unknownSet = new DimensionSet(dim, List.of(unknownSamplerPrepare), 1, 0, 0, 0, 0, 0, List.of(), null);
		try (EngineFrame frame = new EngineFrame(unknownSet, targets, null, 0L, 0L, 0L, (b, o) -> { },
				Map.of(), Map.of(), gbuffers, null, null, true)) {
			assertTrue(frame.preDeferredReadsDepth0(), "unknown sampler in prepare must fall back to SOURCE_DEPTH0");
			assertFalse(EngineFrame.deferDepth0Clear(true, true, true, frame.preDeferredReadsDepth0(), 0, 0, 0));
			// plans == null fallback keeps deferDepth0Clear disabled and both depth-copy clears enabled.
			assertFalse(frame.deferDepth0Clear());
			assertTrue(frame.clearDepth1Needed());
			assertTrue(frame.clearDepth2Needed());
		}

		DimensionSet cleanSet = new DimensionSet(dim, List.of(cleanPrepare), 1, 0, 0, 0, 0, 0, List.of(), null);
		try (EngineFrame frame = new EngineFrame(cleanSet, targets, null, 0L, 0L, 0L, (b, o) -> { },
				Map.of(), Map.of(), gbuffers, null, null, true)) {
			assertFalse(frame.preDeferredReadsDepth0(), "prepare sampling only colortex0 does not read SOURCE_DEPTH0");
			assertTrue(EngineFrame.deferDepth0Clear(true, true, true, frame.preDeferredReadsDepth0(), 0, 0, 0));
		}
	}

	// ---------------------------------------------------------------- F5: attachment-budget <= 8 chunk packing

	@Test
	void packClearChunksRespectsEightAttachmentBudgetWithoutSplittingTwoHandleTargets() {
		// 7 write-only targets (7 handles) + 1 both-side target (2 handles) -> 7 + 2 = 9 > 8, so must split [0..6] and [7].
		boolean[] both = new boolean[Targets.COLOR_TARGETS];
		both[7] = true;
		List<int[]> chunks = EngineFrame.packClearChunks(List.of(0, 1, 2, 3, 4, 5, 6, 7), both);
		assertEquals(2, chunks.size());
		assertArrayEquals(new int[] {0, 1, 2, 3, 4, 5, 6}, chunks.get(0));
		assertArrayEquals(new int[] {7}, chunks.get(1));

		// 6 write-only targets (6 handles) + 1 both-side target (2 handles) -> 6 + 2 = 8 fits in 1 chunk.
		both = new boolean[Targets.COLOR_TARGETS];
		both[6] = true;
		chunks = EngineFrame.packClearChunks(List.of(0, 1, 2, 3, 4, 5, 6), both);
		assertEquals(1, chunks.size());
		assertArrayEquals(new int[] {0, 1, 2, 3, 4, 5, 6}, chunks.get(0));

		// 5 both-side targets (pre-ADR-0014 Complementary: 10 handles) -> 2 chunks: 4 + 1.
		both = new boolean[Targets.COLOR_TARGETS];
		for (int t : List.of(0, 3, 6, 12, 13)) {
			both[t] = true;
		}
		chunks = EngineFrame.packClearChunks(List.of(0, 3, 6, 12, 13), both);
		assertEquals(2, chunks.size());
		assertArrayEquals(new int[] {0, 3, 6, 12}, chunks.get(0));
		assertArrayEquals(new int[] {13}, chunks.get(1));

		// 5 write-only targets (post-ADR-0014 Complementary: 5 handles) -> 1 chunk.
		both = new boolean[Targets.COLOR_TARGETS];
		chunks = EngineFrame.packClearChunks(List.of(0, 3, 6, 12, 13), both);
		assertEquals(1, chunks.size());
		assertArrayEquals(new int[] {0, 3, 6, 12, 13}, chunks.get(0));
	}

	// ---------------------------------------------------------------- F8: ensurePassBlock

	@Test
	void ensurePassBlockDeduplicatesWithinSameStampAndReuploadsAfterSubmit() {
		AtomicInteger uploads = new AtomicInteger();
		DimensionPrograms dim = new DimensionPrograms("test", Optional.empty(), Optional.of(""), "", List.of(), List.of());
		DimensionSet set = new DimensionSet(dim, List.of(), 0, 0, 0, 0, 0, 0, List.of(), null);
		TargetUnion union = new TargetUnion(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), List.of());
		Targets targets = new Targets(union, Map.of(), Set.of(0), false, false, 16, 16, (f, w, h, m) -> 1L, null);
		EngineFrame.Gbuffers gbuffers = new EngineFrame.Gbuffers(new int[0], new int[0], new int[0], false, p -> { }, null);

		int[] stamp = {1};
		EngineFrame.PassBlocks stamped = new EngineFrame.PassBlocks() {
			@Override
			public long[] frameBlock(String program) {
				return null;
			}

			@Override
			public long[] customBlock() {
				return null;
			}

			@Override
			public int uploadStamp() {
				return stamp[0];
			}
		};

		try (EngineFrame frame = new EngineFrame(set, targets, null, 0L, 0L, 0L, (b, o) -> uploads.incrementAndGet(),
				Map.of(), Map.of(), gbuffers, null, null, true)) {
			// Same stamp (frameHead + shadowComposite + clearHook): uploads once.
			frame.ensurePassBlock(stamped);
			frame.ensurePassBlock(stamped);
			frame.ensurePassBlock(stamped);
			assertEquals(1, uploads.get(), "same stamp must upload passBlock only once");

			// Mid-frame submit / next frame increments stamp -> re-uploads.
			stamp[0] = 2;
			frame.ensurePassBlock(stamped);
			assertEquals(2, uploads.get(), "changed stamp after submit must re-upload passBlock");
			frame.ensurePassBlock(stamped);
			assertEquals(2, uploads.get(), "repeated call on new stamp must skip re-upload");
		}
	}

	@Test
	void ensurePassBlockMinusOneStubResetsAtEndFrameHeadAndDisabledSwitchAlwaysUploads() {
		AtomicInteger uploads = new AtomicInteger();
		DimensionPrograms dim = new DimensionPrograms("test", Optional.empty(), Optional.of(""), "", List.of(), List.of());
		DimensionSet set = new DimensionSet(dim, List.of(), 0, 0, 0, 0, 0, 0, List.of(), null);
		TargetUnion union = new TargetUnion(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), List.of());
		Targets targets = new Targets(union, Map.of(), Set.of(0), false, false, 16, 16, (f, w, h, m) -> 1L, null);
		EngineFrame.Gbuffers gbuffers = new EngineFrame.Gbuffers(new int[0], new int[0], new int[0], false, p -> { }, null);

		EngineFrame.PassBlocks stub = new EngineFrame.PassBlocks() {
			@Override
			public long[] frameBlock(String program) {
				return null;
			}

			@Override
			public long[] customBlock() {
				return null;
			}
			// default uploadStamp() == -1
		};

		try (EngineFrame enabled = new EngineFrame(set, targets, null, 0L, 0L, 0L, (b, o) -> uploads.incrementAndGet(),
				Map.of(), Map.of(), gbuffers, null, null, true)) {
			enabled.ensurePassBlock(stub);
			enabled.ensurePassBlock(stub);
			assertEquals(1, uploads.get(), "-1 stub uploads once within one head window");
			enabled.endFrameHead();
			enabled.ensurePassBlock(stub);
			assertEquals(2, uploads.get(), "endFrameHead resets -1 stub for the next frame");
		}

		uploads.set(0);
		try (EngineFrame disabled = new EngineFrame(set, targets, null, 0L, 0L, 0L, (b, o) -> uploads.incrementAndGet(),
				Map.of(), Map.of(), gbuffers, null, null, false)) {
			disabled.ensurePassBlock(stub);
			disabled.ensurePassBlock(stub);
			disabled.ensurePassBlock(stub);
			assertEquals(3, uploads.get(), "disabled switch restores unconditional uploads");
		}
	}
}
