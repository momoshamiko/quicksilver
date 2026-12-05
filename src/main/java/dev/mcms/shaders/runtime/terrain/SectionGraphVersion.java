// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.terrain;

/**
 * The grid-bounded section graph version of ADR 0011 Revision 3: the in-box counter the occlusion cache keys on, the
 * out-of-box counter the log reports, and the box the last kept build registered.
 *
 * <p>Sodium's {@code RenderSectionManager} holds one through {@code SodiumEngineSectionGraphVersionMixin}, whose four
 * injections feed it the sections they mutate; the tests drive the same class directly, so the counting under test is the
 * counting the game runs. The box is inclusive on every face and empty by default (so an unregistered manager counts every
 * mutation out of box).
 */
public final class SectionGraphVersion {

	private int inBox;
	private int outOfBox;
	/** The registered box, inclusive; empty (min > max) until a kept build registers one. */
	private int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
	private int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;

	/** The in-box count the cache keys on. */
	public int inBoxCount() {
		return this.inBox;
	}

	/** The out-of-box count the log reports (never resets). */
	public int outOfBoxCount() {
		return this.outOfBox;
	}

	/**
	 * Registers the grid of a kept build as the counting box and returns the current in-box count to key the cache on.
	 * Registration does not increment: the build that registers has just read current data.
	 */
	public int registerBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
		this.minX = minX;
		this.minY = minY;
		this.minZ = minZ;
		this.maxX = maxX;
		this.maxY = maxY;
		this.maxZ = maxZ;
		return this.inBox;
	}

	/** The manager was destroyed: always in box, whatever the box. */
	public void destroyed() {
		this.inBox++;
	}

	/** One mutation of the section at {@code (x, y, z)}: in box when it lies inside the registered box. */
	public void mutation(int x, int y, int z) {
		if (x >= this.minX && x <= this.maxX && y >= this.minY && y <= this.maxY && z >= this.minZ && z <= this.maxZ) {
			this.inBox++;
		} else {
			this.outOfBox++;
		}
	}

	/** The registered box, as {@code minX..maxX, minY..maxY, minZ..maxZ}, or {@code "empty"}. */
	public String box() {
		return this.minX > this.maxX ? "empty"
			: this.minX + ".." + this.maxX + ", " + this.minY + ".." + this.maxY + ", " + this.minZ + ".." + this.maxZ;
	}
}
