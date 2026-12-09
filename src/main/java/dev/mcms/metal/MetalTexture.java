/*
 * Derived from mcopt v0.3.0-alpha.2 (https://github.com/noahdunnagan/mcopt), metal/src/main/java/mcopt/metal/MetalTexture.java.
 * Copyright Noah Dunnagan, Apache License 2.0. Changed by MC Metal Shaders, 2026-10-11: package renamed to dev.mcms.metal; cut the -Dmcopt.metal.residentAnim residency fields.
 * 2026-10-13 (M5, spec S4): -Dmcms.metal.textureLog logs each close (MetalDevice.createTexture logs each creation).
 * E10 (ADR 0006): the shaderWrite flag went with the Vitrail integration that set and read it.
 * 2026-12-09: reference-count active views so closing a GpuTexture while a GpuTextureView is still live defers releasing the MTLTexture until the last view closes (matching OpenGL and Vulkan in Minecraft 26.4).
 */
package dev.mcms.metal;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.common.BaseGpuTexture;
import com.mojang.renderpearl.backend.common.BaseGpuTextureView;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;

class MetalTexture extends BaseGpuTexture {
	/** -Dmcms.metal.textureLog: a line per texture created (MetalDevice.createTexture) and closed. Handles are reused: match them in log order. */
	static final boolean LOG = Boolean.getBoolean("mcms.metal.textureLog");
	final long handle;
	/** The encoder log: the submit this texture was last bound in (cold binds: not in the last 30). */
	long encLastBind = -1000;
	private final MetalEncoder encoder;
	private boolean closed;
	private int views;
	private boolean released;

	/**
	 * A clear that hasn't touched memory yet. Tile GPUs pay a full framebuffer write for a standalone clear and another
	 * read when the next pass loads it; folding the clear into the next pass's load action costs nothing.
	 */
	@Nullable Vector4fc pendingColorClear;
	double pendingDepthClear = Double.NaN;

	MetalTexture(MetalEncoder encoder, long handle, @GpuTexture.Usage int usage, String label, GpuFormat format, int width, int height, int layers, int mips) {
		super(usage, label, format, width, height, layers, mips);
		this.encoder = encoder;
		this.handle = handle;
	}

	boolean hasPendingClear() {
		return this.pendingColorClear != null || !Double.isNaN(this.pendingDepthClear);
	}

	void addView() {
		this.views++;
	}

	void removeView() {
		if (this.views <= 0) {
			throw new IllegalStateException("Too many views removed from texture");
		}
		this.views--;
		this.releaseIfUnused();
	}

	boolean isReleased() {
		return this.released;
	}

	private void releaseIfUnused() {
		if (this.closed && this.views == 0 && !this.released) {
			this.released = true;
			this.encoder.dropPendingClear(this);
			if (LOG) System.out.println("mcms-metal texture: - " + Long.toHexString(this.handle));
			this.encoder.releaseLater(this.handle);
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
			this.releaseIfUnused();
		}
	}

	static final class View extends BaseGpuTextureView {
		final long handle;
		private final boolean ownsHandle;
		private final MetalEncoder encoder;
		private boolean closed;

		View(MetalEncoder encoder, MetalTexture texture, int baseMip, int mips) {
			super(texture, baseMip, mips);
			if (texture.isClosed()) {
				throw new IllegalArgumentException("Can't create texture view with closed texture");
			}
			this.encoder = encoder;
			// A view of the whole texture is the texture itself; only sub-ranges need a real MTLTexture view.
			this.ownsHandle = baseMip != 0 || mips != texture.getMipLevels();
			long viewHandle = this.ownsHandle ? Native.textureView(texture.handle, baseMip, mips) : texture.handle;
			if (this.ownsHandle && viewHandle == 0) {
				throw new IllegalStateException("Couldn't create texture view for " + texture.getLabel());
			}
			this.handle = viewHandle;
			texture.addView();
		}

		MetalTexture metalTexture() {
			return (MetalTexture) this.texture();
		}

		@Override
		public boolean isClosed() {
			return this.closed;
		}

		@Override
		public void close() {
			if (!this.closed) {
				this.closed = true;
				if (this.ownsHandle) this.encoder.releaseLater(this.handle);
				this.metalTexture().removeView();
			}
		}
	}

	static MetalTexture of(GpuTextureView view) {
		return (MetalTexture) view.texture();
	}
}
