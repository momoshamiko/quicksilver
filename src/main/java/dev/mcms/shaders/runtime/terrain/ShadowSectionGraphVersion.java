// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.terrain;

/**
 * The section graph's version, as the shadow occlusion cache needs it (ADR 0011 Revision 3): a number that changes whenever
 * a section's visibility or emptiness may have changed <em>inside the grid the cache holds</em>. Sodium's
 * {@code RenderSectionManager} implements it ({@code SodiumEngineSectionGraphVersionMixin}); the four methods that queue
 * sections or store build results increment it only when the mutated section lies inside the box the last kept build
 * registered, and {@link #mcmsMetal$registerBox} is what a kept build calls to set that box.
 *
 * <p>The sweep reads only sections inside the grid (each cell's own visibility data, and {@code adjacentDown}/{@code
 * adjacentUp} inside a column that spans the level's whole height) and no horizontal pointer, so a mutation outside the box
 * cannot change a cached answer. A hit already requires the same grid bounds, which equal the registered box.
 */
public interface ShadowSectionGraphVersion {
	/** The current in-box version; any change since a cached sweep means the cache must be rebuilt. */
	int mcmsMetal$graphVersion();

	/**
	 * Registers the grid of a kept build as the box mutations are counted in, and returns the current in-box version to key
	 * the cache on. Registering does not increment.
	 *
	 * @param minX the grid's first section X
	 * @param minY the grid's first section Y
	 * @param minZ the grid's first section Z
	 * @param maxX the grid's last section X
	 * @param maxY the grid's last section Y
	 * @param maxZ the grid's last section Z
	 * @return the in-box version after registration
	 */
	int mcmsMetal$registerBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ);

	/** Out-of-box increment count since construction, for the interval's diagnostic (the reader differences it). */
	int mcmsMetal$outOfBoxIncrements();
}
