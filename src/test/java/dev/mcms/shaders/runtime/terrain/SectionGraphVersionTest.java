// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.terrain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The counting class the Sodium mixin holds (ADR 0011 Revision 3): the box is inclusive on every face, the six faces and one
 * step outside each count the right way, the default box is empty, {@code destroy} is always in box, and registration
 * returns the count without incrementing.
 *
 * <p>This is the class the game runs, not a copy of the mixin's arithmetic, so a swapped axis or an exclusive comparison
 * fails here.
 */
class SectionGraphVersionTest {

	/** An asymmetric box: X {@code 0..10}, Y {@code 20..30}, Z {@code 40..50}, so a swapped axis fails the face tests. */
	private static SectionGraphVersion boxed() {
		SectionGraphVersion version = new SectionGraphVersion();
		version.registerBox(0, 20, 40, 10, 30, 50);
		return version;
	}

	@Test
	void everyFaceOfTheBoxIsInclusive() {
		for (int axis = 0; axis < 3; axis++) {
			for (int face = 0; face < 2; face++) {
				SectionGraphVersion version = boxed();
				int x = axis == 0 ? (face == 0 ? 0 : 10) : 5;
				int y = axis == 1 ? (face == 0 ? 20 : 30) : 25;
				int z = axis == 2 ? (face == 0 ? 40 : 50) : 45;
				version.mutation(x, y, z);
				assertEquals(1, version.inBoxCount(), "the face (" + x + "," + y + "," + z + ") must count in box");
				assertEquals(0, version.outOfBoxCount(), "and not out of box");
			}
		}
	}

	@Test
	void oneStepOutsideEveryFaceCountsOutOfBox() {
		for (int axis = 0; axis < 3; axis++) {
			for (int face = 0; face < 2; face++) {
				SectionGraphVersion version = boxed();
				int x = axis == 0 ? (face == 0 ? -1 : 11) : 5;
				int y = axis == 1 ? (face == 0 ? 19 : 31) : 25;
				int z = axis == 2 ? (face == 0 ? 39 : 51) : 45;
				version.mutation(x, y, z);
				assertEquals(0, version.inBoxCount(), "one step outside (" + x + "," + y + "," + z + ") is out of box");
				assertEquals(1, version.outOfBoxCount(), "and counted there");
			}
		}
	}

	@Test
	void theDefaultBoxIsEmptySoEverythingCountsOutOfBox() {
		SectionGraphVersion version = new SectionGraphVersion();
		version.mutation(0, 20, 40);
		assertEquals(0, version.inBoxCount(), "an unregistered box counts nothing in box");
		assertEquals(1, version.outOfBoxCount());
		assertEquals("empty", version.box());
	}

	@Test
	void destroyIsAlwaysInBoxAndRegistrationReturnsWithoutIncrementing() {
		SectionGraphVersion version = boxed();
		version.mutation(5, 25, 45);
		assertEquals(1, version.inBoxCount());
		assertEquals(1, version.registerBox(100, 100, 100, 200, 200, 200), "registration returns the count");
		assertEquals(1, version.inBoxCount(), "and does not increment it");

		version.destroyed();
		assertEquals(2, version.inBoxCount(), "destroy is in box even outside the registered grid");
		version.mutation(150, 150, 150);
		assertEquals(3, version.inBoxCount(), "and the new box is the one counted");
		assertTrue(version.box().startsWith("100..200"), "the new box replaced the old: " + version.box());
	}
}
