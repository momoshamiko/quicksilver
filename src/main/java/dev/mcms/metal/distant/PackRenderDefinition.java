// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.distant;

import com.seibel.distanthorizons.api.enums.config.EDhApiDepthDirection;
import com.seibel.distanthorizons.api.enums.config.EDhApiDepthRange;
import com.seibel.distanthorizons.api.enums.config.EDhApiRenderingApi;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainVertexFormat;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.AbstractDhApiRenderDefinition;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiAntiAliasRenderer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiBlockTextureAtlas;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiDebugWireframeRenderer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiFarFadeRenderer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiFogRenderer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiGenericRenderer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiMetaRenderer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiSsaoRenderer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiTerrainRenderer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiTestTriangleRenderer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiVanillaFadeRenderer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiGenericObjectVertexBufferContainer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiTerrainBufferContainer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiTerrainContainerUniformBufferWrapper;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiVertexBufferWrapper;
import java.nio.ByteBuffer;

/**
 * Distant Horizons 3.5.0's render definition while a shader pack draws its terrain (ADR 0019): DH's core builds 24-byte vertices again, into
 * {@link PackVertexBuffer}s, and {@link PackTerrainRenderer} draws them. Everything but the terrain stays with the definition this one replaces,
 * DH's own Blaze3D one. {@link DistantDefinitionSwitch} puts it in and takes it out.
 *
 * <p>Two things of DH's own terrain renderer stay null (the default), and DH's core then skips them: the model table, and the depth texture it
 * reads to raise the detail at the crosshair of a zoomed camera. The pack's terrain has its depth in the engine's texture, not in DH's.
 */
final class PackRenderDefinition extends AbstractDhApiRenderDefinition {

	/** The vertices need no uniform buffer: a draw's position goes to the engine directly. */
	private static final IDhApiTerrainContainerUniformBufferWrapper NO_UNIFORMS = new IDhApiTerrainContainerUniformBufferWrapper() {
		@Override
		public void tryUpload(IDhApiTerrainBufferContainer container) {
		}

		@Override
		public void close() {
		}
	};

	/**
	 * DH's own block texture atlas is left alone. A pack does not read it, and DH's core counts what it uploaded for each definition: through
	 * this one it would make the shared texture smaller again behind the other's count. DH clears its list of block textures at every switch and when a
	 * world closes, so the definition that comes next gets them all.
	 */
	private static final IDhApiBlockTextureAtlas NO_ATLAS = new IDhApiBlockTextureAtlas() {
		@Override
		public void tryCreateOrResize(int width, int height) {
		}

		@Override
		public void beforeWriteToTexture() {
		}

		@Override
		public void writeToTexture(ByteBuffer pixels, int x, int y, int width, int height) {
		}

		@Override
		public void afterWriteToTexture() {
		}
	};

	private final AbstractDhApiRenderDefinition replaced;
	private final PackTerrainRenderer terrain = new PackTerrainRenderer();

	PackRenderDefinition(AbstractDhApiRenderDefinition replaced) {
		this.replaced = replaced;
	}

	AbstractDhApiRenderDefinition replaced() {
		return this.replaced;
	}

	@Override
	public EDhApiTerrainVertexFormat getTerrainVertexFormat() {
		return EDhApiTerrainVertexFormat.POS_META_COLOR_MATERIAL_NORMAL_TEXTURE_OFFSET;
	}

	@Override
	public IDhApiVertexBufferWrapper createVboWrapper(String name) {
		return new PackVertexBuffer(name);
	}

	@Override
	public IDhApiTerrainRenderer getTerrainRenderer() {
		return this.terrain;
	}

	@Override
	public IDhApiTerrainContainerUniformBufferWrapper createLodContainerUniformWrapper() {
		return NO_UNIFORMS;
	}

	/** The name DH's log and debug screen show. */
	@Override
	public String getName() {
		return "Quicksilver shader pack, " + this.replaced.getName();
	}

	@Override
	public EDhApiDepthDirection getDepthDirection() {
		return this.replaced.getDepthDirection();
	}

	@Override
	public EDhApiDepthRange getDepthRange() {
		return this.replaced.getDepthRange();
	}

	@Override
	public EDhApiRenderingApi getRenderApi() {
		return this.replaced.getRenderApi();
	}

	@Override
	public boolean isNativeRenderer() {
		return this.replaced.isNativeRenderer();
	}

	@Override
	public IDhApiMetaRenderer getMetaRenderer() {
		return this.replaced.getMetaRenderer();
	}

	@Override
	public IDhApiSsaoRenderer getSsaoRenderer() {
		return this.replaced.getSsaoRenderer();
	}

	@Override
	public IDhApiFogRenderer getFogRenderer() {
		return this.replaced.getFogRenderer();
	}

	@Override
	public IDhApiFarFadeRenderer getFarFadeRenderer() {
		return this.replaced.getFarFadeRenderer();
	}

	@Override
	public IDhApiAntiAliasRenderer getAntiAliasRenderer() {
		return this.replaced.getAntiAliasRenderer();
	}

	@Override
	public IDhApiDebugWireframeRenderer getDebugWireframeRenderer() {
		return this.replaced.getDebugWireframeRenderer();
	}

	@Override
	public IDhApiVanillaFadeRenderer getVanillaFadeRenderer() {
		return this.replaced.getVanillaFadeRenderer();
	}

	@Override
	public IDhApiTestTriangleRenderer getTestTriangleRenderer() {
		return this.replaced.getTestTriangleRenderer();
	}

	@Override
	public IDhApiGenericRenderer getGenericRenderer() {
		return this.replaced.getGenericRenderer();
	}

	@Override
	public IDhApiGenericObjectVertexBufferContainer createGenericObjectVboContainer() {
		return this.replaced.createGenericObjectVboContainer();
	}

	@Override
	public IDhApiBlockTextureAtlas getTextureAtlasWrapper() {
		return NO_ATLAS;
	}
}
