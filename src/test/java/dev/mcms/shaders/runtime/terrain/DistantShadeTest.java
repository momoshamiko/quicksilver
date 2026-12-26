// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.terrain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** When Distant Horizons has to build its buffers again for the face shade, and what it builds with while a pack loads (ADR 0019). */
class DistantShadeTest {

	private final DistantShade shade = new DistantShade();
	private int rebuilds;

	private void frame(boolean wanted, boolean keep) {
		if (this.shade.follow(wanted, keep)) {
			this.rebuilds++;
		}
	}

	private void packWithFlatShadeIsOn() {
		frame(true, false);
		assertEquals(1, this.rebuilds);
		assertTrue(this.shade.flat());
	}

	@Test
	void aLoadThatKeepsTheBuffersBuildsNothingAgain() {
		packWithFlatShadeIsOn();
		frame(false, true);
		frame(false, true);
		assertTrue(this.shade.flat(), "a buffer built while the pack loads has the shade of the others");
		frame(true, false);
		assertEquals(1, this.rebuilds);
	}

	@Test
	void aLoadThatEndsWithTheOtherShadeBuildsOnce() {
		packWithFlatShadeIsOn();
		frame(false, true);
		frame(false, false);
		frame(false, false);
		assertEquals(2, this.rebuilds);
		assertFalse(this.shade.flat());
	}

	@Test
	void aLoadThatLosesThePacksDefinitionGivesDhItsShadeBack() {
		packWithFlatShadeIsOn();
		frame(false, true);
		frame(false, false);
		assertFalse(this.shade.flat(), "DH draws itself for the rest of the load, with its own shade");
		frame(true, false);
		assertEquals(3, this.rebuilds);
	}
}
