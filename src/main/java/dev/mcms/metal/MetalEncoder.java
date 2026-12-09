/*
 * Derived from mcopt v0.3.0-alpha.2 (https://github.com/noahdunnagan/mcopt), metal/src/main/java/mcopt/metal/MetalEncoder.java.
 * Copyright Noah Dunnagan, Apache License 2.0. Changed by MC Metal Shaders, 2026-10-11: package renamed to dev.mcms.metal; system
 * properties -Dmcopt.metal.* renamed to -Dmcms.metal.* (-Dmcopt.own.int.encLog is now -Dmcms.metal.encLog); cut the hooks into the
 * rest of mcopt (MetalTerrain and its arena copy hold/invalidate, own.OwnProbe's in-run A/B of frameDepthDiscard, cpu.Cpu's fence
 * statistics and pass A/B); fence naming is now the plain property -Dmcms.metal.fence (default on); commitEarly added (VSync on);
 * the stats and GPU-profile lines are printed with println, because Minecraft's log keeps only println output; generateMipmaps
 * added (Vitrail's mip chains, through mixin.VitrailMipmapCommandsMixin; removed at E10 with that mixin). 2026-10-13 (M5): command buffers the GPU failed are
 * logged (retire, from mcmetal.m cbWatch). After M5: the encoder log keeps the game's pass label of a render encoder that has
 * target info but no Metal label (mcopt kept only the native text there, so Vitrail's pass names were lost); the test switch
 * -Dmcms.metal.passLoadTest (don't-care instead of load for chosen passes). 2026-11-17 (E9): a pass the shaderpack runtime
 * redirects keeps the game's main target's deferred clears (createRenderPass). 2026-11-17 (E9, ADR 0008): a redirected main-target
 * pass's area and scissor scale to the redirect's render size (Redirect.scalesFromOwn), and a replacement depth can take the pass's
 * own depth load action and clear value (Redirect.INHERIT_CLEAR). 2026-12-04: render passes whose RenderArea is smaller than the
 * target clear only that sub-rectangle (mc_clear_rect for colour, mc_r_depth_clear in place for depth).
 */
package dev.mcms.metal;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.buffers.TransientMemory;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import it.unimi.dsi.fastutil.bytes.ByteList;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/**
 * One MTLCommandBuffer per submit (per frame). Metal tracks hazards on its own, so unlike the Vulkan backend there
 * are no barriers: copies, clears and passes are simply recorded in order.
 */
final class MetalEncoder implements CommandEncoderBackend {
	/**
	 * Same pacing as the Vulkan backend: submitting frame N waits for frame N-2. -Dmcms.metal.inFlight=0 waits for each frame
	 * itself, so no two frames' GPU work overlaps and a GPU trace times each encoder alone (slow; don't bench it).
	 */
	private static final int MAX_IN_FLIGHT = Integer.getInteger("mcms.metal.inFlight", 2);
	/**
	 * -Dmcms.metal.trace=N prints every encoder operation of submit N, the tool for finding pass boundaries worth removing,
	 * and the average per-encoder GPU time of submits N to N + PROFILE_FRAMES - 1. Traced runs are a few % slower; don't bench them.
	 */
	private static final long TRACE_SUBMIT = Long.getLong("mcms.metal.trace", -1);
	/** -Dmcms.metal.encLog (measurement only, with frameLog): GPU timestamps on every submit, each encoder logged (FrameLog's enclog.csv). */
	private static final boolean ENC_LOG = Boolean.getBoolean("mcms.metal.encLog");
	/** -Dmcms.metal.passTest=N,MODE (measurement only, with encLog): N empty passes at the head of every 20th frame (mcmetal.m mc_pass_test). */
	private static final int PASS_TEST_N, PASS_TEST_MODE;
	static {
		String[] pt = System.getProperty("mcms.metal.passTest", "0,0").split(",");
		PASS_TEST_N = Integer.parseInt(pt[0].trim());
		PASS_TEST_MODE = pt.length > 1 ? Integer.parseInt(pt[1].trim()) : 0;
	}
	/**
	 * -Dmcms.metal.passLoadTest=TEXT (test only, after M5): a render pass whose label contains TEXT opens each colour attachment it
	 * does not clear with load action "don't care" instead of "load". It measures what loading the old contents costs a pass that
	 * writes every pixel (a pack's full-screen programs); a pass that leaves pixels unwritten shows garbage there.
	 */
	private static final String PASS_LOAD_TEST = System.getProperty("mcms.metal.passLoadTest");
	private boolean passTestPending;
	private String[] encLabels = new String[128];
	private long[][] encStats = new long[128][4];  // per group: draws, texture binds, first binds this submit, cold binds
	private int encGroupOpen = -1;

	boolean encLogOn() {
		return ENC_LOG;
	}

	void encBind(MetalTexture t) {
		if (this.encGroupOpen < 0 || this.encGroupOpen >= 128) return;
		long[] st = this.encStats[this.encGroupOpen];
		st[1]++;
		if (t.encLastBind != this.submitIndex) st[2]++;
		if (t.encLastBind < this.submitIndex - 30) st[3]++;
		t.encLastBind = this.submitIndex;
	}
	/** Above this, an upload is cheaper as an async GPU blit than as a memcpy on the render thread. */
	private static final long CPU_COPY_MAX = 256 << 10;
	private static final int PROFILE_FRAMES = 100, PROFILE_ENCODERS = 16;
	private static final boolean GPU_TIMES = Boolean.getBoolean("mcms.metal.gpuTimes");
	/**
	 * -Dmcms.metal.presentQueue=true (idea: ByteV0rtex, noahdunnagan/mcopt#2): present from a second command queue, so the frame's
	 * command buffer, which the render thread waits on, never touches the drawable (mc_present_queued in mcmetal.m).
	 */
	static final boolean PRESENT_QUEUE = "true".equals(System.getProperty("mcms.metal.presentQueue")) || "acquire".equals(System.getProperty("mcms.metal.presentQueue"));
	/** -Dmcms.metal.presentQueue=acquire: also acquire the drawable on the present side, so the render thread never waits in nextDrawable. */
	static final boolean PRESENT_ACQUIRE = "acquire".equals(System.getProperty("mcms.metal.presentQueue"));
	private static final boolean STATS = Boolean.getBoolean("mcms.metal.stats");

	final long ctx;
	final long enc;
	final MetalTransientMemory transientMemory;
	private final ArrayDeque<Frame> inFlight = new ArrayDeque<>();
	private List<Runnable> afterThisFrame = new ArrayList<>();
	private final Set<MetalTexture> pendingClears = new HashSet<>();
	/**
	 * -Dmcms.metal.lazyClears: a deferred clear is no longer written out as an empty pass whenever some other pass opens (all pending
	 * clears that weren't the new pass's attachments were, in case the pass samples them); it stays pending until the texture is
	 * drawn to (folded into that pass's load action) or actually bound for sampling. The second case splits the open pass: end it, write
	 * the clear, reopen the same attachments with load, restore the pass's state. Why: the game clears the main target, then updates
	 * the lightmap (on ticks) or draws other small passes before the level; the old flush turned the main target's clear into two
	 * full-screen passes, which wait for the previous frame (still drawing that target) and hold up everything after them, so the
	 * level's main pass loses its overlap with the previous frame (~0.6-1 ms of GPU on the base chips on those frames). Exact: every
	 * texture still reads its clear wherever it is read.
	 */
	static final boolean LAZY_CLEARS = Boolean.getBoolean("mcms.metal.lazyClears");
	/** This encoder's setting (LAZY_CLEARS unless a test builds it otherwise). */
	final boolean lazyClears;
	private long[] passColors = new long[8];
	private int passColorCount, passWidth, passHeight;
	private long passDepth, passStencil;
	private boolean passLazy;
	private long lazySplits, lazySplitLog;
	/** The split a delegate's group switch uses: the open pass is split through it (PassDelegate.PassSplitter). */
	private final PassDelegate.PassSplitter passSplitter = this::splitCurrentPass;
	private long submitIndex;
	private long completedIndex = -1;
	/** Render encoders opened in this submit; the trace's #numbers, which the GPU profile lines refer to. */
	private int encoderIndex;
	private @Nullable MetalRenderPass currentPass;
	/** Summed GPU µs over the profiled frames: whole submit, then vertex and fragment per encoder. */
	private final double[] profileSums = new double[1 + 2 * PROFILE_ENCODERS];
	/** Per encoder: summed {vertex start, vertex end, fragment start, fragment end} offsets in the frame (us from its first sample), and how many frames had each. */
	private final double[] profileAt = new double[4 * PROFILE_ENCODERS];
	private final int[] profileAtN = new int[4 * PROFILE_ENCODERS];
	private int profiledFrames;
	private long waitNanos, statStart;
	private int statFrames, statPresents;

	private record Frame(long index, long cmd, List<Runnable> after) {
	}

	MetalEncoder(long ctx) {
		this(ctx, LAZY_CLEARS);
	}

	/** The encoder with its lazy-clears setting given (the GPU tests drive both settings; the game passes LAZY_CLEARS). */
	MetalEncoder(long ctx, boolean lazyClears) {
		this.ctx = ctx;
		this.lazyClears = lazyClears;
		this.enc = Native.encNew(ctx);
		if (GPU_TIMES) GpuTimes.initialize();
		this.transientMemory = new MetalTransientMemory(ctx, this);
	}

	boolean tracing() {
		return this.submitIndex == TRACE_SUBMIT;
	}

	/** Monotonic counter incremented on each {@link #submit()}; transient slices remain valid within one submit. */
	long submitIndex() {
		return this.submitIndex;
	}

	/**
	 * -Dmcms.metal.frameDepthDiscard: at a submit that presented (the frame's end), the main render target's depth is not written back
	 * (its open encoder stores it 'dontCare'). Vanilla clears the main color and depth unconditionally at the start of every frame
	 * (GameRenderer.render: clearColorAndDepthTextures before anything draws) and clears the depth again before the GUI, so nothing
	 * reads the depth a frame ends with: 8 MB a frame at 1080p, 33 MB at 4K of store traffic at the frame's tail.
	 */
	private static final boolean FRAME_DEPTH_DISCARD = Boolean.getBoolean("mcms.metal.frameDepthDiscard");
	private boolean presentedThisSubmit;

	void trace(String op, Object... args) {
		if (!this.tracing()) return;
		StringBuilder line = new StringBuilder("mcms-metal trace: ").append(op);
		for (Object a : args) line.append(' ').append(a instanceof GpuTexture t ? t.getLabel() : a instanceof GpuTextureView v ? v.texture().getLabel() : a);
		System.out.println(line);
	}

	/** Marks a buffer as referenced by the submit being recorded. Every GPU reference to a buffer must go through here. */
	MetalBuffer use(GpuBuffer buffer) {
		MetalBuffer b = (MetalBuffer) buffer;
		b.lastUse = this.submitIndex;
		return b;
	}

	/** True when no recorded or in-flight GPU work touches b, so the CPU may read and write it right now. */
	private boolean idle(MetalBuffer b) {
		return b.lastUse <= this.completedIndex;
	}

	void releaseLater(long handle) {
		this.afterThisFrame.add(() -> Native.release(handle));
	}

	void afterGpuFinishes(Runnable r) {
		this.afterThisFrame.add(r);
	}

	@Override
	public void submit() {
		if (this.currentPass != null) throw new IllegalStateException("Cannot submit inside a render pass");
		this.trace("submit");
		this.transientMemory.endSubmit();
		long samples = 0;
		int sampleCount = 0;
		if (profiled(this.submitIndex)) {
			try (MemoryStack stack = MemoryStack.stackPush()) {
				long count = stack.ncalloc(4, 1, 4);
				if (ENC_LOG) {
					long names = stack.ncalloc(1, 128 * 64, 1);
					Native.profileLabels(this.enc, names, 64, 128);
					for (int g = 0; g < 128; g++) {
						String native_ = MemoryUtil.memASCII(names + g * 64L);
						if (native_.isEmpty()) continue;
						// native kind, Metal label and target info ("R:label [WxH L1 +depth S1]"); the game's pass label goes where the
						// Metal label is empty
						String java = this.encLabels[g];
						boolean noMetalLabel = native_.length() == 2 || native_.startsWith(" [", 2);
						this.encLabels[g] = java != null && noMetalLabel ? native_.substring(0, 2) + java + native_.substring(2) : native_;
						long[] st = this.encStats[g];
						if (st[0] + st[1] > 0) this.encLabels[g] += " d=" + st[0] + " tb=" + st[1] + " first=" + st[2] + " cold=" + st[3];
					}
				}
				samples = Native.profileEnd(this.enc, count);
				sampleCount = MemoryUtil.memGetInt(count);
			}
		}
		if (this.presentedThisSubmit && FRAME_DEPTH_DISCARD) {
			net.minecraft.client.renderer.GameRenderer game = net.minecraft.client.Minecraft.getInstance().gameRenderer;
			GpuTexture depth = game != null ? game.mainRenderTarget().getDepthTexture() : null;
			if (depth instanceof MetalTexture t) Native.discard(this.enc, t.handle);  // (no-op unless it is the open encoder's depth)
		}
		this.presentedThisSubmit = false;
		MetalEvents.Operation commitEvent = MetalEvents.begin("commit", this.submitIndex, 0);
		long cmd;
		try {
			if (GPU_TIMES) GpuTimes.submit(this.submitIndex, this.encoderIndex);
			cmd = Native.encCommit(this.enc);
		} finally {
			MetalEvents.end(commitEvent);
		}
		if (samples != 0) {
			long s = samples;
			int n = sampleCount;
			if (ENC_LOG) {
				if (FrameLog.ON) {
					long submit = this.submitIndex;
					String[] labels = this.encLabels;
					this.afterThisFrame.add(() -> FrameLog.encoders(this.ctx, submit, s, n, labels));
				} else {
					this.afterThisFrame.add(() -> Native.release(s));
				}
			} else {
				this.afterThisFrame.add(() -> this.accumulateProfile(cmd, s, n));
			}
		}
		this.inFlight.add(new Frame(this.submitIndex++, cmd, this.afterThisFrame));
		if (TRACE_SUBMIT >= 0) Native.rpLog(this.submitIndex == TRACE_SUBMIT);  // (measurement: the traced submit's render encoders, mcmetal.m rpLog)
		this.afterThisFrame = new ArrayList<>();
		this.encoderIndex = 0;
		if (PASS_TEST_N > 0 && profiled(this.submitIndex) && this.submitIndex % 20 == 0) this.passTestPending = true;
		if (ENC_LOG) {
			this.encLabels = new String[128];
			this.encStats = new long[128][4];
			this.encGroupOpen = -1;
		}
		if (profiled(this.submitIndex) && !Native.profileBegin(this.enc, 512)) System.out.println("mcms-metal trace: no GPU timestamps on this device");
		if (this.passTestPending) {
			Native.passTest(this.enc, PASS_TEST_N, PASS_TEST_MODE);
			this.passTestPending = false;
		}
		while (this.inFlight.size() > MAX_IN_FLIGHT) this.retire(this.inFlight.poll(), WaitStats.INFLIGHT);
		if (STATS) this.stats();
		if (WaitStats.ON) WaitStats.frame(this.submitIndex - 1);
	}

	/** Once a second: how much of each frame the render thread spent blocked on the GPU. Near zero means the CPU is the limit. */
	private void stats() {
		long now = System.nanoTime();
		this.statFrames++;
		if (this.statStart == 0) this.statStart = now;
		if (now - this.statStart < 1_000_000_000L) return;
		double frameMs = (now - this.statStart) / 1e6 / this.statFrames;
		// println, not printf: Minecraft's stdout logger keeps println lines only, so printf output reaches no log file
		System.out.println(String.format("mcms-metal stats: %d fps, %.3f ms/frame, %.3f ms of it waiting on the GPU, %d presents%s", this.statFrames,
			frameMs, this.waitNanos / 1e6 / this.statFrames, this.statPresents, (PRESENT_QUEUE ? " (queued" + (PRESENT_ACQUIRE ? ", acquired on the present side" : "") + "; skipped so far " + Native.presentSkipped() + ", dropped " + Native.presentDropped() + ")" : "")
			+ (MetalSurface.PACE_ADAPT ? String.format(" (pace margin +%.2f ms learned)", Native.paceExtraMs()) : "")));
		this.statStart = now;
		this.statFrames = 0;
		this.statPresents = 0;
		this.waitNanos = 0;
	}

	/** GPU timestamps cover the traced submit and the PROFILE_FRAMES - 1 after it; one frame alone is too noisy to compare shader variants. */
	private static boolean profiled(long submit) {
		return ENC_LOG || TRACE_SUBMIT >= 0 && submit >= TRACE_SUBMIT && submit < TRACE_SUBMIT + PROFILE_FRAMES;
	}

	private void accumulateProfile(long cmd, long samples, int count) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long out = stack.nmalloc(8, Math.max(1, count) * 8);
			Native.profileRead(this.ctx, samples, count, out);
			this.profileSums[0] += Native.cmdGpuMicros(cmd);
			for (int e = 0; e < Math.min(count / 4, PROFILE_ENCODERS); e++) {
				double vs = MemoryUtil.memGetDouble(out + e * 32L), ve = MemoryUtil.memGetDouble(out + e * 32L + 8);
				double fs = MemoryUtil.memGetDouble(out + e * 32L + 16), fe = MemoryUtil.memGetDouble(out + e * 32L + 24);
				if (vs >= 0) this.profileSums[1 + 2 * e] += ve - vs;
				if (fs >= 0) this.profileSums[2 + 2 * e] += fe - fs;
				double[] at = {vs, ve, fs, fe};
				for (int k = 0; k < 4; k++) if (at[k] >= 0) { this.profileAt[4 * e + k] += at[k]; this.profileAtN[4 * e + k]++; }
			}
		}
		if (++this.profiledFrames < PROFILE_FRAMES) return;
		double[] avg = Arrays.stream(this.profileSums).map(v -> v / PROFILE_FRAMES).toArray();
		System.out.println(String.format("mcms-metal gpu: submits %d-%d took %.0f us on the GPU on average", TRACE_SUBMIT, TRACE_SUBMIT + PROFILE_FRAMES - 1, avg[0]));
		for (int e = 0; e < PROFILE_ENCODERS && avg[1 + 2 * e] + avg[2 + 2 * e] > 0; e++) {
			double[] at = new double[4];
			for (int k = 0; k < 4; k++) at[k] = this.profileAtN[4 * e + k] > 0 ? this.profileAt[4 * e + k] / this.profileAtN[4 * e + k] : -1;
			System.out.println(String.format("mcms-metal gpu: #%d vertex %6.0f us, fragment %6.0f us; at vertex %.0f-%.0f, fragment %.0f-%.0f us", e, avg[1 + 2 * e], avg[2 + 2 * e],
				at[0], at[1], at[2], at[3]));
		}
	}

	/** M5: failed command buffers already logged (mcmetal.m cbWatch counts them as they complete). */
	private long gpuErrorsSeen;

	private void retire(Frame frame) {
		this.retire(frame, WaitStats.DRAIN);
	}

	private void retire(Frame frame, int site) {
		long waitStart = System.nanoTime();
		MetalEvents.Operation event = MetalEvents.begin("wait", frame.index, 0);
		try {
			Native.cmdWait(frame.cmd);
			if (WaitStats.ON) WaitStats.wait(site, System.nanoTime() - waitStart, this.submitIndex - frame.index);
			if (GPU_TIMES) GpuTimes.retire(frame.index, frame.cmd);
			if (event != null) event.gpuMicros = Native.cmdGpuMicros(frame.cmd);
		} finally {
			MetalEvents.end(event);
		}
		this.waitNanos += System.nanoTime() - waitStart;
		frame.after.forEach(Runnable::run);
		Native.release(frame.cmd);
		this.completedIndex = frame.index;
		long failed = Native.cbErrors();
		if (failed != this.gpuErrorsSeen) {  // the first ten, then each time the count passes a power of two (failures come in bursts)
			boolean log = failed <= 10 || Long.highestOneBit(failed) != Long.highestOneBit(this.gpuErrorsSeen);
			this.gpuErrorsSeen = failed;
			if (log) {
				System.out.println("mcms-metal: " + failed + " command buffer(s) failed on the GPU so far; the last with MTLCommandBufferError code " + Native.cbLastError());
			}
		}
	}

	void waitIdle() {
		while (!this.inFlight.isEmpty()) this.retire(this.inFlight.poll());
	}

	/** Runs deferred release callbacks queued since the last submit; call only after {@link #waitIdle()} during shutdown. */
	void drainPendingReleases() {
		if (this.afterThisFrame.isEmpty()) return;
		List<Runnable> pending = this.afterThisFrame;
		this.afterThisFrame = new ArrayList<>();
		pending.forEach(Runnable::run);
	}

	@Override
	public TransientMemory transientMemory() {
		return this.transientMemory;
	}

	@Override
	public RenderPassBackend createRenderPass(RenderPassDescriptor descriptor) {
		if (FrameLog.ON) FrameLog.op(FrameLog.PASSES, 1);
		// Shaderpack runtime: the pass may draw into the pack's targets instead of its color attachments.
		MetalHooks.PassRedirector redirector = MetalHooks.redirector;
		MetalHooks.Redirect redirect = redirector == null ? null : redirector.redirect(descriptor);
		// A redirect that keeps the pass's attachments only hands its pipelines to the delegate (native shading's lite tier).
		PassDelegate keptDelegate = redirect != null && redirect.keepsAttachments() ? redirect.delegate() : null;
		if (keptDelegate != null) redirect = null;
		RenderPassLayout.Subpass subpass0 = descriptor.layout().subpass(0);
		List<RenderPassDescriptor.Attachment> allAttachments = descriptor.attachments();
		ByteList colorIndices = subpass0.colorAttachments();
		List<RenderPassDescriptor.@Nullable Attachment> colors = redirect != null ? List.of() : subpassColors(colorIndices, allAttachments);
		// A replacement depth that inherits the pass's clear (ADR 0008) still reads the pass's own depth attachment for it.
		boolean inheritDepth = redirect != null && redirect.inheritsDepthClear();
		int dsIdx = subpass0.depthStencilAttachment();
		RenderPassDescriptor.@Nullable Attachment depth = redirect != null && redirect.depth() != 0 && !inheritDepth
			? null : (dsIdx == RenderPassLayout.ATTACHMENT_UNUSED ? null : allAttachments.get(dsIdx));
		// Anything sampled inside this pass must have its deferred clear in memory before the pass starts (with lazyClears: when it's bound)
		boolean lazy = this.lazyClears && redirect == null && keptDelegate == null;
		// E9: a pass redirected by a redirector that keeps the main target's clears (the shaderpack runtime's: its passes never
		// sample the game's main target) leaves that target's colour and depth clears deferred: the runtime flushes or drops the
		// colour's in its composite hook, and the depth's folds into the next pass that draws to it. Flushed here, the colour's
		// clear was an empty pass that waited for the previous frame's last pass (which draws that colour) and held up the passes
		// after it on the GPU. With lazyClears a sampled texture's clear is written at its bind, which a redirected pass does not
		// reopen after, so the old flush stays then.
		MetalTexture mainColor = null, mainDepth = null;
		net.minecraft.client.Minecraft mc = redirect != null && !this.lazyClears && redirector.keepsMainTargetClears()
			? net.minecraft.client.Minecraft.getInstance() : null;
		if (mc != null && mc.gameRenderer != null) {  // (no game in the headless tests)
			if (mc.gameRenderer.mainRenderTarget().getColorTexture() instanceof MetalTexture c) mainColor = c;
			if (mc.gameRenderer.mainRenderTarget().getDepthTexture() instanceof MetalTexture d) mainDepth = d;
		}
		for (MetalTexture t : List.copyOf(this.pendingClears)) {
			if (t.isReleased()) this.pendingClears.remove(t);
			else if (!lazy && t != mainColor && t != mainDepth && !this.isAttachment(t, colors, depth)) this.flushClear(t);
		}
		if (FrameLog.ON && FrameLog.inTick()) {
			var c0 = subpassFirstColor(subpass0, allAttachments);
			MetalTexture.View v0 = c0 == null ? null : (MetalTexture.View) c0.textureView();
			String target = v0 == null ? "-" : v0.texture().getLabel() + " mip " + v0.baseMipLevel() + " " + v0.getWidth(0) + "x" + v0.getHeight(0);
			FrameLog.tickPass(descriptor.label().get() + " -> " + target + " area " + descriptor.renderArea(), v0 == null ? 0 : (long) v0.getWidth(0) * v0.getHeight(0));
		}
		int width = 0, height = 0;
		for (var attachment : colors) {
			if (attachment != null) {
				MetalTexture.View view = (MetalTexture.View) attachment.textureView();
				width = view.getWidth(0);
				height = view.getHeight(0);
				break;
			}
		}
		if (width == 0 && height == 0 && depth != null) {
			MetalTexture.View view = (MetalTexture.View) depth.textureView();
			width = view.getWidth(0);
			height = view.getHeight(0);
		}
		if (width == 0 && height == 0 && !allAttachments.isEmpty()) {
			MetalTexture.View view = (MetalTexture.View) allAttachments.get(0).textureView();
			width = view.getWidth(0);
			height = view.getHeight(0);
		}
		var area = descriptor.renderArea();
		// Metal's loadAction clears whole attachments; when RenderArea is smaller than the target, flush any deferred whole-texture clears
		// first, clear explicit colour sub-rects via mc_clear_rect before opening the pass, and clear explicit depth in place inside the
		// open encoder so consecutive sub-rect passes without colour clears stay merged. Redirected passes (redirect != null) still use
		// whole-attachment clears (their targets are full-screen shaderpack buffers; scaled redirected partial clears are not implemented).
		boolean partialArea = redirect == null && isPartialRenderArea(area.x(), area.y(), area.width(), area.height(), width, height);
		if (partialArea) {
			for (var attachment : colors) {
				if (attachment != null) this.flushClear(((MetalTexture.View) attachment.textureView()).metalTexture());
			}
			if (depth != null) this.flushClear(((MetalTexture.View) depth.textureView()).metalTexture());
		}
		boolean[] attachmentUsed = new boolean[allAttachments.size()];
		long depthHandle = 0, stencilHandle = 0;
		boolean partialDepthClear = false;
		double partialDepthValue = 0;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long colorHandles = stack.nmalloc(8, Math.max(1, colors.size()) * 8);
			long clears = stack.ncalloc(4, Math.max(1, colors.size()) * 5, 4);
			boolean loadTest = !partialArea && PASS_LOAD_TEST != null && descriptor.label().get().contains(PASS_LOAD_TEST);
			for (int i = 0; i < colors.size(); i++) {
				var attachment = colors.get(i);
				long handle = 0;
				if (attachment != null) {
					int attIdx = colorIndices.getByte(i);
					attachmentUsed[attIdx] = true;
					MetalTexture.View view = (MetalTexture.View) attachment.textureView();
					handle = view.handle;
					var cv = attachment.clearValue();
					Vector4fc explicitColor = cv != null ? cv.color() : null;
					if (partialArea) {
						if (explicitColor != null) {
							Native.clearRect(this.enc, handle, 0, explicitColor.x(), explicitColor.y(), explicitColor.z(), explicitColor.w(),
								-1f, area.x(), area.y(), area.width(), area.height(), 0);
						}
					} else {
						Vector4fc pending = view.baseMipLevel() == 0 ? view.metalTexture().pendingColorClear : null;
						view.metalTexture().pendingColorClear = null;
						if (explicitColor != null) putClear(clears + i * 20L, explicitColor);
						else if (!attachment.load()) MemoryUtil.memPutFloat(clears + i * 20L, 2);
						else if (pending != null) putClear(clears + i * 20L, pending);
						else if (loadTest) MemoryUtil.memPutFloat(clears + i * 20L, 2);  // (-Dmcms.metal.passLoadTest: don't care, not load)
					}
				}
				MemoryUtil.memPutAddress(colorHandles + i * 8L, handle);
			}
			int depthLoad = 0;
			double depthValue = 0;
			int stencilLoad = 0;
			int stencilValue = 0;
			if (depth != null) {
				if (dsIdx != RenderPassLayout.ATTACHMENT_UNUSED) attachmentUsed[dsIdx] = true;
				MetalTexture.View view = (MetalTexture.View) depth.textureView();
				MetalTexture texture = view.metalTexture();
				GpuFormat fmt = texture.getFormat();
				var cv = depth.clearValue();
				if (fmt.hasDepthAspect()) {
					depthHandle = view.handle;
					if (partialArea) {
						if (cv != null) {
							partialDepthClear = true;
							partialDepthValue = cv.depth();
						}
					} else {
						double pendingDepth = texture.pendingDepthClear;
						texture.pendingDepthClear = Double.NaN;
						if (cv != null) {
							depthLoad = 1;
							depthValue = cv.depth();
						} else if (!depth.load()) {
							depthLoad = 2;
						} else if (!Double.isNaN(pendingDepth)) {
							depthLoad = 1;
							depthValue = pendingDepth;
						}
					}
				}
				if (fmt.hasStencilAspect()) {
					stencilHandle = view.handle;
					if (cv != null) {
						stencilLoad = 1;
						stencilValue = cv.stencil() & 0xFF;
					} else if (!depth.load()) {
						stencilLoad = 2;
					}
				}
			}
			this.forgetSettledClears();
			int colorCount = colors.size();
			if (redirect != null) {
				colorHandles = stack.nmalloc(8, Math.max(1, redirect.colors().length) * 8);
				clears = stack.ncalloc(4, Math.max(1, redirect.colors().length) * 5, 4);
				for (int i = 0; i < redirect.colors().length; i++) {
					MemoryUtil.memPutAddress(colorHandles + i * 8L, redirect.colors()[i]);
					float[] c = redirect.clears() == null ? null : redirect.clears()[i];
					if (c != null && c.length == 0) MemoryUtil.memPutFloat(clears + i * 20L, 2); // MetalBridge.DONT_CARE: not loaded
					else if (c != null) putClear(clears + i * 20L, c[0], c[1], c[2], c[3]);
				}
				colorCount = redirect.colors().length;
				width = redirect.width();
				height = redirect.height();
				stencilHandle = 0;
				stencilLoad = 0;
				stencilValue = 0;
				if (redirect.depth() != 0) {
					depthHandle = redirect.depth();
					if (!inheritDepth) {
						boolean clearDepth = !Float.isNaN(redirect.depthClear());
						depthLoad = clearDepth ? 1 : 0;
						depthValue = clearDepth ? redirect.depthClear() : 0;
					} else if (depthLoad == 2) {
						depthLoad = 0; // inherited depth clear keeps load/clear only
					}
					// inheritDepth: depthLoad and depthValue are the pass's own depth attachment's, read above (none: load)
				}
			}
			int raw = Native.renderBeginFull(this.enc, colorCount, colorHandles, clears,
				depthHandle, depthLoad, (float) depthValue, stencilHandle, stencilLoad, stencilValue, width, height);
			int continued = raw & RENDER_MODE;
			traceBegin("pass", raw, colorCount, colorHandles, clears, depthHandle, depthLoad == 1);
			if (partialDepthClear) {
				Native.clearDepthRect(this.enc, (float) partialDepthValue, area.x(), area.y(), area.width(), area.height());
			}
			this.passLazy = lazy && colorCount <= this.passColors.length;
			if (this.passLazy) {
				for (int i = 0; i < colorCount; i++) this.passColors[i] = MemoryUtil.memGetAddress(colorHandles + i * 8L);
				this.passColorCount = colorCount;
				this.passDepth = depthHandle;
				this.passStencil = stencilHandle;
				this.passWidth = width;
				this.passHeight = height;
			}
			if (redirect != null) redirect.delegate().begin(this.enc, depthHandle != 0, this.passSplitter);
			if (keptDelegate != null) keptDelegate.begin(this.enc, depthHandle != 0, this.passSplitter);
			MetalHooks.Labeler labeler = MetalHooks.labeler;
			if (labeler != null && continued == 0) labeler.label(this.enc, "game " + descriptor.label().get());
			if (ENC_LOG && continued == 0) {
				int c = Native.profileCount(this.enc);
				if (c >= 4 && c / 4 - 1 < this.encLabels.length) this.encLabels[c / 4 - 1] = descriptor.label().get();
				this.encGroupOpen = c >= 4 ? c / 4 - 1 : -1;
			}
			if (this.submitIndex == TRACE_SUBMIT) {
				StringBuilder targets = new StringBuilder();
				for (int i = 0; i < colors.size(); i++) {
					var c = colors.get(i);
					boolean cleared = c != null && (MemoryUtil.memGetFloat(clears + i * 20L) == 1 || (partialArea && c.clearValue() != null));
					targets.append(c == null ? "-" : c.textureView().texture().getLabel() + (cleared ? "(clear)" : "")).append(' ');
				}
				if (depth != null) targets.append("depth=").append(depth.textureView().texture().getLabel()).append(depthLoad == 1 || partialDepthClear ? "(clear)" : "");
				String how = switch (continued) {
					case 1 -> partialDepthClear ? "pass (merged, depth cleared in area)" : "pass (merged)";
					case 2 -> "pass (merged, depth cleared in place)";
					default -> "pass #" + this.encoderIndex;
				};
				this.trace(how, "'" + descriptor.label().get() + "'", targets, width + "x" + height);
			}
			if (continued == 0) this.encoderIndex++;
		}
		if (redirect != null) {
			// The redirect's targets may be smaller than the pass's own (ADR 0008's render scale): a main-target pass's area and
			// every scissor rect the game sets scale from the pass's own attachment size to the redirect's (at one size the
			// factors are 1). A redirect whose targets are not the main target's (the shadow map, Distant Horizons) takes them as
			// they are.
			float sx = redirect.scalesFromOwn() ? scaleOf(redirect.width(), ownWidth(descriptor)) : 1f;
			float sy = redirect.scalesFromOwn() ? scaleOf(redirect.height(), ownHeight(descriptor)) : 1f;
			if (redirect.depth() != 0 && !inheritDepth) {
				this.currentPass = new MetalRenderPass(this, true, 0, 0, redirect.width(), redirect.height(), redirect.delegate(),
					depthHandle, 0, width, height, sx, sy, null, null);
				return this.currentPass;
			}
			int x0 = MetalRenderPass.scaleLow(area.x(), sx), y0 = MetalRenderPass.scaleLow(area.y(), sy);
			int x1 = MetalRenderPass.scaleHigh(area.x() + area.width(), sx, redirect.width());
			int y1 = MetalRenderPass.scaleHigh(area.y() + area.height(), sy, redirect.height());
			this.currentPass = new MetalRenderPass(this, depthHandle != 0, Math.min(x0, x1), Math.min(y0, y1),
				Math.max(0, x1 - x0), Math.max(0, y1 - y0), redirect.delegate(), depthHandle, 0, width, height, sx, sy, null, null);
			return this.currentPass;
		}
		this.currentPass = new MetalRenderPass(this, depthHandle != 0, area.x(), area.y(), area.width(), area.height(),
			keptDelegate, depthHandle, stencilHandle, width, height, 1f, 1f, descriptor, attachmentUsed);
		return this.currentPass;
	}

	/** Opens the next subpass of an open multi-subpass render pass as a fresh Metal render encoder. */
	void advanceSubpass(MetalRenderPass pass, RenderPassDescriptor descriptor, int subpassIndex, boolean[] attachmentUsed) {
		RenderPassLayout.Subpass subpass = descriptor.layout().subpass(subpassIndex);
		List<RenderPassDescriptor.Attachment> allAttachments = descriptor.attachments();
		ByteList colorIndices = subpass.colorAttachments();
		int colorCount = colorIndices.size();
		int dsIdx = subpass.depthStencilAttachment();
		RenderPassDescriptor.@Nullable Attachment dsAtt = dsIdx == RenderPassLayout.ATTACHMENT_UNUSED ? null : allAttachments.get(dsIdx);
		int width = 0, height = 0;
		for (int i = 0; i < colorCount; i++) {
			int attIdx = colorIndices.getByte(i);
			if (attIdx != RenderPassLayout.ATTACHMENT_UNUSED) {
				MetalTexture.View view = (MetalTexture.View) allAttachments.get(attIdx).textureView();
				width = view.getWidth(0);
				height = view.getHeight(0);
				break;
			}
		}
		if (width == 0 && height == 0 && dsAtt != null) {
			MetalTexture.View view = (MetalTexture.View) dsAtt.textureView();
			width = view.getWidth(0);
			height = view.getHeight(0);
		}
		if (width == 0 && height == 0 && !allAttachments.isEmpty()) {
			MetalTexture.View view = (MetalTexture.View) allAttachments.get(0).textureView();
			width = view.getWidth(0);
			height = view.getHeight(0);
		}
		long depthHandle = 0, stencilHandle = 0;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long colorHandles = stack.nmalloc(8, Math.max(1, colorCount) * 8);
			long clears = stack.ncalloc(4, Math.max(1, colorCount) * 5, 4);
			for (int i = 0; i < colorCount; i++) {
				int attIdx = colorIndices.getByte(i);
				long handle = 0;
				if (attIdx != RenderPassLayout.ATTACHMENT_UNUSED) {
					boolean firstUse = !attachmentUsed[attIdx];
					attachmentUsed[attIdx] = true;
					var attachment = allAttachments.get(attIdx);
					MetalTexture.View view = (MetalTexture.View) attachment.textureView();
					handle = view.handle;
					if (firstUse) {
						var cv = attachment.clearValue();
						Vector4fc explicitColor = cv != null ? cv.color() : null;
						Vector4fc pending = view.baseMipLevel() == 0 ? view.metalTexture().pendingColorClear : null;
						view.metalTexture().pendingColorClear = null;
						if (explicitColor != null) putClear(clears + i * 20L, explicitColor);
						else if (!attachment.load()) MemoryUtil.memPutFloat(clears + i * 20L, 2);
						else if (pending != null) putClear(clears + i * 20L, pending);
					}
				}
				MemoryUtil.memPutAddress(colorHandles + i * 8L, handle);
			}
			int depthLoad = 0, stencilLoad = 0, stencilValue = 0;
			double depthValue = 0;
			if (dsAtt != null) {
				boolean firstUse = !attachmentUsed[dsIdx];
				attachmentUsed[dsIdx] = true;
				MetalTexture.View view = (MetalTexture.View) dsAtt.textureView();
				MetalTexture texture = view.metalTexture();
				GpuFormat fmt = texture.getFormat();
				var cv = dsAtt.clearValue();
				if (fmt.hasDepthAspect()) {
					depthHandle = view.handle;
					if (firstUse) {
						double pendingDepth = texture.pendingDepthClear;
						texture.pendingDepthClear = Double.NaN;
						if (cv != null) {
							depthLoad = 1;
							depthValue = cv.depth();
						} else if (!dsAtt.load()) {
							depthLoad = 2;
						} else if (!Double.isNaN(pendingDepth)) {
							depthLoad = 1;
							depthValue = pendingDepth;
						}
					}
				}
				if (fmt.hasStencilAspect()) {
					stencilHandle = view.handle;
					if (firstUse) {
						if (cv != null) {
							stencilLoad = 1;
							stencilValue = cv.stencil() & 0xFF;
						} else if (!dsAtt.load()) {
							stencilLoad = 2;
						}
					}
				}
			}
			this.forgetSettledClears();
			// A new subpass reads outputs of the previous subpass as input attachments, so always end the prior encoder cleanly.
			Native.endEncoders(this.enc);
			int raw = Native.renderBeginFull(this.enc, colorCount, colorHandles, clears,
				depthHandle, depthLoad, (float) depthValue, stencilHandle, stencilLoad, stencilValue, width, height);
			traceBegin("subpass", raw, colorCount, colorHandles, clears, depthHandle, depthLoad == 1);
			if ((raw & RENDER_MODE) == 0) this.encoderIndex++;
			this.passLazy = this.passLazy && colorCount <= this.passColors.length;
			if (this.passLazy) {
				for (int i = 0; i < colorCount; i++) this.passColors[i] = MemoryUtil.memGetAddress(colorHandles + i * 8L);
				this.passColorCount = colorCount;
				this.passDepth = depthHandle;
				this.passStencil = stencilHandle;
				this.passWidth = width;
				this.passHeight = height;
			}
		}
		pass.onNextSubpass(depthHandle != 0, depthHandle, stencilHandle, width, height);
	}

	private static List<RenderPassDescriptor.@Nullable Attachment> subpassColors(ByteList colorIndices,
			List<RenderPassDescriptor.Attachment> allAttachments) {
		List<RenderPassDescriptor.@Nullable Attachment> result = new ArrayList<>(colorIndices.size());
		for (int i = 0; i < colorIndices.size(); i++) {
			int idx = colorIndices.getByte(i);
			result.add(idx == RenderPassLayout.ATTACHMENT_UNUSED ? null : allAttachments.get(idx));
		}
		return result;
	}

	private static RenderPassDescriptor.@Nullable Attachment subpassFirstColor(RenderPassLayout.Subpass subpass,
			List<RenderPassDescriptor.Attachment> allAttachments) {
		ByteList colorIndices = subpass.colorAttachments();
		for (int i = 0; i < colorIndices.size(); i++) {
			int idx = colorIndices.getByte(i);
			if (idx != RenderPassLayout.ATTACHMENT_UNUSED) return allAttachments.get(idx);
		}
		return null;
	}

	/** True when {@code (ax, ay, aw, ah)} does not cover the whole {@code width x height} attachment. */
	static boolean isPartialRenderArea(int ax, int ay, int aw, int ah, int width, int height) {
		if (width <= 0 || height <= 0) return false;
		return ax > 0 || ay > 0 || (long) ax + aw < width || (long) ay + ah < height;
	}

	/** The factor from a pass's own attachment size to its redirect's; 1 when the own size is unknown (0). */
	private static float scaleOf(int redirected, int own) {
		return own > 0 && redirected != own ? (float) redirected / own : 1f;
	}

	/** The width of a pass's own attachments: its first colour attachment's, else its depth attachment's, else 0. */
	private static int ownWidth(RenderPassDescriptor descriptor) {
		MetalTexture.@Nullable View view = ownView(descriptor);
		return view == null ? 0 : view.getWidth(0);
	}

	/** The height of a pass's own attachments (see {@link #ownWidth}). */
	private static int ownHeight(RenderPassDescriptor descriptor) {
		MetalTexture.@Nullable View view = ownView(descriptor);
		return view == null ? 0 : view.getHeight(0);
	}

	private static MetalTexture.@Nullable View ownView(RenderPassDescriptor descriptor) {
		RenderPassLayout.Subpass subpass0 = descriptor.layout().subpass(0);
		List<RenderPassDescriptor.Attachment> all = descriptor.attachments();
		var first = subpassFirstColor(subpass0, all);
		if (first != null) {
			return (MetalTexture.View) first.textureView();
		}
		int dsIdx = subpass0.depthStencilAttachment();
		if (dsIdx != RenderPassLayout.ATTACHMENT_UNUSED) {
			return (MetalTexture.View) all.get(dsIdx).textureView();
		}
		return all.isEmpty() ? null : (MetalTexture.View) all.get(0).textureView();
	}

	private boolean isAttachment(MetalTexture t, List<RenderPassDescriptor.@Nullable Attachment> colors,
		RenderPassDescriptor.@Nullable Attachment depth) {
		for (var c : colors) {
			if (c != null && c.textureView().texture() == t && c.textureView().baseMipLevel() == 0) return true;
		}
		return depth != null && depth.textureView().texture() == t;
	}

	private void forgetSettledClears() {
		this.pendingClears.removeIf(t -> !t.hasPendingClear());
	}

	private static void putClear(long at, Vector4fc c) {
		MemoryUtil.memPutFloat(at, 1);
		MemoryUtil.memPutFloat(at + 4, c.x());
		MemoryUtil.memPutFloat(at + 8, c.y());
		MemoryUtil.memPutFloat(at + 12, c.z());
		MemoryUtil.memPutFloat(at + 16, c.w());
	}

	@Override
	public void submitRenderPass() {
		if (this.currentPass == null) throw new IllegalStateException("No render pass to submit");
		this.currentPass.end();
		if (ENC_LOG && this.encGroupOpen >= 0 && this.encGroupOpen < 128) this.encStats[this.encGroupOpen][0] += this.currentPass.draws;
		this.trace("  end, draws:", this.currentPass.draws, "triangles:", this.currentPass.indices / 3);
		this.currentPass = null;
	}

	boolean inRenderPass() {
		return this.currentPass != null;
	}

	/** Forgets a pending clear of t: something is about to overwrite all of it (the shaderpack's final pass). */
	void dropPendingClear(MetalTexture t) {
		t.pendingColorClear = null;
		t.pendingDepthClear = Double.NaN;
		this.pendingClears.remove(t);
	}

	/**
	 * lazyClears: t (pending a clear) is about to be sampled inside the open pass: split the pass around writing the clear, then reopen
	 * the pass's attachments with load and restore its state. Without an open pass (or a pass opened the old way) it's flushClear.
	 */
	void flushClearInPass(MetalTexture t) {
		if (!t.hasPendingClear()) return;
		if (this.currentPass == null || !this.passLazy) {
			this.flushClear(t);
			return;
		}
		traceSplit("flushClearInPass", t.handle);
		this.flushClear(t);  // (ends the open render encoder: other attachments)
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long colors = stack.nmalloc(8, Math.max(1, this.passColorCount) * 8);
			long clears = stack.ncalloc(4, Math.max(1, this.passColorCount) * 5, 4);  // all zero: load
			for (int i = 0; i < this.passColorCount; i++) MemoryUtil.memPutAddress(colors + i * 8L, this.passColors[i]);
			int raw = Native.renderBeginFull(this.enc, this.passColorCount, colors, clears,
				this.passDepth, 0, 0, this.passStencil, 0, 0, this.passWidth, this.passHeight);
			traceBegin("restoreOpen", raw, this.passColorCount, colors, clears, this.passDepth, false);
		}
		this.currentPass.restoreAfterSplit(true);
		this.lazySplits++;
		long now = System.nanoTime();
		if (now - this.lazySplitLog > 10_000_000_000L) {
			System.out.println("mcms-metal: lazy clears split a pass " + this.lazySplits + " times so far (" + t.getLabel() + ")");
			this.lazySplitLog = now;
		}
	}

	/**
	 * 2026-11-14 (E4, ADR 0006): splits the open render pass onto other attachments (the shader engine's phase split):
	 * opens a new render encoder on {@code colors}/{@code depth} the way a redirected pass opens (a clears entry null
	 * loads, {@code MetalBridge.DONT_CARE} discards, else a clear colour), then restores the frontend pass's state
	 * (restoreAfterSplit re-runs a delegate's setPipeline), so the game's draws continue on the new attachments as if
	 * nothing had happened. The engine calls it at the opaque/translucent boundary of the "Solid" pass and wherever a
	 * phase's attachment set changes.
	 */
	void splitRenderPass(long[] colors, float @Nullable [][] clears, long depth, boolean clearDepth, float depthValue,
			int width, int height) {
		splitTo("split", colors, clears, depth, clearDepth, depthValue, width, height, true);
	}

	/**
	 * The backend state of an open render pass, saved while another pass (Distant Horizons' transparent call, inside the phase hook)
	 * runs in its place: the logical pass object, the lazy-clears flag, and the attachments the pass last split onto. A holder, reused
	 * across frames: {@link #suspendPass} fills it, {@link #resumePass} reads it back.
	 */
	static final class PassSuspension {
		@Nullable MetalRenderPass pass;
		boolean lazy;
		final long[] colors = new long[8];
		int colorCount, width, height;
		long depth, stencil;
	}

	/**
	 * Suspends the open pass: its state is saved into {@code into}, and the encoder has no pass until {@link #resumePass}. The native
	 * encoder stays as it is: the next pass opened on this encoder ends it, as any pass opened after the game's own does, and the resume's
	 * split (the game's phase split) reopens the pass on its attachments.
	 */
	void suspendPass(PassSuspension into) {
		into.pass = this.currentPass;
		into.lazy = this.passLazy;
		System.arraycopy(this.passColors, 0, into.colors, 0, into.colors.length);
		into.colorCount = this.passColorCount;
		into.depth = this.passDepth;
		into.stencil = this.passStencil;
		into.width = this.passWidth;
		into.height = this.passHeight;
		this.currentPass = null;
		this.passLazy = false;
	}

	/** Restores the state {@link #suspendPass} saved: every field it saved is put back, so the pass object continues as it was. */
	void resumePass(PassSuspension saved) {
		this.currentPass = saved.pass;
		this.passLazy = saved.lazy;
		System.arraycopy(saved.colors, 0, this.passColors, 0, Math.min(saved.colors.length, this.passColors.length));
		this.passColorCount = saved.colorCount;
		this.passDepth = saved.depth;
		this.passStencil = saved.stencil;
		this.passWidth = saved.width;
		this.passHeight = saved.height;
		// The suspended pass's delegate was ended by the pass drawn in its place (MetalRenderPass.end clears a delegate's splitter and
		// state), so it takes the pass back here, as createRenderPass begins it: a later group switch of the game's pass needs the splitter.
		if (saved.pass != null && saved.pass.delegate() != null) {
			saved.pass.delegate().resume(this.enc, saved.pass.hasDepth(), this.passSplitter);
		}
	}

	/** The open pass's attachments as the encoder records them (for the DrawLog's suspend and resume lines). */
	String passDescription() {
		StringBuilder sb = new StringBuilder("pass=").append(this.currentPass != null).append(" lazy=").append(this.passLazy)
			.append(" colors=[");
		for (int i = 0; i < this.passColorCount; i++) {
			sb.append(i == 0 ? "" : ",").append(Long.toHexString(this.passColors[i]));
		}
		return sb.append("] depth=").append(Long.toHexString(this.passDepth)).append(' ').append(this.passWidth).append('x')
			.append(this.passHeight).toString();
	}

	/**
	 * A split under its trace label: "split" for the engine's splits, "group" for a delegate's attachment-group switch. The split
	 * records the depth and size it opened on, so a later group switch reopens on them. {@code reapply}: the pass's pipeline is
	 * set again after the split (see MetalRenderPass.restoreAfterSplit).
	 */
	private void splitTo(String why, long[] colors, float @Nullable [][] clears, long depth, boolean clearDepth,
			float depthValue, int width, int height, boolean reapply) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long colorHandles = stack.nmalloc(8, Math.max(1, colors.length) * 8);
			long clearData = stack.ncalloc(4, Math.max(1, colors.length) * 5, 4);
			for (int i = 0; i < colors.length; i++) {
				MemoryUtil.memPutAddress(colorHandles + i * 8L, colors[i]);
				float[] c = clears == null ? null : clears[i];
				if (c != null && c.length == 0) {
					MemoryUtil.memPutFloat(clearData + i * 20L, 2);
				} else if (c != null) {
					putClear(clearData + i * 20L, c[0], c[1], c[2], c[3]);
				}
			}
			int raw = Native.renderBegin(this.enc, colors.length, colorHandles, clearData, depth, clearDepth ? 1 : 0, depthValue,
				width, height);
			traceBegin(why, raw, colors.length, colorHandles, clearData, depth, clearDepth);
		}
		if (this.currentPass != null) {
			this.currentPass.splitOn(depth, width, height);
			this.currentPass.restoreAfterSplit(reapply);
		}
		// The split's attachments are the open pass's now: a later lazy-clears split reopens the pass on these (E4 review
		// item 10; before, it reopened on the attachments from before this split).
		this.passLazy = this.passLazy && this.currentPass != null && colors.length <= this.passColors.length;
		if (this.passLazy) {
			for (int i = 0; i < colors.length; i++) this.passColors[i] = colors[i];
			this.passColorCount = colors.length;
			this.passDepth = depth;
			this.passStencil = 0;
			this.passWidth = width;
			this.passHeight = height;
		}
	}

	/**
	 * The delegate's split of the open pass onto another attachment group (PassDelegate.PassSplitter): the depth and size the
	 * pass last split onto, colours loaded. The pipeline is not set here: the delegate binds it once, after the split.
	 */
	private void splitCurrentPass(long[] colors) {
		MetalRenderPass pass = this.currentPass;
		if (pass == null) {
			throw new IllegalStateException("a delegate split a render pass that is not open");
		}
		splitTo("group", colors, null, pass.depth, false, 0f, pass.targetWidth, pass.targetHeight, false);
	}

	private static void putClear(long at, float r, float g, float b, float a) {
		MemoryUtil.memPutFloat(at, 1);
		MemoryUtil.memPutFloat(at + 4, r);
		MemoryUtil.memPutFloat(at + 8, g);
		MemoryUtil.memPutFloat(at + 12, b);
		MemoryUtil.memPutFloat(at + 16, a);
	}

	/** Writes a deferred clear to memory with an empty pass: needed when the texture is read before it is drawn to. */
	void flushClear(MetalTexture t) {
		if (!t.hasPendingClear()) return;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			boolean depthFormat = t.getFormat().hasDepthAspect();
			long colors = stack.nmalloc(8, 8);
			long clears = stack.ncalloc(4, 5, 4);
			MemoryUtil.memPutAddress(colors, depthFormat ? 0 : t.handle);
			if (t.pendingColorClear != null) putClear(clears, t.pendingColorClear);
			boolean clearDepth = !Double.isNaN(t.pendingDepthClear);
			int raw = Native.renderBegin(this.enc, depthFormat ? 0 : 1, colors, clears, depthFormat ? t.handle : 0, clearDepth ? 1 : 0,
				clearDepth ? (float) t.pendingDepthClear : 0, t.getWidth(0), t.getHeight(0));
			int continued = raw & RENDER_MODE;
			traceBegin("flushClear", raw, depthFormat ? 0 : 1, colors, clears, depthFormat ? t.handle : 0, clearDepth);
			this.trace(continued == 0 ? "flushClear #" + this.encoderIndex : "flushClear (in place)", t);
			if (continued == 0) this.encoderIndex++;
		}
		t.pendingColorClear = null;
		t.pendingDepthClear = Double.NaN;
		this.pendingClears.remove(t);
	}

	void flushClear(GpuTexture t) {
		this.flushClear((MetalTexture) t);
	}

	/** After a picture readback reopened the render encoder (2026-11-14, draw dumps): the open pass's state is set again. */
	void restoreOpenPass() {
		if (this.currentPass != null) {
			this.currentPass.restoreAfterSplit(true);
		}
	}

	/** The native flags mc_render_begin returns: the mode in the low bits, and RENDER_ENDED_OPEN when it ended an open encoder. */
	static final int RENDER_MODE = 3, RENDER_ENDED_OPEN = 16;

	/**
	 * Reports a render encoder's begin to the draw log's hook (MetalHooks.encoderTrace; null while the log is off). The
	 * attachments' textures and load actions are read from the arrays the begin was given (valid inside its try block).
	 */
	private static void traceBegin(String why, int raw, int count, long colorHandles, long clears, long depth, boolean clearDepth) {
		MetalHooks.EncoderTrace trace = MetalHooks.encoderTrace;
		if (trace == null) {
			return;
		}
		long[] colors = new long[count];
		int[] loads = new int[count];
		for (int i = 0; i < count; i++) {
			colors[i] = MemoryUtil.memGetAddress(colorHandles + i * 8L);
			loads[i] = (int) MemoryUtil.memGetFloat(clears + i * 20L);
		}
		trace.begin(why, raw & RENDER_MODE, (raw & RENDER_ENDED_OPEN) != 0, colors, loads, depth, clearDepth);
	}

	/** Reports a split of the open render pass to the draw log's hook (null while it is off). */
	private static void traceSplit(String why, long texture) {
		MetalHooks.EncoderTrace trace = MetalHooks.encoderTrace;
		if (trace != null) {
			trace.split(why, texture);
		}
	}

	private void deferClear(GpuTexture texture, @Nullable Vector4fc color, double depth) {
		MetalTexture t = (MetalTexture) texture;
		if (t.getMipLevels() != 1) {
			// Rare (only mip chains); clear every level for real rather than tracking per-level state.
			MetalTexture colorTarget = color != null ? t : null;
			MetalTexture depthTarget = !Double.isNaN(depth) ? t : null;
			for (int mip = 0; mip < t.getMipLevels(); mip++) this.clearRegion(colorTarget, color, depthTarget, depth, 0, 0, t.getWidth(mip), t.getHeight(mip), mip);
			return;
		}
		if (color != null) t.pendingColorClear = color;
		if (!Double.isNaN(depth)) t.pendingDepthClear = depth;
		this.pendingClears.add(t);
		Native.discard(this.enc, t.handle); // old contents are dead: if the open encoder renders to t, skip writing it back
		this.trace("deferClear", t);
	}

	@Override
	public void clearColorTexture(GpuTexture colorTexture, Vector4fc clearColor) {
		this.deferClear(colorTexture, clearColor, Double.NaN);
	}

	@Override
	public void clearColorAndDepthTextures(GpuTexture colorTexture, Vector4fc clearColor, GpuTexture depthTexture, double clearDepth) {
		this.deferClear(colorTexture, clearColor, Double.NaN);
		this.deferClear(depthTexture, null, clearDepth);
	}

	@Override
	public void clearDepthTexture(GpuTexture depthTexture, double clearDepth) {
		this.deferClear(depthTexture, null, clearDepth);
	}

	@Override
	public void clearStencilTexture(GpuTexture stencilTexture, byte clearStencil) {
		this.trace("clearStencil", stencilTexture, clearStencil & 0xFF);
		this.flushClear(stencilTexture);
		Native.clearStencil(this.enc, ((MetalTexture) stencilTexture).handle, clearStencil & 0xFF);
	}

	private void clearRegion(@Nullable MetalTexture color, @Nullable Vector4fc clearColor, @Nullable MetalTexture depth, double clearDepth,
		int x, int y, int width, int height, int mip) {
		this.trace("clearRect", color, depth, x, y, width, height, mip);
		if (color != null) this.flushClear(color);
		if (depth != null) this.flushClear(depth);
		Vector4fc c = clearColor != null ? clearColor : new org.joml.Vector4f();
		Native.clearRect(this.enc, color != null ? color.handle : 0, depth != null ? depth.handle : 0, c.x(), c.y(), c.z(), c.w(),
			Double.isNaN(clearDepth) ? -1 : (float) clearDepth, x, y, width, height, mip);
	}

	@Override
	public void writeToBuffer(GpuBufferSlice destination, ByteBuffer data) {
		if (FrameLog.ON) {
			FrameLog.op(FrameLog.BUF_WRITES, 1);
			FrameLog.op(FrameLog.BUF_KB, data.remaining() >> 10);
		}
		MetalEvents.Operation event = MetalEvents.begin("upload", this.submitIndex, data.remaining());
		try {
			MetalBuffer dst = (MetalBuffer) destination.buffer();
			// A blit would end the open render encoder, and wait for every command before it that reads dst. A buffer the GPU isn't
			// using can just be written, it is the same memory; one it is using can move to fresh memory if the write replaces all of it.
			boolean whole = destination.offset() == 0 && data.remaining() == dst.size();
			if (data.remaining() <= CPU_COPY_MAX && (this.idle(dst) || whole && dst.rename())) {
				this.trace("writeToBuffer (cpu)", data.remaining());
				MemoryUtil.memCopy(MemoryUtil.memAddress(data), dst.address + destination.offset(), data.remaining());
				return;
			}
			this.trace("writeToBuffer", data.remaining());
			GpuBufferSlice staging = this.transientMemory.uploadGpu(data, 1L, GpuBuffer.USAGE_COPY_SRC);
			this.blitBuffer(this.use(staging.buffer()), staging.offset(), this.use(dst), destination.offset(), data.remaining());
		} finally {
			MetalEvents.end(event);
		}
	}

	private void blitBuffer(MetalBuffer src, long srcOffset, MetalBuffer dst, long dstOffset, long size) {
		Native.blitBuffer(this.enc, src.handle, srcOffset, dst.handle, dstOffset, size);
	}

	@Override
	public void copyToBuffer(GpuBufferSlice source, GpuBufferSlice target) {
		if (FrameLog.ON) {
			FrameLog.op(FrameLog.BUF_COPIES, 1);
			FrameLog.op(FrameLog.COPY_KB, source.length() >> 10);
		}
		MetalEvents.Operation event = MetalEvents.begin("copy", this.submitIndex, source.length());
		try {
			MetalBuffer src = (MetalBuffer) source.buffer(), dst = (MetalBuffer) target.buffer();
			if (source.length() <= CPU_COPY_MAX && src != dst && this.idle(src) && this.idle(dst)) {
				this.trace("copyToBuffer (cpu)", source.length());
				MemoryUtil.memCopy(src.address + source.offset(), dst.address + target.offset(), source.length());
				return;
			}
			this.trace("copyToBuffer", source.length());
			this.blitBuffer(this.use(src), source.offset(), this.use(dst), target.offset(), source.length());
		} finally {
			MetalEvents.end(event);
		}
	}

	@Override
	public void writeToTexture(GpuTexture destination, ByteBuffer source, int mip, int layer, int x, int y, int width, int height) {
		if (FrameLog.ON) {
			FrameLog.op(FrameLog.TEX_WRITES, 1);
			FrameLog.op(FrameLog.TEX_PX, (long) width * height);
		}
		this.trace("writeToTexture", destination, width + "x" + height);
		this.flushClear(destination);
		GpuBufferSlice staging = this.transientMemory.uploadGpu(source, 16L, GpuBuffer.USAGE_COPY_SRC);
		int bytesPerRow = width * destination.getFormat().blockSize();
		Native.blitBufferToTexture(this.enc, this.use(staging.buffer()).handle, staging.offset(), bytesPerRow, bytesPerRow * height,
			((MetalTexture) destination).handle, layer, mip, x, y, width, height);
	}

	@Override
	public void copyBufferToTexture(GpuBufferSlice source, int sourceX, int sourceY, int sourceWidth, int sourceHeight, GpuTexture destination,
		int destX, int destY, int copyWidth, int copyHeight, int mip, int layer) {
		this.trace("copyBufferToTexture", destination, copyWidth + "x" + copyHeight);
		this.flushClear(destination);
		int texel = destination.getFormat().blockSize();
		long skip = (sourceX + (long) sourceY * sourceWidth) * texel;
		Native.blitBufferToTexture(this.enc, this.use(source.buffer()).handle, source.offset() + skip, sourceWidth * texel,
			sourceWidth * texel * sourceHeight, ((MetalTexture) destination).handle, layer, mip, destX, destY, copyWidth, copyHeight);
	}

	@Override
	public void copyTextureToBuffer(GpuTexture source, GpuBuffer destination, long offset, int mip, int x, int y, int width, int height) {
		this.trace("copyTextureToBuffer", source, width + "x" + height);
		this.flushClear(source);
		Native.blitTextureToBuffer(this.enc, ((MetalTexture) source).handle, mip, x, y, width, height, this.use(destination).handle, offset,
			width * source.getFormat().blockSize());
	}

	@Override
	public void copyTextureToTexture(GpuTexture source, GpuTexture destination, int mip, int destX, int destY, int sourceX, int sourceY, int width, int height) {
		if (FrameLog.ON) FrameLog.op(FrameLog.TEX_COPIES, 1);
		this.trace("copyTextureToTexture", source, destination, width + "x" + height);
		this.flushClear(source);
		this.flushClear(destination);
		Native.blitTextureToTexture(this.enc, ((MetalTexture) source).handle, ((MetalTexture) destination).handle, mip, destX, destY, sourceX, sourceY,
			width, height);
	}

	@Override
	public GpuFence createFence() {
		long current = this.submitIndex;
		// -Dmcms.metal.fence (default on): a fence made right after submit() with nothing recorded since (vanilla's uniform
		// ring rotates its slot there) covers exactly the work already committed, so it names the last submit instead of the
		// next, still empty one, and the ring's slot is free a frame sooner.
		long index = FENCE && current > 0 && Native.encEmpty(this.enc) ? current - 1 : current;
		return new GpuFence() {
			@Override
			public boolean awaitCompletion(long timeoutNs) {
				if (MetalEncoder.this.completedIndex >= index) return true;
				if (index == MetalEncoder.this.submitIndex) {
					if (timeoutNs == 0) return false;
					throw new IllegalStateException("Cannot wait on a fence for the current submit");
				}
				long t0 = WaitStats.ON ? System.nanoTime() : 0;
				while (MetalEncoder.this.completedIndex < index) {
					Frame oldest = MetalEncoder.this.inFlight.peek();
					if (timeoutNs == 0 && !Native.cmdDone(oldest.cmd)) return false;
					MetalEncoder.this.retire(MetalEncoder.this.inFlight.poll(), WaitStats.FENCE);
				}
				if (WaitStats.ON) WaitStats.fenceCaller(System.nanoTime() - t0);
				return true;
			}

			@Override
			public void close() {
			}
		};
	}

	private static final boolean FENCE = Boolean.parseBoolean(System.getProperty("mcms.metal.fence", "true"));

	@Override
	public void writeTimestamp(GpuQueryPool pool, int index) {
	}

	/** -Dmcms.metal.presentQueue=acquire: this frame's image goes to a staging slot; the present side acquires the drawable and presents it. */
	void presentAcquire(long layer, GpuTextureView view) {
		MetalEvents.Operation event = MetalEvents.begin("present", this.submitIndex, 0);
		try {
			this.trace("present", view);
			this.presentedThisSubmit = true;
			this.flushClear(view.texture());
			if (Native.presentQueuedAcquire(this.enc, layer, ((MetalTexture.View) view).handle, GPU_TIMES && this.submitIndex < Integer.MAX_VALUE ? this.submitIndex : -1) == 0) return;
			if (GPU_TIMES) GpuTimes.presentQueued(this.submitIndex);
			this.statPresents++;
		} finally {
			MetalEvents.end(event);
		}
	}

	/**
	 * VSync on: commits what this frame recorded so far before the render thread waits in nextDrawable, so the GPU renders the
	 * frame during that wait (mc_enc_commit_early). The present then goes into a new command buffer, the one submit() commits;
	 * GPU times read from the frame's last command buffer (-Dmcms.metal.trace's average line, gpuTimes, the jfr wait event) then
	 * cover only the present.
	 */
	void commitEarly() {
		this.trace("commitEarly");
		Native.encCommitEarly(this.enc);
	}

	void presentTexture(long drawable, GpuTextureView view) {
		MetalEvents.Operation event = MetalEvents.begin("present", this.submitIndex, 0);
		try {
			this.trace("present", view);
			this.presentedThisSubmit = true;
			this.flushClear(view.texture());
			if (PRESENT_QUEUE) {
				// the frame's command buffer only fills a staging slot; the present goes out on a second queue after the commit
				if (Native.presentQueued(this.enc, drawable, ((MetalTexture.View) view).handle) == 0) return; // slot still being read: skip
				if (GPU_TIMES) GpuTimes.present(this.submitIndex, drawable);
			} else {
				if (GPU_TIMES) GpuTimes.present(this.submitIndex, drawable);
				Native.present(this.enc, drawable, ((MetalTexture.View) view).handle);
			}
			this.statPresents++;
		} finally {
			MetalEvents.end(event);
		}
	}
}
