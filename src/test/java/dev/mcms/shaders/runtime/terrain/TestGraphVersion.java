// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.terrain;

/**
 * A {@link ShadowSectionGraphVersion} a test drives directly: the handle wraps the plain {@link SectionGraphVersion} the
 * Sodium mixin holds, so a test exercises exactly the counting the game runs.
 */
final class TestGraphVersion implements ShadowSectionGraphVersion {

	private final SectionGraphVersion version = new SectionGraphVersion();

	/** The plain counting class under the handle (a test reads its box and counters). */
	SectionGraphVersion counter() {
		return this.version;
	}

	/** The registered box of the counting class, as text. */
	String box() {
		return this.version.box();
	}

	@Override
	public int mcmsMetal$graphVersion() {
		return this.version.inBoxCount();
	}

	@Override
	public int mcmsMetal$registerBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
		return this.version.registerBox(minX, minY, minZ, maxX, maxY, maxZ);
	}

	@Override
	public int mcmsMetal$outOfBoxIncrements() {
		return this.version.outOfBoxCount();
	}

	/** A section added, removed or changed at {@code (x, y, z)}: the mixin's three per-section injections. */
	void mutation(int x, int y, int z) {
		this.version.mutation(x, y, z);
	}

	/** The manager destroyed (the mixin's {@code destroy} injection). */
	void destroyed() {
		this.version.destroyed();
	}
}
