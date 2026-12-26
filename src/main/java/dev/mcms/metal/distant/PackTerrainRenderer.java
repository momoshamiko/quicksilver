// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.distant;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainRenderPass;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiTerrainRenderer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiTerrainBufferContainer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiVertexBufferWrapper;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiBeforeBufferRenderEvent;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiBeforeRenderPassEvent;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.api.objects.math.DhApiVec3f;
import com.seibel.distanthorizons.api.objects.math.DhApiVec3i;
import com.seibel.distanthorizons.api.objects.util.IDhApiReadOnlyList;
import com.seibel.distanthorizons.common.render.blaze.BlazeDhMetaRenderer;
import com.seibel.distanthorizons.common.render.blaze.wrappers.RenderPassWrapper;
import com.seibel.distanthorizons.core.render.RenderParam;
import com.seibel.distanthorizons.core.util.math.DhVec3d;
import com.seibel.distanthorizons.coreapi.DependencyInjection.ApiEventInjector;
import dev.mcms.shaders.runtime.Engine;
import dev.mcms.shaders.runtime.gbuffers.DistantPipelines;
import dev.mcms.shaders.runtime.gbuffers.EngineRedirector;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Draws Distant Horizons 3.5.0's terrain from vertex buffers ({@link PackVertexBuffer}) while a shader pack draws DH (ADR 0019). The pass
 * has DH's label and the draws have DH's pipeline names, so the engine redirects the pass into the pack's targets and draws it through
 * {@code dh_terrain} and {@code dh_water}, as it does with DH 3.4's own renderer. Nothing of DH's own look is drawn here: DH's uniforms,
 * light map and texture atlas are not bound, since the engine never read them.
 */
final class PackTerrainRenderer implements IDhApiTerrainRenderer {

	private static final Logger LOG = LoggerFactory.getLogger("Quicksilver");
	private static final Supplier<String> PASS_LABEL = () -> EngineRedirector.DISTANT_TERRAIN_PASS;

	private final DhApiBeforeBufferRenderEvent.EventParam bufferEvent = new DhApiBeforeBufferRenderEvent.EventParam();
	private final DhApiVec3f bufferPosition = new DhApiVec3f();
	/** Set for good when the game cannot compile the pipeline, which only a broken shader file can do: it would try again at every pass. */
	private boolean pipelineFailed;

	/** Told each draw's position relative to the camera, just before the draw. */
	interface Placement {
		void next(float x, float y, float z);
	}

	@Override
	public void render(DhApiRenderParam params, EDhApiTerrainRenderPass pass,
			IDhApiReadOnlyList<? extends IDhApiTerrainBufferContainer> containers) {
		boolean opaque = DistantHorizonsDriver.isOpaquePass(pass);
		DistantHorizonsDriver.onTerrainRender(params, opaque, DistantHorizonsDriver.updatesProjection(pass));
		if (this.pipelineFailed || !Engine.get().servesDistant()) {
			return;  // no pack draws DH now: one is loading, or DH gets its own renderer back at its next call (DistantDefinitionSwitch)
		}
		RenderSystem.AutoStorageIndexBuffer indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
		indices.resizeToRequestedIndexCount();  // may make a buffer, so before the pass opens
		GpuBuffer indexBuffer = indices.getBuffer();
		if (indexBuffer == null) {
			return;  // no buffer was uploaded yet
		}
		RenderParam frame = (RenderParam) params;
		ApiEventInjector.INSTANCE.fireAllEvents(DhApiBeforeRenderPassEvent.class, frame.apiCopy);
		boolean listened = !ApiEventInjector.INSTANCE.getAll(DhApiBeforeBufferRenderEvent.class).isEmpty();
		BlazeDhMetaRenderer targets = BlazeDhMetaRenderer.INSTANCE;
		try (RenderPassWrapper open = new RenderPassWrapper(PASS_LABEL, targets.dhColorTextureWrapper, targets.dhDepthTextureWrapper)) {
			RenderPass renderPass = open.getRenderPass();
			CompiledRenderPipeline pipeline =
				RenderSystem.getCompiledPipelineNullable(DistantPipelines.drawn(opaque), renderPass.activeSubpass());
			if (pipeline == null) {
				// A throw here would make DH switch its rendering off for the session.
				this.pipelineFailed = true;
				LOG.error("[mcms-shaders] the game could not compile the far terrain's pipeline; Distant Horizons' terrain is not drawn until the game restarts");
				return;
			}
			renderPass.setPipeline(pipeline);
			renderPass.setIndexBuffer(indexBuffer, indices.type());
			draw(renderPass, pass, containers, frame.exactCameraPosition, (x, y, z) -> place(frame, listened, x, y, z));
		}
	}

	/** Draws the pass's buffers in DH's order: the list is near to far, and the transparent pass blends far to near. */
	static void draw(RenderPass renderPass, EDhApiTerrainRenderPass pass, IDhApiReadOnlyList<? extends IDhApiTerrainBufferContainer> containers,
			DhVec3d camera, Placement placement) {
		int count = containers.size();
		for (int i = 0; i < count; i++) {
			IDhApiTerrainBufferContainer container = containers.get(pass == EDhApiTerrainRenderPass.TRANSPARENT ? count - 1 - i : i);
			DhApiVec3i corner = container.getMinCornerBlockPos();
			for (IDhApiVertexBufferWrapper wrapper : buffersOf(container, pass)) {
				if (!(wrapper instanceof PackVertexBuffer buffer)) {
					continue;  // an empty slot
				}
				GpuBufferSlice vertices = buffer.vertices();
				if (vertices == null) {
					continue;
				}
				placement.next((float) (corner.x - camera.x), (float) (corner.y - camera.y), (float) (corner.z - camera.z));
				renderPass.setVertexBuffer(0, vertices);
				renderPass.drawIndexed(buffer.indexCount(), 1, 0, 0, 0);
			}
		}
	}

	private static IDhApiVertexBufferWrapper[] buffersOf(IDhApiTerrainBufferContainer container, EDhApiTerrainRenderPass pass) {
		return switch (pass) {
			case OPAQUE -> container.getVboOpaqueWrappers();
			case OPAQUE_WITHOUT_SSAO -> container.getVboWithoutSsaoWrappers();
			case TRANSPARENT -> container.getVboTransparentWrappers();
		};
	}

	/** Gives the engine the draw's position, and DH's event listeners the event DH fires before each buffer. */
	private void place(RenderParam frame, boolean listened, float x, float y, float z) {
		DistantHorizonsDriver.onDrawOffset(x, y, z);
		if (listened) {
			this.bufferPosition.x = x;
			this.bufferPosition.y = y;
			this.bufferPosition.z = z;
			this.bufferEvent.update(frame, this.bufferPosition);
			ApiEventInjector.INSTANCE.fireAllEvents(DhApiBeforeBufferRenderEvent.class, this.bufferEvent);
			this.bufferEvent.clearLevelReferences();
		}
	}
}
