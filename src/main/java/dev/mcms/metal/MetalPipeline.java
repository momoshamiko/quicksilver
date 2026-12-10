/*
 * Derived from mcopt v0.3.0-alpha.2 (https://github.com/noahdunnagan/mcopt), metal/src/main/java/mcopt/metal/MetalPipeline.java.
 * Copyright Noah Dunnagan, Apache License 2.0. Changed by MC Metal Shaders, 2026-10-11: package renamed to dev.mcms.metal; system
 * properties -Dmcopt.metal.* renamed to -Dmcms.metal.*; the MSL disk cache (-Dmcopt.startup.mslCache) is now -Dmcms.metal.mslCache,
 * on by default, under <game dir>/mcms-metal/msl-cache, versioned by TRANSLATION_VERSION; cut the builtin-MSL pulled-twin terrain
 * pipelines (BUILTIN_MSL, SODIUM_TERRAIN, the pulled field) and depthCompare (only MetalOccPick read it); translated MSL sources are
 * allocated off LWJGL's MemoryStack (Complementary's programs overflow its 64 KB); depth-reference reads get a constexpr comparison
 * sampler (compareSamplers). 2026-10-12 (M4): each stage's samplers are numbered without gaps and a texture a stage only fetches from
 * gets a constexpr sampler (samplerSlots, fetchSamplers), so stages that declare more than 16 samplers build; TRANSLATION_VERSION 3.
 * ("Vertex shader writes point size but inputPrimitiveTopology is MTLPrimitiveTopologyClassLine", malilib's debug lines).
 * 2026-10-16: the MSL disk cache lives under <game dir>/quicksilver/msl-cache, the mod's public name.
 * 2026-10-19 (RIL-495): fragment outputs are padded to four components (SPIRV-Cross's pad_fragment_output_components, as MoltenVK
 * sets it), so a fragment function that writes fewer components than its target's pixel format builds; TRANSLATION_VERSION 4.
 * 2026-11-14 (E4): the pipeline keeps its vertex bindings' strides (vertexStrides, MetalBridge.pipelineStrides) — 26.3
 * registers three pipelines under pipeline/item_cutout with two different vertex formats, and the shader engine's plan
 * lookup tells them apart by these strides.
 * E10 (ADR 0006): dumpDir and dumpOne went with the Vitrail compute path (MetalCompute) that called them; the comments no
 * longer name Vitrail as the frontend.
 */
package dev.mcms.metal;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PolygonMode;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.renderpearl.api.pipeline.StencilTest;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import it.unimi.dsi.fastutil.bytes.ByteList;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.spvc.Spv;
import org.lwjgl.util.spvc.SpvcMslConstexprSampler;
import org.lwjgl.util.spvc.SpvcMslResourceBinding;
import org.lwjgl.util.spvc.SpvcReflectedResource;

import static org.lwjgl.util.spvc.Spvc.*;

/**
 * A pipeline is the frontend's SPIR-V run through SPIRV-Cross into Metal Shading Language, compiled by Metal.
 * Resource slots are fixed: uniform i lives in buffer/texture/sampler slot i, push constants in slot 26, vertex
 * buffers from slot 27. Vertex Y is flipped so render targets keep the same row order as OpenGL and Vulkan.
 */
final class MetalPipeline implements BackendRenderPipeline {
	// -Dmcms.metal.gpuCount[=PATH] (measurement only, mcmetal.m): pipelines are named for the per-pipeline counts
	static final String GPU_COUNT_PATH = gpuCountPath();
	static final boolean GPU_COUNT = GPU_COUNT_PATH != null;

	private static String gpuCountPath() {
		String p = System.getProperty("mcms.metal.gpuCount");
		return p == null || p.equals("false") ? null : p.isEmpty() || p.equals("true") ? "gpucount.jsonl" : p;
	}

	/** Compiled pipeline state for the subpass's formats; withoutDepth is only non-zero for legacy dual-PSO test fixtures. */
	final long withDepth;
	final long withoutDepth;
	final long depthState;
	final boolean hasStencil;
	final int stencilFrontRef;
	final int stencilBackRef;
	final List<BindGroupLayout.UniformDescription> uniforms;
	/** SPIR-V binding number for each entry in {@link #uniforms}, and one past the highest binding. */
	final int[] uniformBindings;
	final int bindingSlots;
	/** Per SPIR-V binding, the sampler slot its texture's sampler takes in the vertex and in the fragment stage; -1: none (samplerSlots). */
	final int[] vertexSamplers, fragmentSamplers;
	final boolean cull;
	final boolean wireframe;
	final float depthBiasConstant;
	final float depthBiasSlope;
	/** The strides of the pipeline's vertex bindings (26.3's three pipeline/item_cutout s share a name but not these). */
	final int[] vertexStrides;
	final int primitive;
	final String name;
	private final MetalEncoder encoder;
	private boolean closed;

	private MetalPipeline(MetalEncoder encoder, long withDepth, long withoutDepth, long depthState,
			CompiledRenderPipeline.CreateInfo info, List<BindGroupLayout.UniformDescription> uniforms,
			int[] uniformBindings, int bindingSlots, int[] vertexSamplers, int[] fragmentSamplers) {
		this(encoder, withDepth, withoutDepth, depthState, info, uniforms, uniformBindings, bindingSlots, vertexSamplers,
			fragmentSamplers, null);
	}

	private MetalPipeline(MetalEncoder encoder, long withDepth, long withoutDepth, long depthState,
			CompiledRenderPipeline.CreateInfo info, List<BindGroupLayout.UniformDescription> uniforms,
			int[] uniformBindings, int bindingSlots, int[] vertexSamplers, int[] fragmentSamplers,
			int @Nullable [] vertexStridesOverride) {
		this.encoder = encoder;
		this.withDepth = withDepth;
		this.withoutDepth = withoutDepth;
		this.vertexStrides = vertexStridesOverride != null ? vertexStridesOverride.clone()
			: info.vertexBuffers().stream().mapToInt(CompiledRenderPipeline.CreateInfo.VertexBuffer::stride).toArray();
		this.depthState = depthState;
		this.name = info.name();
		this.uniforms = uniforms;
		this.uniformBindings = uniformBindings;
		this.bindingSlots = bindingSlots;
		this.cull = info.cull();
		this.wireframe = info.polygonMode() == PolygonMode.WIREFRAME;
		DepthStencilState depth = info.depthStencilState();
		this.depthBiasConstant = depth != null ? depth.depthBiasConstant() : 0;
		this.depthBiasSlope = depth != null ? depth.depthBiasScaleFactor() : 0;
		StencilTest st = depth != null ? depth.stencilTest() : null;
		this.hasStencil = st != null;
		this.stencilFrontRef = st != null ? (st.front().reference() & 0xFF) : 0;
		this.stencilBackRef = st != null ? (st.back().reference() & 0xFF) : 0;
		this.primitive = MetalConst.primitive(info.primitiveTopology());
		this.vertexSamplers = vertexSamplers;
		this.fragmentSamplers = fragmentSamplers;
	}

	/** Pipeline state handle for the pass (single-PSO subpass pipelines always use {@link #withDepth}). */
	long pso(boolean passHasDepth) {
		return this.withoutDepth == 0 ? this.withDepth : (passHasDepth ? this.withDepth : this.withoutDepth);
	}

	/**
	 * A pipeline object with no GPU state (2026-11-14, E4 clouds): a delegated pass's path reads only the name and the
	 * uniform list ({@code MetalRenderPass.setPipeline} hands both to the delegate, which binds its own pipeline), so
	 * the clouds' GPU-test drives the backend's real pass entry points with this instead of a compiled SPIR-V pair.
	 */
	static MetalPipeline detached(String name, List<BindGroupLayout.UniformDescription> uniforms) {
		return synthetic(name, uniforms, 0, 0, new int[0], new int[0], null);
	}

	static MetalPipeline detached(String name, List<BindGroupLayout.UniformDescription> uniforms, int... vertexStrides) {
		return synthetic(name, uniforms, 0, 0, new int[0], new int[0], vertexStrides);
	}

	/**
	 * A pipeline object over Metal states a test built (the phase split's GPU test: a game-pipeline variant draws with its
	 * state, which the backend's pass hands to the delegate). The delegate maps it by its name and uniform list, as it does
	 * {@link #detached}'s.
	 */
	static MetalPipeline withStates(String name, List<BindGroupLayout.UniformDescription> uniforms, long withDepth,
			long withoutDepth) {
		return withStates(name, uniforms, withDepth, withoutDepth, new int[0], new int[0]);
	}

	/** 2026-11-15 (E6): {@link #withStates} with the per-stage sampler slots of each uniform (-1: that stage samples none). */
	static MetalPipeline withStates(String name, List<BindGroupLayout.UniformDescription> uniforms, long withDepth,
			long withoutDepth, int[] vertexSamplers, int[] fragmentSamplers) {
		return synthetic(name, uniforms, withDepth, withoutDepth, vertexSamplers.clone(), fragmentSamplers.clone(), null);
	}

	private static MetalPipeline synthetic(String name, List<BindGroupLayout.UniformDescription> uniforms, long withDepth,
			long withoutDepth, int[] vertexSamplers, int[] fragmentSamplers, int @Nullable [] vertexStridesOverride) {
		List<BindGroupLayout.UniformDescription> copy = List.copyOf(uniforms);
		int[] bindings = new int[copy.size()];
		List<CompiledRenderPipeline.CreateInfo.Uniform> raw = new ArrayList<>(copy.size());
		for (int i = 0; i < copy.size(); i++) {
			bindings[i] = i;
			BindGroupLayout.UniformDescription u = copy.get(i);
			raw.add(new CompiledRenderPipeline.CreateInfo.Uniform(u.name(), -1, i, u.type(), u.gpuFormat()));
		}
		CompiledRenderPipeline.CreateInfo info = new CompiledRenderPipeline.CreateInfo(name, List.of(), List.of(), List.of(), raw, 0, null,
			PolygonMode.FILL, false, List.of(), PrimitiveTopology.TRIANGLES, null);
		return new MetalPipeline(null, withDepth, withoutDepth, 0, info, copy, bindings, copy.size(), vertexSamplers, fragmentSamplers,
			vertexStridesOverride);
	}

	/** Time spent creating pipelines so far, by step, for the bench's startup breakdown (read reflectively). */
	private static long compiled, translateNs, libraryNs, stateNs;

	static synchronized Map<String, Object> compileStats() {
		return Map.of("count", compiled, "translateMs", translateNs / 1e6, "libraryMs", libraryNs / 1e6, "stateMs", stateNs / 1e6,
			"mslCacheHits", mslHits.get(), "mslCacheMismatches", mslMismatches.get());
	}

	static @Nullable MetalPipeline compile(MetalEncoder encoder, CompiledRenderPipeline.CreateInfo info) {
		long ctx = encoder.ctx;
		long t0 = System.nanoTime(), t1 = t0, t2 = t0;
		SpvModule vertex = shader(info, ShaderType.VERTEX), fragment = shader(info, ShaderType.FRAGMENT);
		long vlib = 0, flib = 0;
		// The translated sources can be far bigger than LWJGL's 64 KB MemoryStack (Complementary's programs overflow it),
		// so they live in heap-allocated direct memory, freed in the finally below.
		ByteBuffer vmsl = null, fmsl = null;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long err = stack.nmalloc(1, 4096);
			List<CompiledRenderPipeline.CreateInfo.Uniform> rawUniforms = info.uniforms();
			List<BindGroupLayout.UniformDescription> uniforms = new ArrayList<>(rawUniforms.size());
			int[] uniformBindings = new int[rawUniforms.size()];
			int bindingSlots = 0;
			for (int i = 0; i < rawUniforms.size(); i++) {
				CompiledRenderPipeline.CreateInfo.Uniform u = rawUniforms.get(i);
				uniforms.add(new BindGroupLayout.UniformDescription(u.name(), u.type(), u.gpuFormat()));
				int b = u.binding();
				if (b < 0 || b >= MetalConst.PUSH_CONSTANTS_INDEX) {
					throw new IllegalStateException(info.name() + " binds uniform '" + u.name() + "' at binding " + b
						+ ", outside the 0.." + (MetalConst.PUSH_CONSTANTS_INDEX - 1) + " argument slots this backend gives uniforms");
				}
				uniformBindings[i] = b;
				if (b + 1 > bindingSlots) bindingSlots = b + 1;
			}
			SpirvResources vres = SpirvResources.read(vertex.spv()), fres = SpirvResources.read(fragment.spv());
			int[] vslots = samplerSlots(info.name(), "vertex", vres, bindingSlots);
			int[] fslots = samplerSlots(info.name(), "fragment", fres, bindingSlots);
			boolean points = info.primitiveTopology() == PrimitiveTopology.POINTS;
			Translated v = translate(vertex, uniformBindings, bindingSlots, vslots, vres, points);
			Translated f = translate(fragment, uniformBindings, bindingSlots, fslots, fres, false);
			if (DUMP_DIR != null) dump(info.name(), v, f);
			if (OVERRIDE_DIR != null) {
				v = override(info.name() + ".vs.metal", v);
				f = override(info.name() + ".fs.metal", f);
			}
			if (UNCACHED) {
				v = new Translated("// " + UNCACHED_NONCE + "\n" + v.msl, v.entry);
				f = new Translated("// " + UNCACHED_NONCE + "\n" + f.msl, f.entry);
			}
			t1 = System.nanoTime();
			vmsl = MemoryUtil.memUTF8(v.msl);
			fmsl = MemoryUtil.memUTF8(f.msl);
			vlib = Native.libraryNew(ctx, MemoryUtil.memAddress(vmsl), err, 4096);
			if (vlib == 0) throw new IllegalStateException(info.name() + " vertex: " + MemoryUtil.memUTF8(err) + "\n" + v.msl);
			flib = Native.libraryNew(ctx, MemoryUtil.memAddress(fmsl), err, 4096);
			if (flib == 0) throw new IllegalStateException(info.name() + " fragment: " + MemoryUtil.memUTF8(err) + "\n" + f.msl);
			t2 = System.nanoTime();
			long vname = MemoryUtil.memAddress(stack.UTF8(v.entry)), fname = MemoryUtil.memAddress(stack.UTF8(f.entry));
			DepthStencilState depth = info.depthStencilState();
			RenderPassLayout.Subpass subpass = Objects.requireNonNull(info.subpass(), info.name() + " has no RenderPassLayout.Subpass");
			int dsIdx = subpass.depthStencilAttachment();
			@Nullable GpuFormat dsFormat = dsIdx == RenderPassLayout.ATTACHMENT_UNUSED ? null
				: subpass.renderPassLayout().attachmentFormats().get(dsIdx);
			int depthMtlFormat = dsFormat != null && dsFormat.hasDepthAspect() ? MetalConst.pixelFormat(dsFormat) : 0;
			int stencilMtlFormat = dsFormat != null && dsFormat.hasStencilAspect() ? MetalConst.pixelFormat(dsFormat) : 0;
			if (GPU_COUNT) Native.gpuCountLabel(info.name());  // -Dmcms.metal.gpuCount: names the per-pipeline counts
			long pso = pipelineNewCounted(ctx, vlib, vname, flib, fname, describe(stack, info, depthMtlFormat), stencilMtlFormat, err, 4096);
			if (pso == 0) throw new IllegalStateException(info.name() + ": " + MemoryUtil.memUTF8(err));
			int compare = depth == null || depth.depthTest() == null ? 7 : MetalConst.compare(depth.depthTest());
			int writeDepth = depth != null && depth.writeDepth() ? 1 : 0;
			long depthState;
			StencilTest st = depth != null ? depth.stencilTest() : null;
			if (st != null) {
				StencilTest.PerFace fr = st.front(), bk = st.back();
				depthState = Native.depthStateStencilNew(ctx, compare, writeDepth,
					MetalConst.compare(fr.compare()), MetalConst.stencilOp(fr.fail()), MetalConst.stencilOp(fr.depthFail()), MetalConst.stencilOp(fr.pass()),
					fr.compareMask() & 0xFF, fr.writeMask() & 0xFF,
					MetalConst.compare(bk.compare()), MetalConst.stencilOp(bk.fail()), MetalConst.stencilOp(bk.depthFail()), MetalConst.stencilOp(bk.pass()),
					bk.compareMask() & 0xFF, bk.writeMask() & 0xFF);
			} else {
				depthState = Native.depthStateNew(ctx, compare, writeDepth);
			}
			if (depthState == 0) {
				Native.release(pso);
				throw new IllegalStateException(info.name() + ": couldn't create Metal depth stencil state");
			}
			MetalPipeline pipeline = new MetalPipeline(encoder, pso, 0, depthState, info, List.copyOf(uniforms), uniformBindings, bindingSlots, vslots, fslots);
			return pipeline;
		} finally {
			if (vmsl != null) MemoryUtil.memFree(vmsl);
			if (fmsl != null) MemoryUtil.memFree(fmsl);
			if (vlib != 0) Native.release(vlib);
			if (flib != 0) Native.release(flib);
			long t3 = System.nanoTime();
			synchronized (MetalPipeline.class) {
				compiled++;
				translateNs += t1 - t0;
				libraryNs += t2 - t1;
				stateNs += t3 - t2;
			}
		}
	}

	/** -Dmcms.metal.dumpMsl=DIR writes every pipeline's generated Metal source there, for reading what the GPU actually runs. */
	private static final @Nullable String DUMP_DIR = System.getProperty("mcms.metal.dumpMsl");
	/** -Dmcms.metal.overrideMsl=DIR uses DIR/NAME.{vs,fs}.metal instead of the generated source when present: shader experiments without a rebuild. */
	private static final @Nullable String OVERRIDE_DIR = System.getProperty("mcms.metal.overrideMsl");

	/**
	 * -Dmcms.metal.uncachedMsl=true gives every source a per-launch prefix so Metal's on-disk shader cache misses: what the
	 * first launch after install or a macOS update pays (about +0.7 s of boot on the M4 mini).
	 */
	private static final boolean UNCACHED = Boolean.getBoolean("mcms.metal.uncachedMsl");
	private static final long UNCACHED_NONCE = System.nanoTime();

	private static String fileName(String pipelineName) {
		return pipelineName.replaceAll("[^A-Za-z0-9._-]", "_");
	}

	private static void dump(String name, Translated v, Translated f) {
		try {
			Files.createDirectories(Path.of(DUMP_DIR));
			Files.writeString(Path.of(DUMP_DIR, fileName(name) + ".vs.metal"), v.msl);
			Files.writeString(Path.of(DUMP_DIR, fileName(name) + ".fs.metal"), f.msl);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static Translated override(String name, Translated generated) {
		Path file = Path.of(OVERRIDE_DIR, fileName(name));
		if (!Files.exists(file)) return generated;
		try {
			System.out.println("mcms-metal: using " + file);
			return new Translated(Files.readString(file), generated.entry);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static SpvModule shader(CompiledRenderPipeline.CreateInfo info, ShaderType type) {
		return info.shaders().stream().filter(s -> s.type() == type).findFirst()
			.orElseThrow(() -> new IllegalStateException(info.name() + " has no " + type + " shader"));
	}

	/** Packs the pipeline layout into the int array mc_pipeline_new_stencil reads (see mcmetal.m). */
	private static long describe(MemoryStack stack, CompiledRenderPipeline.CreateInfo info, int depthMtlFormat) {
		RenderPassLayout.Subpass subpass = info.subpass();
		GpuFormat @Nullable [] extraFormats = MetalBridge.extraColorFormats(info.name());
		ByteList colorIndices = subpass.colorAttachments();
		List<GpuFormat> attachmentFormats = subpass.renderPassLayout().attachmentFormats();
		List<ColorTargetState> colorStates = info.colorTargetStates();
		int colorCount = extraFormats != null ? extraFormats.length : colorIndices.size();
		IntBuffer d = stack.mallocInt(5 + info.vertexBuffers().size() * 3 + info.attribBindings().size() * 4 + colorCount * 9);
		List<CompiledRenderPipeline.CreateInfo.VertexBuffer> buffers = info.vertexBuffers();
		List<CompiledRenderPipeline.CreateInfo.AttribBinding> attributes = info.attribBindings();
		d.put(buffers.size());
		for (CompiledRenderPipeline.CreateInfo.VertexBuffer vb : buffers) d.put(MetalConst.VERTEX_BUFFER_BASE + vb.bufferSlot()).put(vb.stride()).put(vb.stepRate());
		d.put(attributes.size());
		for (CompiledRenderPipeline.CreateInfo.AttribBinding a : attributes) {
			d.put(a.location()).put(MetalConst.VERTEX_BUFFER_BASE + a.bufferSlot()).put(a.offset()).put(MetalConst.vertexFormat(a.format()));
		}
		d.put(colorCount);
		for (int i = 0; i < colorCount; i++) {
			int pixelFormat;
			if (extraFormats != null) {
				if (extraFormats[i] == null) {
					d.put(new int[9]);
					continue;
				}
				pixelFormat = MetalConst.pixelFormat(extraFormats[i]);
			} else {
				int attIdx = colorIndices.getByte(i);
				if (attIdx == RenderPassLayout.ATTACHMENT_UNUSED) {
					d.put(new int[9]);
					continue;
				}
				pixelFormat = MetalConst.pixelFormat(attachmentFormats.get(attIdx));
			}
			@Nullable ColorTargetState c = i < colorStates.size() ? colorStates.get(i) : null;
			if (c == null) {
				// Attachment exists in the subpass, so Metal requires matching pixelFormat with writeMask = None.
				d.put(pixelFormat).put(0).put(new int[] {0, 1, 0, 0, 1, 0, 0});
				continue;
			}
			// MTLColorWriteMask is ABGR-ordered (red = 8), renderpearl's is RGBA-ordered (red = 1).
			int mask = (c.writeRed() ? 8 : 0) | (c.writeGreen() ? 4 : 0) | (c.writeBlue() ? 2 : 0) | (c.writeAlpha() ? 1 : 0);
			d.put(pixelFormat).put(mask);
			if (c.blendFunction().isPresent()) {
				var b = c.blendFunction().get();
				d.put(1).put(MetalConst.blendFactor(b.color().sourceFactor())).put(MetalConst.blendFactor(b.color().destFactor())).put(MetalConst.blendOp(b.color().op()))
					.put(MetalConst.blendFactor(b.alpha().sourceFactor())).put(MetalConst.blendFactor(b.alpha().destFactor())).put(MetalConst.blendOp(b.alpha().op()));
			} else {
				d.put(new int[] {0, 1, 0, 0, 1, 0, 0});
			}
		}
		d.put(depthMtlFormat);
		d.put(MetalConst.topologyClass(info.primitiveTopology()));
		return MemoryUtil.memAddress(d.flip());
	}

	private record Translated(String msl, String entry) {
	}

	/**
	 * -Dmcms.metal.mslCache (default on): SPIRV-Cross's output for a module is a pure function of the inputs mslKey hashes (and of
	 * this mod's and SPIRV-Cross's versions), so it is kept on disk under <game dir>/quicksilver/msl-cache/ and read back on the
	 * next launch instead of translated again (the translation is ~0.15-0.3 s of every startup on the main thread).
	 */
	private static final String MSL_MODE = System.getProperty("mcms.metal.mslCache", "true");
	/** true: use the cache; verify: use it and also translate every hit, counting any difference (mslCacheMismatches); false: off. */
	private static final boolean MSL_CACHE = MSL_MODE.equals("true") || MSL_MODE.equals("verify");
	static final java.util.concurrent.atomic.AtomicInteger mslMismatches = new java.util.concurrent.atomic.AtomicInteger();
	private static final Path MSL_DIR = MSL_CACHE ? (System.getProperty("mcms.metal.mslCacheDir") != null
		? Path.of(System.getProperty("mcms.metal.mslCacheDir"))
		: net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().resolve("quicksilver").resolve("msl-cache")) : null;
	/**
	 * What the translation depends on besides its inputs: this class's code (options, bindings) and the SPIRV-Cross build.
	 * Bump this whenever a change to the translation options should invalidate every cached MSL file.
	 */
	private static final int TRANSLATION_VERSION = 5;
	private static final String MSL_KEY_SALT = MSL_CACHE ? mslSalt() : null;

	private static String mslSalt() {
		try (java.io.InputStream in = MetalPipeline.class.getResourceAsStream("MetalPipeline.class")) {
			byte[] code = in.readAllBytes();
			return "mcms-msl-" + TRANSLATION_VERSION + "|" + java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(code))
				+ "|" + org.lwjgl.Version.getVersion();
		} catch (Exception e) {
			throw new IllegalStateException("mslCache salt", e);
		}
	}
	static final java.util.concurrent.atomic.AtomicInteger mslHits = new java.util.concurrent.atomic.AtomicInteger();
	static final java.util.concurrent.atomic.AtomicInteger mslMisses = new java.util.concurrent.atomic.AtomicInteger();

	/** points: the pipeline draws points, so its vertex function may write point_size (ignored for fragment modules). */
	private static Translated translate(SpvModule module, int[] uniformBindings, int bindingSlots, int[] samplerSlots, SpirvResources resources,
			boolean points) {
		if (!MSL_CACHE) return translateNow(module, uniformBindings, bindingSlots, samplerSlots, resources, points);
		String key;
		try {
			key = mslKey(MSL_KEY_SALT, module.type(), module.entryPoint(), module.spv(), uniformBindings, bindingSlots, samplerSlots,
				resources.combined, points);
		} catch (java.security.NoSuchAlgorithmException e) {
			return translateNow(module, uniformBindings, bindingSlots, samplerSlots, resources, points);
		}
		java.nio.file.Path file = MSL_DIR.resolve(key);
		try {
			String text = java.nio.file.Files.readString(file);
			int nl = text.indexOf('\n');
			if (nl > 0) {
				mslHits.incrementAndGet();
				Translated hit = new Translated(text.substring(nl + 1), text.substring(0, nl));
				if (MSL_MODE.equals("verify") && !hit.equals(translateNow(module, uniformBindings, bindingSlots, samplerSlots, resources, points))) mslMismatches.incrementAndGet();
				return hit;
			}
		} catch (java.io.IOException missing) {
			// not cached yet
		}
		Translated t = translateNow(module, uniformBindings, bindingSlots, samplerSlots, resources, points);
		mslMisses.incrementAndGet();
		try {
			java.nio.file.Files.createDirectories(MSL_DIR);
			java.nio.file.Path tmp = java.nio.file.Files.createTempFile(MSL_DIR, key, ".tmp");
			try {
				java.nio.file.Files.writeString(tmp, t.entry + "\n" + t.msl);
				try {
					java.nio.file.Files.move(tmp, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
				} catch (java.nio.file.AtomicMoveNotSupportedException fallback) {
					java.nio.file.Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
				}
			} finally {
				java.nio.file.Files.deleteIfExists(tmp);
			}
		} catch (java.io.IOException e) {
			// a cache that can't be written is just a slower launch
		}
		return t;
	}

	/**
	 * The disk cache's key for one module's translation: every input translateNow reads. The salt covers this class's own code (the
	 * SPIRV-Cross options, bind, compareSamplers, the samplerSlots rule), TRANSLATION_VERSION and SPIRV-Cross's build. The sampler
	 * slots and SpirvResources' reading of the module (which binding is sampled, only fetched, a depth image or an array) are hashed
	 * as data, because code outside this class makes them: with only this class's bytes in the salt, a release that changed
	 * SpirvResources alone would have served old MSL with old sampler slots until the cache was deleted (review of 0.3.1, finding 3;
	 * no release had done so).
	 */
	static String mslKey(String salt, ShaderType stage, String entry, ByteBuffer spv, int[] uniformBindings, int bindingSlots,
			int[] samplerSlots, List<SpirvResources.Combined> combined, boolean points) throws java.security.NoSuchAlgorithmException {
		java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
		md.update(salt.getBytes(java.nio.charset.StandardCharsets.UTF_8));
		md.update((byte) stage.ordinal());
		// The entry name and each list after its length, so neighbours cannot trade bytes.
		byte[] name = entry.getBytes(java.nio.charset.StandardCharsets.UTF_8);
		ByteBuffer bb = ByteBuffer.allocate(4 * (5 + uniformBindings.length + samplerSlots.length) + name.length + 9 * combined.size());
		bb.putInt(name.length).put(name);
		bb.putInt(bindingSlots);
		bb.putInt(uniformBindings.length);
		for (int b : uniformBindings) bb.putInt(b);
		bb.putInt(samplerSlots.length);
		for (int s : samplerSlots) bb.putInt(s);
		bb.putInt(combined.size());
		for (SpirvResources.Combined c : combined) {
			bb.putInt(c.set()).putInt(c.binding()).put((byte) ((c.depth() ? 1 : 0) | (c.sampled() ? 2 : 0) | (c.array() ? 4 : 0)));
		}
		md.update(bb.array());
		if (stage == ShaderType.VERTEX) md.update((byte) (points ? 1 : 0));
		md.update(spv.duplicate());
		return java.util.HexFormat.of().formatHex(md.digest());
	}

	private static Translated translateNow(SpvModule module, int[] uniformBindings, int bindingSlots, int[] samplerSlots, SpirvResources resources,
			boolean points) {
		boolean vertex = module.type() == ShaderType.VERTEX;
		int model = vertex ? Spv.SpvExecutionModelVertex : Spv.SpvExecutionModelFragment;
		IntBuffer spirv = module.spv().duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asIntBuffer();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			PointerBuffer out = stack.callocPointer(1);
			check(0, spvc_context_create(out), "context");
			long context = out.get(0);
			try {
				check(context, spvc_context_parse_spirv(context, spirv, spirv.remaining(), out), "parse");
				long ir = out.get(0);
				check(context, spvc_context_create_compiler(context, SPVC_BACKEND_MSL, ir, SPVC_CAPTURE_MODE_TAKE_OWNERSHIP, out), "compiler");
				long compiler = out.get(0);
				check(context, spvc_compiler_create_compiler_options(compiler, out), "options");
				long options = out.get(0);
				spvc_compiler_options_set_uint(options, SPVC_COMPILER_OPTION_MSL_VERSION, 30000);
				spvc_compiler_options_set_uint(options, SPVC_COMPILER_OPTION_MSL_PLATFORM, SPVC_MSL_PLATFORM_MACOS);
				spvc_compiler_options_set_bool(options, SPVC_COMPILER_OPTION_MSL_TEXTURE_BUFFER_NATIVE, true);
				// Metal refuses a fragment function whose colour output has fewer components than the target's pixel format ("fragment
				// shader color output does not have enough components for the pixel format"), where Vulkan leaves the missing ones
				// undefined: Photon v1.4 writes vec3 into RGBA8 and RGBA16F targets. MoltenVK pads every output to four components
				// (SPIRVToMSLConverter.cpp), and so does this backend; a target with fewer components keeps only its own.
				spvc_compiler_options_set_bool(options, SPVC_COMPILER_OPTION_MSL_PAD_FRAGMENT_OUTPUT_COMPONENTS, true);
				if (vertex) {
					spvc_compiler_options_set_bool(options, SPVC_COMPILER_OPTION_FLIP_VERTEX_Y, true);
					// Metal refuses a line or triangle pipeline whose vertex function writes point_size; OpenGL ignores it there
					spvc_compiler_options_set_bool(options, SPVC_COMPILER_OPTION_MSL_ENABLE_POINT_SIZE_BUILTIN, points);
				}
				check(context, spvc_compiler_install_compiler_options(compiler, options), "install options");
				for (int b : uniformBindings) bind(stack, compiler, model, 0, b, b, samplerSlots[b] >= 0 ? samplerSlots[b] : b);
				bind(stack, compiler, model, SPVC_MSL_PUSH_CONSTANT_DESC_SET, SPVC_MSL_PUSH_CONSTANT_BINDING, MetalConst.PUSH_CONSTANTS_INDEX,
					MetalConst.PUSH_CONSTANTS_INDEX);
				compareSamplers(stack, context, compiler);
				fetchSamplers(stack, context, compiler, resources, bindingSlots);
				check(context, spvc_compiler_compile(compiler, out), "compile");
				String msl = MemoryUtil.memUTF8(out.get(0));
				return new Translated(msl, spvc_compiler_get_cleansed_entry_point_name(compiler, module.entryPoint(), model));
			} finally {
				spvc_context_destroy(context);
			}
		}
	}

	static void bind(MemoryStack stack, long compiler, int model, int set, int binding, int slot, int samplerSlot) {
		SpvcMslResourceBinding b = SpvcMslResourceBinding.calloc(stack);
		spvc_msl_resource_binding_init(b);
		b.stage(model).desc_set(set).binding(binding).msl_buffer(slot).msl_texture(slot).msl_sampler(samplerSlot);
		spvc_compiler_msl_add_resource_binding(compiler, b);
	}

	/**
	 * A depth-reference read (GLSL sampler2DShadow) becomes sample_compare on a depth2d, which needs a sampler with a compare
	 * function. renderpearl's GpuSampler cannot describe one, so every sampler bound through it compares with Metal's default
	 * "never" and every such read answers 0: the whole scene in shadow. The sampler of each depth image becomes an MSL constexpr
	 * sampler instead (until E10, the one Vitrail bound for the same reads on Vulkan, ShadowCompare.sampler): linear, clamp to
	 * edge, compare LEQUAL, base level only. The texture stays at its slot; the sampler
	 * bound at that slot is not read.
	 */
	static void compareSamplers(MemoryStack stack, long context, long compiler) {
		PointerBuffer out = stack.callocPointer(1);
		check(context, spvc_compiler_create_shader_resources(compiler, out), "resources");
		long resources = out.get(0);
		PointerBuffer list = stack.callocPointer(1), count = stack.callocPointer(1);
		check(context, spvc_resources_get_resource_list_for_type(resources, SPVC_RESOURCE_TYPE_SAMPLED_IMAGE, list, count), "sampled images");
		for (SpvcReflectedResource image : SpvcReflectedResource.create(list.get(0), (int) count.get(0))) {
			if (!spvc_type_get_image_is_depth(spvc_compiler_get_type_handle(compiler, image.base_type_id()))) continue;
			SpvcMslConstexprSampler sampler = SpvcMslConstexprSampler.calloc(stack);
			spvc_msl_constexpr_sampler_init(sampler);
			sampler.min_filter(SPVC_MSL_SAMPLER_FILTER_LINEAR).mag_filter(SPVC_MSL_SAMPLER_FILTER_LINEAR).mip_filter(SPVC_MSL_SAMPLER_MIP_FILTER_NONE)
				.s_address(SPVC_MSL_SAMPLER_ADDRESS_CLAMP_TO_EDGE).t_address(SPVC_MSL_SAMPLER_ADDRESS_CLAMP_TO_EDGE).r_address(SPVC_MSL_SAMPLER_ADDRESS_CLAMP_TO_EDGE)
				.compare_enable(true).compare_func(SPVC_MSL_SAMPLER_COMPARE_FUNC_LESS_EQUAL);
			int set = spvc_compiler_get_decoration(compiler, image.id(), Spv.SpvDecorationDescriptorSet);
			int binding = spvc_compiler_get_decoration(compiler, image.id(), Spv.SpvDecorationBinding);
			check(context, spvc_compiler_msl_remap_constexpr_sampler_by_binding(compiler, set, binding, sampler), "comparison sampler");
		}
	}

	/** Sampler slots a Metal stage has (the runtime compiler refuses [[sampler(16)]] and up). */
	static final int MAX_SAMPLERS = 16;

	/**
	 * M4, wide sampler tables: the sampler slot of each binding of one stage, numbered without gaps in binding order, for the textures
	 * the stage samples through their sampler; -1 for every other binding. SPIRV-Cross gives every combined image sampler a sampler
	 * argument, and this backend used to number it after its texture, so a stage with a texture at binding 16 or above failed even
	 * with fewer than 16 samplers (Complementary's VERYHIGH composite1, its ULTRA composite). Depth images take the constant
	 * comparison sampler (compareSamplers) and textures the stage only fetches from a constant one (fetchSamplers), neither a slot.
	 * A stage that samples more than 16 textures cannot be built without argument buffers, which this backend does not make: it is
	 * refused here with the names (spec S5). So is an array of combined image samplers: SPIRV-Cross gives it one texture and one
	 * sampler slot per element, but this backend binds one texture and one sampler per uniform, so the elements after the first
	 * would sit on the slots of the next bindings and miss the 16-slot count (review of 0.3.1, finding 10; no shader of the game,
	 * Sodium or Distant Horizons declares one).
	 */
	static int[] samplerSlots(String pipeline, String stage, SpirvResources resources, int bindings) {
		List<String> arrays = resources.combined.stream().filter(SpirvResources.Combined::array).map(SpirvResources.Combined::name).toList();
		if (!arrays.isEmpty()) {
			throw new IllegalStateException("mcms-metal: " + pipeline + ": its " + stage + " stage declares an array of samplers, which this"
				+ " backend cannot bind (one texture and one sampler slot per uniform): " + arrays);
		}
		int[] slots = new int[bindings];
		Arrays.fill(slots, -1);
		List<SpirvResources.Combined> sampled = resources.combined.stream()
			.filter(c -> c.set() == 0 && c.binding() >= 0 && c.binding() < bindings && !c.depth() && c.sampled())
			.sorted(Comparator.comparingInt(SpirvResources.Combined::binding)).toList();
		if (sampled.size() > MAX_SAMPLERS) {
			throw new IllegalStateException("mcms-metal: " + pipeline + ": its " + stage + " stage samples " + sampled.size()
				+ " textures through samplers, past the " + MAX_SAMPLERS + " sampler slots of a Metal stage (argument buffers would lift the"
				+ " limit; this backend has none): " + sampled.stream().map(SpirvResources.Combined::name).toList());
		}
		for (int k = 0; k < sampled.size(); k++) slots[sampled.get(k).binding()] = k;
		return slots;
	}

	/** A constant nearest, clamp-to-edge sampler for each combined image sampler of set 0 the module only fetches from (samplerSlots). */
	static void fetchSamplers(MemoryStack stack, long context, long compiler, SpirvResources resources, int bindings) {
		for (SpirvResources.Combined c : resources.combined) {
			if (c.sampled() || c.depth() || c.set() != 0 || c.binding() < 0 || c.binding() >= bindings) continue;
			SpvcMslConstexprSampler sampler = SpvcMslConstexprSampler.calloc(stack);
			spvc_msl_constexpr_sampler_init(sampler);
			sampler.min_filter(SPVC_MSL_SAMPLER_FILTER_NEAREST).mag_filter(SPVC_MSL_SAMPLER_FILTER_NEAREST).mip_filter(SPVC_MSL_SAMPLER_MIP_FILTER_NONE)
				.s_address(SPVC_MSL_SAMPLER_ADDRESS_CLAMP_TO_EDGE).t_address(SPVC_MSL_SAMPLER_ADDRESS_CLAMP_TO_EDGE).r_address(SPVC_MSL_SAMPLER_ADDRESS_CLAMP_TO_EDGE);
			check(context, spvc_compiler_msl_remap_constexpr_sampler_by_binding(compiler, c.set(), c.binding(), sampler), "fetch-only sampler");
		}
	}

	static void check(long context, int result, String step) {
		if (result != 0) {
			throw new IllegalStateException("SPIRV-Cross " + step + " failed: " + (context != 0 ? spvc_context_get_last_error_string(context) : result));
		}
	}

	@Override
	public boolean isClosed() {
		return this.closed;
	}

	@Override
	public void close() {
		if (!this.closed) {
			this.closed = true;
			this.encoder.releaseLater(this.withDepth);
			if (this.withoutDepth != 0) this.encoder.releaseLater(this.withoutDepth);
			this.encoder.releaseLater(this.depthState);
		}
	}

	/** Native.pipelineNewStencil, counted per frame by the frame log (-Dmcms.metal.frameLog). */
	private static long pipelineNewCounted(long ctx, long vlib, long vname, long flib, long fname, long desc, int stencilFormat, long err, int errLength) {
		if (FrameLog.ON) FrameLog.op(FrameLog.PIPELINES, 1);
		return Native.pipelineNewStencil(ctx, vlib, vname, flib, fname, desc, stencilFormat, err, errLength);
	}
}
