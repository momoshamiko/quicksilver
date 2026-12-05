// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.uniforms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import dev.mcms.shaders.expr.ExprFrame;
import dev.mcms.shaders.expr.ExprType;
import dev.mcms.shaders.pack.FrameLayout;

/**
 * The bench's frame-number hold ({@code mcms.shaders.holdFrameCounter}): a pack reads the held number on every frame
 * while it applies, the engine's own count runs on underneath, and releasing the hold serves that count again. The
 * clock hold ({@code mcms.shaders.holdClock}) is independent of it. Values are read the way a pack reads them — the
 * frame block's {@code frameCounter} member and the per-name serving into {@link ExprFrame} — so a wrong private field
 * or a missed serving path fails here.
 */
class FrameUniformHoldFrameTest {

	private static final Map<String, Integer> OFFSETS = offsets();

	private static Map<String, Integer> offsets() {
		Map<String, Integer> m = new HashMap<>();
		for (var f : FrameUniforms.schema(0).fields()) {
			m.put(f.name(), f.offset());
		}
		return m;
	}

	/** The frame block's {@code frameCounter}, as a program's {@code frameCounter} uniform reads it. */
	private static int blockCounter(FrameUniforms u) {
		ByteBuffer b = ByteBuffer.allocate(FrameUniforms.size()).order(ByteOrder.LITTLE_ENDIAN);
		u.write(b);
		b.flip();
		return b.getInt(OFFSETS.get("frameCounter"));
	}

	/** The {@code frameCounter} a custom uniform's expression reads, through the per-name serving. */
	private static int expressionCounter(FrameUniforms u) {
		ExprFrame frame = new ExprFrame();
		frame.ensureSlots(1);
		u.fill(frame, new FrameLayout(List.of(new FrameLayout.Parameter("frameCounter", ExprType.INT, 0)), 1));
		return frame.getInt(0);
	}

	private static FrameUniformsTest.TestInputs inputs() {
		return new FrameUniformsTest.TestInputs();
	}

	/** No hold: the pack reads the real count, 0 then 1 then 2, in the block and through the serving. */
	@Test
	void withoutTheHoldThePackReadsTheRealCount() {
		FrameUniforms u = new FrameUniforms();
		FrameUniformsTest.TestInputs in = inputs();
		for (int frame = 0; frame < 3; frame++) {
			u.advance(in.build(), 0f, -1f, -1);
			assertEquals(frame, blockCounter(u), "frame " + frame + " of the block's count");
			assertEquals(frame, expressionCounter(u), "frame " + frame + " of the expression's count");
		}
	}

	/** The hold at 7: every frame reads 7, in the block and through the serving, over several frames in a row. */
	@Test
	void withTheHoldThePackReadsTheHeldNumberOnEveryFrame() {
		FrameUniforms u = new FrameUniforms();
		FrameUniformsTest.TestInputs in = inputs();
		for (int frame = 0; frame < 4; frame++) {
			u.advance(in.build(), 0f, -1f, 7);
			assertEquals(7, blockCounter(u), "frame " + frame + " of the block's count under the hold");
			assertEquals(7, expressionCounter(u), "frame " + frame + " of the expression's count under the hold");
		}
	}

	/** The rule alone: the hold wins while it applies, else the real count; a hold past the wrap serves its value modulo it. */
	@Test
	void theRuleServesTheHoldElseTheRealCount() {
		assertEquals(42, FrameUniforms.servedFrameCounter(42, -1), "no hold: the real count");
		assertEquals(0, FrameUniforms.servedFrameCounter(3, 0), "a hold at 0");
		assertEquals(720719, FrameUniforms.servedFrameCounter(5, 720719), "a hold inside the counter's range");
		assertEquals(720721 % 720720, FrameUniforms.servedFrameCounter(5, 720721), "a hold past the wrap, modulo the wrap");
		assertEquals(0, FrameUniforms.servedFrameCounter(5, 720720), "a hold exactly at the wrap serves 0");
	}

	/** A hold keeps the pack on its number across a restart; the real count starts again underneath it. */
	@Test
	void theHoldWinsOverRestartClock() {
		FrameUniforms u = new FrameUniforms();
		FrameUniformsTest.TestInputs in = inputs();
		for (int frame = 0; frame < 5; frame++) {
			u.advance(in.build(), 0f, -1f, 11);
		}
		u.restartClock();
		u.advance(in.build(), 0f, -1f, 11);
		assertEquals(11, blockCounter(u), "the held number still serves after a restart");
		// The held frame is the restarted count's 0; released, the next frame is its 1.
		u.advance(in.build(), 0f, -1f, -1);
		assertEquals(1, blockCounter(u), "after the restart the real count serves, which is 1 on this frame");
	}

	/** Released after a hold: the next frame reads the real count, which went on during the hold. */
	@Test
	void releasingTheHoldServesTheRealCountThatWentOn() {
		FrameUniforms u = new FrameUniforms();
		FrameUniformsTest.TestInputs in = inputs();
		for (int frame = 0; frame < 3; frame++) {
			u.advance(in.build(), 0f, -1f, 100);  // real count 0, 1, 2
		}
		assertEquals(100, blockCounter(u), "the held number while it applies");
		u.advance(in.build(), 0f, -1f, -1);  // real count 3
		assertEquals(3, blockCounter(u), "the real count went on to 3 under the three held frames");
		assertEquals(3, expressionCounter(u), "the expression reads the same 3");
	}

	/** The property: absent, empty, not a number and a negative number hold nothing; a whole number at or above 0 holds. */
	@Test
	void thePropertyHoldsOnlyAWholeNumberAtOrAboveZero() {
		try {
			assertNoHold(null);
			assertNoHold("");
			assertNoHold("abc");
			assertNoHold("1.5");
			assertNoHold("-3");
			for (String held : new String[] {"0", "9", " 12 "}) {
				System.setProperty("mcms.shaders.holdFrameCounter", held);
				FrameUniforms u = new FrameUniforms();
				u.update(inputs().build());
				// The first frame too: a hold that starts one frame late would serve the real count here (0 for "9"
				// and " 12 ").
				assertEquals(Integer.parseInt(held.trim()), blockCounter(u),
					"the property " + held + " holds on the first frame");
				u.update(inputs().build());
				assertEquals(Integer.parseInt(held.trim()), blockCounter(u), "the property " + held + " holds");
				assertEquals("true", System.getProperty("mcms.shaders.holdFrameCounterRead"),
					"the hold marks the engine as the number's reader");
			}
		} finally {
			System.clearProperty("mcms.shaders.holdFrameCounter");
			System.clearProperty("mcms.shaders.holdFrameCounterRead");
		}
		assertNull(System.getProperty("mcms.shaders.holdFrameCounter"), "the test leaves no property behind");
	}

	private static void assertNoHold(String text) {
		System.clearProperty("mcms.shaders.holdFrameCounterRead");
		if (text == null) {
			System.clearProperty("mcms.shaders.holdFrameCounter");
		} else {
			System.setProperty("mcms.shaders.holdFrameCounter", text);
		}
		FrameUniforms u = new FrameUniforms();
		FrameUniformsTest.TestInputs in = inputs();
		u.update(in.build());
		assertEquals(0, blockCounter(u), "text '" + text + "' holds nothing: the first real frame is 0");
		u.update(in.build());
		assertEquals(1, blockCounter(u), "text '" + text + "' holds nothing: the second real frame is 1");
		assertNull(System.getProperty("mcms.shaders.holdFrameCounterRead"),
			"text '" + text + "' holds nothing, so the engine never marks itself as the number's reader");
	}

	/** The two holds are independent: a held frame number does not hold the clock, and a held clock does not hold it. */
	@Test
	void theTwoHoldsAreIndependent() {
		FrameUniforms counterHeld = new FrameUniforms();
		FrameUniformsTest.TestInputs in = inputs();
		for (int frame = 0; frame < 3; frame++) {
			counterHeld.advance(in.build(), 0.5f, -1f, 4);
		}
		assertEquals(1.5f, counterHeld.clockSeconds(), 1e-4f, "the clock advanced 0.5 s a frame while the number was held");
		assertEquals(4, blockCounter(counterHeld), "the frame number was held");

		FrameUniforms clockHeld = new FrameUniforms();
		for (int frame = 0; frame < 3; frame++) {
			clockHeld.advance(in.build(), 0.5f, 60f, -1);
		}
		assertEquals(60f, clockHeld.clockSeconds(), 1e-4f, "the clock was held at 60 s");
		assertEquals(2, blockCounter(clockHeld), "the frame number counted 0, 1, 2 while the clock was held");
	}

	/** A hold past the wrap serves its value modulo the wrap, through the whole path too. */
	@Test
	void aHoldPastTheWrapServesItsValueModuloTheWrap() {
		FrameUniforms u = new FrameUniforms();
		FrameUniformsTest.TestInputs in = inputs();
		u.advance(in.build(), 0f, -1f, 720723);
		assertEquals(3, blockCounter(u), "720723 modulo 720720 is 3");
		assertEquals(3, expressionCounter(u), "the expression reads the same 3");
	}
}
