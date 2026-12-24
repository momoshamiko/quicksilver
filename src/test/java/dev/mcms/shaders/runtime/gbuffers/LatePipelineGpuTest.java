// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.gbuffers;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.frontend.FrontendCommandEncoder;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import dev.mcms.metal.BackendPassHarness;
import dev.mcms.metal.MetalBridge;
import dev.mcms.shaders.pack.DimensionPrograms;
import dev.mcms.shaders.pack.PackModel;
import dev.mcms.shaders.pack.PackSource;
import dev.mcms.shaders.pack.StandardMacros;
import dev.mcms.shaders.runtime.uniforms.CustomUniforms;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A game pipeline made after the set was built still draws (ADR 0017). Minecraft 26.4 makes the pipelines of a mod's own
 * entity variants at their first draw, so no list the engine reads at the load can hold them: before the fix every draw of
 * such a pipeline was dropped for as long as the set lived (Elytra Contrails' XP trails, 2026-12-23). The plans here come
 * from the real build of a pack whose programs write two targets, so the late pipeline needs a copy, as in the game.
 */
@Tag("gpu")
class LatePipelineGpuTest {

	private static final int W = 32, H = 32;
	private static final VertexFormat FORMAT = DefaultVertexFormat.POSITION;
	private static final String LATE = "testmod:pipeline/entity_late_glow";
	private static final GpuFormat[] FORMATS = {GpuFormat.RGBA8_UNORM, GpuFormat.RGBA8_UNORM};
	private static final float[] TRIANGLE = {-0.9f, -0.9f, 0.5f, 0.9f, -0.9f, 0.5f, 0f, 0.9f, 0.5f};

	private static final String VERTEX = "#version 120\nvoid main() { gl_Position = ftransform(); }\n";
	private static final String FRAGMENT = """
		#version 120
		/* DRAWBUFFERS:01 */
		void main() { gl_FragData[0] = vec4(1.0); gl_FragData[1] = vec4(1.0); }
		""";

	private static @Nullable String previousMslCache;

	@TempDir
	Path dir;
	private GpuDevice device;
	private Object encoder;
	private GbufferPlans plans;
	private GbufferDelegate delegate;
	private SpvModule vertex, fragment;
	private final List<CompiledRenderPipeline> compiled = new ArrayList<>();
	/** The copies the engine asked the game to compile. */
	private final List<String> copies = new ArrayList<>();

	@BeforeAll
	static void disableMslCache() {
		previousMslCache = System.getProperty("mcms.metal.mslCache");
		System.setProperty("mcms.metal.mslCache", "false");  // headless tests have no game directory for the cache
	}

	@AfterAll
	static void restoreMslCache() {
		if (previousMslCache == null) {
			System.clearProperty("mcms.metal.mslCache");
		} else {
			System.setProperty("mcms.metal.mslCache", previousMslCache);
		}
	}

	@BeforeEach
	void build() throws Exception {
		this.device = BackendPassHarness.newDevice();
		this.encoder = MetalBridge.encoder(
			((FrontendCommandEncoder) ((FrontendGpuDevice) this.device).createCommandEncoder()).backend());
		Path shaders = Files.createDirectories(this.dir.resolve("shaders"));
		for (String program : List.of("gbuffers_basic", "gbuffers_hand", "shadow")) {
			Files.writeString(shaders.resolve(program + ".vsh"), VERTEX);
			Files.writeString(shaders.resolve(program + ".fsh"), FRAGMENT);
		}
		PackModel model;
		try (PackSource source = PackSource.open(this.dir)) {
			model = PackModel.load(source, StandardMacros.engine(), "en_us", new Properties());
		}
		DimensionPrograms dimension = model.rootFolder();
		this.plans = GbufferPlans.build(MetalBridge.ctx(this.encoder), model, dimension, CustomUniforms.of(model),
			dimension.union().colorFormats(), List.of(pipeline("minecraft:pipeline/entity_solid")), copy -> null);
		this.delegate = new GbufferDelegate(this.plans, new BoundPolygonModeGpuTest.MinimalBindings());
		this.vertex = BoundPolygonModeGpuTest.compileSpv(this.device, "late_vs", BoundPolygonModeGpuTest.GAME_VS,
			ShaderType.VERTEX);
		this.fragment = BoundPolygonModeGpuTest.compileSpv(this.device, "late_fs", BoundPolygonModeGpuTest.GAME_FS,
			ShaderType.FRAGMENT);
		assertEquals(2, this.plans.targets(GbufferPhase.TRANSLUCENT).length, "the pack writes two targets (the premise)");
		assertNull(this.plans.planOf(LATE), "the build does not know the late pipeline (the premise)");
	}

	@AfterEach
	void close() {
		this.delegate.close();
		this.plans.close();
		this.compiled.forEach(CompiledRenderPipeline::close);
		this.vertex.close();
		this.fragment.close();
		this.device.close();
	}

	@Test
	void itDrawsFromTheFrameAfterItsFirstDraw() {
		RenderPipeline late = pipeline(LATE);
		BackendRenderPipeline backend = compile(late);
		assertEquals(0, draw(backend), "the first frame's draw has no plan");
		this.delegate.planMissing(only(backend, late), copier());
		assertEquals(255, draw(backend), "the next frame draws it with its own shader");
		assertEquals(List.of(), this.delegate.warnings(), "a pipeline that is planned is no dropped one");
	}

	@Test
	void everyCompiledObjectOfItSharesOnePlan() {
		// The game compiles one pipeline per pass layout, so one frame can bind two objects of the same pipeline.
		RenderPipeline late = pipeline(LATE);
		BackendRenderPipeline first = compile(late), second = compile(late);
		draw(first);
		draw(second);
		this.delegate.planMissing(backend -> backend == first || backend == second ? late : null, copier());
		int made = this.copies.size();
		assertTrue(made > 0, "the late pipeline draws through copies");
		assertEquals(Set.copyOf(this.copies).size() * 2, made, "each copy compiles once with and once without depth");
		assertEquals(255, draw(first));
		assertEquals(255, draw(second));
		BackendRenderPipeline third = compile(late);
		assertEquals(255, draw(third), "a later object finds the plan at its first draw");
		this.delegate.planMissing(backend -> {
			throw new AssertionError("nothing is missing any more");
		}, copier());
	}

	@Test
	void itAddsNoPackProgramToTheSet() {
		// What the set's programs sample is read once, at the install (the phase copies, the depth copies, the shadow cull).
		List<GbufferPlans.PackVariant> before = this.plans.packVariants();
		assertFalse(before.isEmpty(), "the listed pipeline draws through the pack (the premise)");
		RenderPipeline late = pipeline(LATE);
		BackendRenderPipeline backend = compile(late);
		draw(backend);
		this.delegate.planMissing(only(backend, late), copier());
		assertEquals(Set.copyOf(before), Set.copyOf(this.plans.packVariants()));
		GbufferPlans.Plan plan = this.plans.planOf(LATE, new int[] {FORMAT.getVertexSize()});
		assertNotNull(plan);
		for (GbufferPhase phase : new GbufferPhase[] {GbufferPhase.OPAQUE, GbufferPhase.TRANSLUCENT}) {
			for (GbufferMapping.Domain domain : GbufferMapping.Domain.values()) {
				assertInstanceOf(GbufferPlans.GameVariant.class, plan.variant(PassKind.GBUFFERS, phase, domain));
				assertInstanceOf(GbufferPlans.GameVariant.class, plan.variant(PassKind.HAND, phase, domain));
				assertNull(plan.variant(PassKind.SHADOW, phase, domain), "the game's shader never draws a shadow map");
			}
		}
	}

	@Test
	void aPipelineTheGameDoesNotHoldIsReportedOnce() {
		BackendRenderPipeline stranger = compile(pipeline(LATE));
		for (int frame = 0; frame < 3; frame++) {
			assertEquals(0, draw(stranger));
			this.delegate.planMissing(backend -> null, copier());
		}
		assertEquals(1, this.delegate.warnings().size(), () -> this.delegate.warnings().toString());
		assertTrue(this.delegate.warnings().get(0).contains(LATE));
	}

	@Test
	void aPipelineThatCannotBePlannedIsReportedAndTheGameGoesOn() {
		RenderPipeline late = pipeline(LATE);
		BackendRenderPipeline backend = compile(late);
		for (int frame = 0; frame < 3; frame++) {
			assertEquals(0, draw(backend));
			this.delegate.planMissing(only(backend, late), copy -> {
				throw new IllegalStateException("the copy failed");
			});
		}
		assertEquals(1, this.delegate.warnings().size(), () -> this.delegate.warnings().toString());
		assertTrue(this.delegate.warnings().get(0).contains("the copy failed"));
	}

	@Test
	void aCopyTheGameRefusesDrawsOnceItCompilesAndNotAfterTheGameClosesIt() {
		// The game's compile returns nothing for a refused copy (GbufferPlans.renderThreadCopier); a set that becomes active
		// again asks for the pending copies once more (completeCopies), the late ones too.
		RenderPipeline late = pipeline(LATE);
		BackendRenderPipeline backend = compile(late);
		draw(backend);
		this.delegate.planMissing(only(backend, late), copy -> null);
		assertEquals(0, draw(backend), "a refused copy draws nothing");
		assertEquals(1, this.delegate.warnings().size(), () -> this.delegate.warnings().toString());
		this.plans.completeCopies(copier());
		assertEquals(255, draw(backend));
		List<CompiledRenderPipeline> made = this.compiled.subList(1, this.compiled.size());
		assertEquals(this.copies.size(), made.size(), "everything compiled after the pipeline itself is a copy (the premise)");
		made.forEach(CompiledRenderPipeline::close);  // a resource reload closes the game's cache before the set goes
		made.clear();
		assertEquals(0, draw(backend), "a closed copy is never drawn with");
	}

	@Test
	void aSetThatBecomesActiveAgainStillHasItsPlan() {
		RenderPipeline late = pipeline(LATE);
		BackendRenderPipeline backend = compile(late);
		draw(backend);
		this.delegate.planMissing(only(backend, late), copier());
		this.delegate.close();  // another dimension's set takes over, then this one returns: a new delegate over the same plans
		this.delegate = new GbufferDelegate(this.plans, new BoundPolygonModeGpuTest.MinimalBindings());
		assertEquals(255, draw(backend), "it draws at once, with no missed frame");
	}

	@Test
	void sodiumsTerrainIsNeverALatePipeline() {
		// Its compact meshes of the install frame are skipped on purpose; the engine plans its terrain itself.
		BackendRenderPipeline sodium = compile(pipeline("sodium:pipeline/solid_terrain"));
		assertEquals(0, draw(sodium));
		this.delegate.planMissing(backend -> {
			throw new AssertionError("Sodium's terrain was looked up");
		}, copier());
	}

	@Test
	void theGamesCacheNamesThePipelineOfACompiledObject() {
		RenderPipeline late = pipeline(LATE), other = pipeline("testmod:pipeline/entity_other");
		RenderPassLayout.Subpass subpass = GbufferPlans.subpassFor("late", new GpuFormat[] {FORMATS[0]}, false);
		CompiledRenderPipeline compiledLate = compileWith(late, subpass), compiledOther = compileWith(other, subpass);
		Map<PipelineCache.Key, CompiledRenderPipeline> cache = Map.of(new PipelineCache.Key(late, subpass), compiledLate,
			new PipelineCache.Key(other, subpass), compiledOther);
		assertSame(late, GamePipelines.find(GbufferPlans.backendOf(compiledLate), cache));
		assertSame(other, GamePipelines.find(GbufferPlans.backendOf(compiledOther), cache));
		assertNull(GamePipelines.find(new Object(), cache));
	}

	private static Function<Object, @Nullable RenderPipeline> only(BackendRenderPipeline backend, RenderPipeline game) {
		return asked -> asked == backend ? game : null;
	}

	/** The game's compile of a copy, against the subpass the engine asks for. */
	private GbufferPlans.GameCopier copier() {
		return new GbufferPlans.GameCopier() {
			@Override
			public Object compile(RenderPipeline copy) {
				throw new AssertionError("a copy compiles against its subpass");
			}

			@Override
			public Object compile(RenderPipeline copy, RenderPassLayout.Subpass subpass) {
				LatePipelineGpuTest.this.copies.add(copy.getLocation().toString());
				return compileWith(copy, subpass);
			}
		};
	}

	private BackendRenderPipeline compile(RenderPipeline pipeline) {
		return (BackendRenderPipeline) GbufferPlans.backendOf(
			compileWith(pipeline, GbufferPlans.subpassFor("late", new GpuFormat[] {FORMATS[0]}, false)));
	}

	private CompiledRenderPipeline compileWith(RenderPipeline pipeline, RenderPassLayout.Subpass subpass) {
		CompiledRenderPipeline made = BoundPolygonModeGpuTest.compilePipeline(this.device, pipeline, this.vertex,
			this.fragment, subpass);
		this.compiled.add(made);
		return made;
	}

	/** One frame that draws a triangle with the pipeline in the translucent phase; the red of its middle in colortex0. */
	private int draw(BackendRenderPipeline pipeline) {
		long ctx = MetalBridge.ctx(this.encoder), enc = MetalBridge.enc(this.encoder);
		long[] targets = {MetalBridge.newTexture(ctx, FORMATS[0], W, H, true), MetalBridge.newTexture(ctx, FORMATS[1], W, H, true)};
		long read = MetalBridge.newBuffer(ctx, (long) W * H * 4);
		ByteBuffer bytes = BoundPolygonModeGpuTest.floatBytes(TRIANGLE);
		try (GpuBuffer vertices = this.device.createBuffer(() -> "late_vertices", GpuBuffer.USAGE_VERTEX, bytes)) {
			MetalBridge.renderBegin(enc, targets, new float[][] {{0f, 0f, 0f, 1f}, {0f, 0f, 0f, 1f}}, 0L, false, 1f, W, H);
			this.delegate.phase(GbufferPhase.TRANSLUCENT);
			this.delegate.reversedDepth(false);
			this.delegate.begin(enc, false);
			RenderPassBackend pass = BackendPassHarness.openPass(this.encoder, false, W, H, this.delegate);
			pass.setVertexBuffer(0, vertices.slice(0, bytes.capacity()));
			pass.setPipeline(pipeline);
			pass.draw(3, 1, 0, 0);
			this.delegate.end(enc);
			MetalBridge.endEncoders(enc);
			MetalBridge.readTexture(enc, targets[0], W, H, 4, read);
			MetalBridge.commitAndWait(enc);
			byte[] pixels = MemorySegment.ofAddress(MetalBridge.bufferContents(read)).reinterpret((long) W * H * 4)
				.toArray(JAVA_BYTE);
			return pixels[(H / 2 * W + W / 2) * 4] & 0xFF;
		} finally {
			MetalBridge.release(read);
			for (long target : targets) {
				MetalBridge.release(target);
			}
		}
	}

	private static RenderPipeline pipeline(String location) {
		return RenderPipeline.builder()
			.withLocation(Identifier.parse(location))
			.withVertexShader(Identifier.fromNamespaceAndPath("minecraft", "core/position"))
			.withFragmentShader(Identifier.fromNamespaceAndPath("minecraft", "core/position"))
			.withDepthStencilState(Optional.empty())
			.withCull(false)
			.withVertexBinding(0, FORMAT)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.withColorTargetState(ColorTargetState.DEFAULT)
			.build();
	}
}
