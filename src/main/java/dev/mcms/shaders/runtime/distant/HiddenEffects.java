// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.distant;

import java.util.EnumSet;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Whether Distant Horizons' own screen effects are skipped this frame (ADR 0018). While the engine draws DH's terrain through the pack,
 * these effects still run over the whole window, on DH's own colour texture, and the pack's last pass then overwrites what they made.
 *
 * <p>There is one decision per frame, for all of them, taken when DH's opaque terrain really starts to draw in the engine's own call
 * ({@link #terrainStarted}): the vanilla fade reads the texture the other effects write, so skipping only some would change a fade that
 * still shows. A frame whose terrain never starts (DH is not ready, throws, or another mod cancels its draw) skips nothing, and a decision
 * holds until the engine has overwritten the level's picture.
 *
 * <p>No Distant Horizons class is named here, so the engine can hold it without DH. Render thread only.
 */
public final class HiddenEffects {

	private static final Logger LOG = LoggerFactory.getLogger("Quicksilver");

	/** DH's effects whose result the pack overwrites. The far fade is not one: in DH 3.4.1 and 3.5.0 it draws nothing. */
	public enum Effect { SSAO, FOG, ANTI_ALIAS, VANILLA_FADE }

	private final boolean enabled;
	private final Set<Effect> logged = EnumSet.noneOf(Effect.class);
	private boolean decided;
	private boolean skipping;
	private boolean compositeFailed;
	private boolean historyStale;

	/** @param enabled false keeps every effect ({@code -Dmcms.shaders.keepDistantEffects=true}) */
	public HiddenEffects(boolean enabled) {
		this.enabled = enabled;
	}

	/** The start of every frame, with or without shaders: nothing is skipped until the terrain starts. */
	public void reset() {
		this.decided = false;
		this.skipping = false;
	}

	/**
	 * The engine is done with the frame's level. A level drawn after this in the same frame (another mod's portal or camera) is not
	 * overwritten, so nothing is skipped until the next frame, also if its terrain starts in the engine's own call.
	 */
	public void levelDone() {
		this.decided = true;
		this.skipping = false;
	}

	/**
	 * DH's opaque terrain starts to draw: the frame's decision, if it is the engine's first call before {@link #levelDone}. A draw another
	 * mod asks DH for in between, or a second one of the engine, does not change it.
	 *
	 * @param engineCall      whether this is the engine's own call to DH (DH's call draws an ordinary DH frame)
	 * @param replacesPicture whether the frame's last pass is known to write every texel of the main colour
	 */
	public void terrainStarted(boolean engineCall, boolean replacesPicture) {
		if (!engineCall || this.decided) {
			return;
		}
		this.decided = true;
		this.skipping = this.enabled && replacesPicture && !this.compositeFailed;
	}

	/**
	 * Whether this effect is skipped now. The vanilla fade is DH's own call from the level renderer; the others are skipped only inside the
	 * engine's call to DH.
	 */
	public boolean skips(Effect effect, boolean engineCall) {
		if (!this.skipping || !(engineCall || effect == Effect.VANILLA_FADE)) {
			return false;
		}
		if (effect == Effect.ANTI_ALIAS) {
			this.historyStale = true;
		}
		if (this.logged.add(effect)) {
			LOG.info("[mcms-shaders] Distant Horizons' {} is skipped while the pack draws its terrain: the pack's last pass overwrites it",
				effect);
		}
		return true;
	}

	/**
	 * Before DH's anti-aliasing runs: it blends in the picture it kept from its last run. After skipped frames that picture is old, so the
	 * first run clears it. A clear that throws is tried again by the next run.
	 */
	public void beforeAntiAlias(Runnable clearHistory) {
		if (this.historyStale) {
			clearHistory.run();
			this.historyStale = false;
		}
	}

	/**
	 * The engine's composite did not run on a frame that needed it, so the game's own picture showed. The effects stay on from the next
	 * frame, for the rest of the session.
	 */
	public void compositeDidNotRun() {
		this.compositeFailed = true;
	}
}
