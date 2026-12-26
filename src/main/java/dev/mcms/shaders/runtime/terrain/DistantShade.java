// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.terrain;

/**
 * Whether Distant Horizons bakes its face shade into its colours when it builds a buffer. DH's workers ask at any time
 * ({@code DistantHorizonsShadeMixin}), so the answer changes only on the render thread, right before DH drops what it built under the old
 * one: no buffer can keep a shade the others do not have.
 */
final class DistantShade {

	private volatile boolean flat;

	/** The answer for DH: whether it builds without the face shade. */
	boolean flat() {
		return this.flat;
	}

	/**
	 * Follows the engine, once per frame.
	 *
	 * @param wanted whether the pack that is on wants no face shade
	 * @param keep   whether DH keeps its buffers for the pack that loads now (ADR 0019), so the answer waits for the end of the load
	 * @return whether the answer changed: DH has to build its buffers again
	 */
	boolean follow(boolean wanted, boolean keep) {
		if (keep || wanted == this.flat) {
			return false;
		}
		this.flat = wanted;
		return true;
	}
}
