// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.distant;

import com.seibel.distanthorizons.api.DhApi;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.AbstractDhApiRenderDefinition;
import com.seibel.distanthorizons.api.objects.DhApiResult;
import com.seibel.distanthorizons.common.render.blaze.BlazeDhRenderApiDefinition;
import com.seibel.distanthorizons.coreapi.DependencyInjection.OverrideInjector;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps {@link PackRenderDefinition} in Distant Horizons 3.5.0 while the engine draws DH through a pack, and DH's own definition in every other
 * case (ADR 0019). {@code Engine.frameStart} asks once per frame. DH makes a change on the render thread, normally at the start of its next
 * terrain call, and drops the buffers it built before, so the far terrain fills in again. Render thread only, but for {@link #refused()}.
 */
public final class DistantDefinitionSwitch {

	private static final Logger LOG = LoggerFactory.getLogger("Quicksilver");
	private static final DistantDefinitionSwitch INSTANCE = new DistantDefinitionSwitch(new DistantHorizonsDefinitions());

	/** Whose render definition DH draws with. */
	enum Holder {
		/** DH has none yet: it binds its own at its first terrain call. */
		NONE,
		/** DH's Blaze3D definition, the one this mod knows how to replace. */
		DISTANT_HORIZONS,
		PACK,
		/** Another mod's. */
		OTHER
	}

	/** Distant Horizons' side of the switch (the tests give their own). */
	interface Definitions {
		Holder holder();

		CompletableFuture<DhApiResult<String>> usePack();

		CompletableFuture<DhApiResult<String>> useOwn();
	}

	private final Definitions definitions;
	/** The change DH has not made yet. */
	private @Nullable CompletableFuture<DhApiResult<String>> pending;
	/** Whether {@link #pending} puts the pack's definition in, or takes it out. */
	private boolean pendingPack;
	/** What the engine asked for last: whether a pack draws DH. */
	private boolean packDraws;
	/** Set after a WARN, until a pack loads or goes on or off: one try and one line for each of them. */
	private volatile boolean refused;

	DistantDefinitionSwitch(Definitions definitions) {
		this.definitions = definitions;
	}

	/** Follows the engine: whether a pack can draw DH's terrain now, and whether one is loading. */
	public static void follow(boolean packDraws, boolean loading) {
		INSTANCE.update(packDraws, loading);
	}

	/** Whether DH did not take the pack's definition: DH then draws itself, as without a pack. Any thread. */
	public static boolean refused() {
		return INSTANCE.isRefused();
	}

	/** Whether DH keeps the buffers it built for a pack: one is loading and the pack's definition stays in for it. */
	public static boolean keepsBuffers(boolean loading) {
		return INSTANCE.keepsBuiltBuffers(loading);
	}

	boolean isRefused() {
		return this.refused;
	}

	boolean keepsBuiltBuffers(boolean loading) {
		return loading && this.definitions.holder() == Holder.PACK;
	}

	void update(boolean packDraws, boolean loading) {
		if (this.pending != null) {
			if (!this.pending.isDone()) {
				return;
			}
			String failure = failureOf(this.pending);
			this.pending = null;
			// DH also reports a success after an exception in its own change, so its answer alone does not count.
			if (failure == null && (this.definitions.holder() == Holder.PACK) != this.pendingPack) {
				failure = "it did not change its renderer";
			}
			if (failure != null) {
				refuse(failure);
			}
		}
		if (loading) {
			this.refused = false;
			return;  // a reload must not make DH build its terrain twice: what is in stays in until the load ends
		}
		if (packDraws != this.packDraws) {
			this.packDraws = packDraws;
			this.refused = false;
		}
		if (this.refused) {
			return;
		}
		Holder holder = this.definitions.holder();
		if (packDraws && holder == Holder.DISTANT_HORIZONS) {
			this.pendingPack = true;
			this.pending = this.definitions.usePack();
		} else if (packDraws && holder == Holder.OTHER) {
			refuse("another mod draws its terrain");
		} else if (!packDraws && holder == Holder.PACK) {
			this.pendingPack = false;
			this.pending = this.definitions.useOwn();
		}
	}

	private static @Nullable String failureOf(CompletableFuture<DhApiResult<String>> done) {
		try {
			DhApiResult<String> result = done.join();
			return result.success ? null : result.message;
		} catch (CompletionException failure) {
			return String.valueOf(failure.getCause());
		}
	}

	private void refuse(String reason) {
		this.refused = true;
		LOG.warn("[mcms-shaders] Distant Horizons did not switch to {}, so its far terrain is missing or has the wrong look: {}",
			this.packDraws ? "the shader pack" : "its own renderer", reason);
	}

	/**
	 * The definition to put in over {@code replaced}: the last one again where it fits. DH keeps each definition it ever drew with
	 * ({@code LodRenderer}'s upload handlers), so a new one for every switch would stay in memory.
	 */
	static PackRenderDefinition packOver(AbstractDhApiRenderDefinition replaced, @Nullable PackRenderDefinition last) {
		return last != null && last.replaced() == replaced ? last : new PackRenderDefinition(replaced);
	}

	private static final class DistantHorizonsDefinitions implements Definitions {

		private @Nullable PackRenderDefinition pack;

		private static @Nullable AbstractDhApiRenderDefinition current() {
			return OverrideInjector.INSTANCE.get(AbstractDhApiRenderDefinition.class);
		}

		@Override
		public Holder holder() {
			AbstractDhApiRenderDefinition current = current();
			if (current == null || DhApi.Delayed.renderProxy == null) {
				return Holder.NONE;
			}
			if (current instanceof PackRenderDefinition) {
				return Holder.PACK;
			}
			return current instanceof BlazeDhRenderApiDefinition ? Holder.DISTANT_HORIZONS : Holder.OTHER;
		}

		@Override
		public CompletableFuture<DhApiResult<String>> usePack() {
			this.pack = packOver(current(), this.pack);
			return DhApi.Delayed.renderProxy.setRenderDefinitionOverrideAsync(this.pack, "Quicksilver");
		}

		@Override
		public CompletableFuture<DhApiResult<String>> useOwn() {
			return DhApi.Delayed.renderProxy.clearRenderDefinitionOverrideAsync();
		}
	}
}
