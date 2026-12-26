// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.distant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.seibel.distanthorizons.api.objects.DhApiResult;
import dev.mcms.metal.distant.DistantDefinitionSwitch.Definitions;
import dev.mcms.metal.distant.DistantDefinitionSwitch.Holder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** When Distant Horizons 3.5.0 gets the pack's render definition and when it gets its own back (ADR 0019). */
class DistantDefinitionSwitchTest {

	/** DH's side: it makes a change only when the test says so, as DH does at its next terrain call. */
	private static final class Fake implements Definitions {
		Holder holder = Holder.DISTANT_HORIZONS;
		final List<String> asked = new ArrayList<>();
		private CompletableFuture<DhApiResult<String>> open;

		@Override
		public Holder holder() {
			return this.holder;
		}

		@Override
		public CompletableFuture<DhApiResult<String>> usePack() {
			return ask("pack");
		}

		@Override
		public CompletableFuture<DhApiResult<String>> useOwn() {
			return ask("own");
		}

		private CompletableFuture<DhApiResult<String>> ask(String what) {
			this.asked.add(what);
			this.open = new CompletableFuture<>();
			return this.open;
		}

		void done(Holder now) {
			this.holder = now;
			this.open.complete(DhApiResult.createSuccess(""));
		}

		void fail(String reason) {
			this.open.complete(DhApiResult.createFail(reason));
		}
	}

	private final Fake dh = new Fake();
	private final DistantDefinitionSwitch follower = new DistantDefinitionSwitch(this.dh);

	private void frames(int count, boolean packDraws) {
		for (int i = 0; i < count; i++) {
			this.follower.update(packDraws, false);
		}
	}

	private void loading(int count) {
		for (int i = 0; i < count; i++) {
			this.follower.update(false, true);
		}
	}

	@Test
	void aPackGoesInOnceAndComesOutOnce() {
		frames(3, false);
		assertEquals(List.of(), this.dh.asked, "without a pack DH is left alone");
		frames(3, true);
		assertEquals(List.of("pack"), this.dh.asked, "one request while DH has not made the change");
		this.dh.done(Holder.PACK);
		frames(3, true);
		assertEquals(List.of("pack"), this.dh.asked);
		frames(3, false);
		assertEquals(List.of("pack", "own"), this.dh.asked);
		this.dh.done(Holder.DISTANT_HORIZONS);
		frames(3, false);
		assertEquals(List.of("pack", "own"), this.dh.asked);
	}

	@Test
	void aPackThatGoesOffBeforeDhMadeTheChangeIsTakenOutAfterIt() {
		frames(1, true);
		frames(2, false);
		assertEquals(List.of("pack"), this.dh.asked, "the first change is still in DH's queue");
		this.dh.done(Holder.PACK);
		frames(1, false);
		assertEquals(List.of("pack", "own"), this.dh.asked);
	}

	@Test
	void waitsForDhsOwnDefinition() {
		this.dh.holder = Holder.NONE;
		frames(3, true);
		assertEquals(List.of(), this.dh.asked);
		this.dh.holder = Holder.DISTANT_HORIZONS;
		frames(1, true);
		assertEquals(List.of("pack"), this.dh.asked);
	}

	@Test
	void anotherModsDefinitionIsNeitherReplacedNorCleared() {
		this.dh.holder = Holder.OTHER;
		frames(3, true);
		assertTrue(this.follower.isRefused(), "the engine leaves DH's drawing alone");
		frames(3, false);
		assertEquals(List.of(), this.dh.asked);
	}

	@Test
	void aRefusalIsNotAskedAgainUntilThePackGoesOnAgain() {
		frames(1, true);
		this.dh.fail("DH says no");
		assertOneTry();
	}

	@Test
	void aChangeDhReportsButDidNotMakeIsARefusal() {
		// DH catches an exception in its own change and completes the answer as a success.
		frames(1, true);
		this.dh.done(Holder.DISTANT_HORIZONS);
		assertOneTry();
	}

	@Test
	void anExceptionFromDhIsARefusalAndDoesNotReachTheFrame() {
		frames(1, true);
		this.dh.open.completeExceptionally(new IllegalStateException("broken"));
		assertOneTry();
	}

	@Test
	void aPackThatDhDoesNotGiveUpIsAskedForOnce() {
		frames(1, true);
		this.dh.done(Holder.PACK);
		frames(1, false);
		this.dh.done(Holder.PACK);
		frames(5, false);
		assertEquals(List.of("pack", "own"), this.dh.asked);
	}

	/** The change just asked for failed: no frame asks again, and the next time the pack goes on DH gets one more try. */
	private void assertOneTry() {
		frames(5, true);
		assertEquals(List.of("pack"), this.dh.asked);
		assertTrue(this.follower.isRefused());
		frames(1, false);
		assertFalse(this.follower.isRefused());
		frames(1, true);
		assertEquals(List.of("pack", "pack"), this.dh.asked);
	}

	@Test
	void aReloadedPackGetsOneMoreTry() {
		frames(1, true);
		this.dh.fail("DH says no");
		frames(2, true);
		loading(2);
		assertFalse(this.follower.isRefused());
		frames(1, true);
		assertEquals(List.of("pack", "pack"), this.dh.asked);
		this.dh.done(Holder.PACK);
		frames(1, true);
		assertFalse(this.follower.isRefused());
	}

	@Test
	void aPackReloadLeavesThePacksDefinitionIn() {
		frames(1, true);
		this.dh.done(Holder.PACK);
		loading(3);
		frames(3, true);
		assertEquals(List.of("pack"), this.dh.asked);
		loading(1);
		frames(1, false);
		assertEquals(List.of("pack", "own"), this.dh.asked, "the load ended with a pack that does not draw DH");
	}

	@Test
	void dhKeepsItsBuffersOnlyThroughALoadWithThePacksDefinitionIn() {
		assertFalse(this.follower.keepsBuiltBuffers(true), "DH draws itself");
		frames(1, true);
		this.dh.done(Holder.PACK);
		assertFalse(this.follower.keepsBuiltBuffers(false), "no pack loads: a new face shade needs new buffers");
		assertTrue(this.follower.keepsBuiltBuffers(true));
	}

	@Test
	void aPackThatLoadsFromOffLeavesDhItsOwnUntilItDraws() {
		loading(3);
		assertEquals(List.of(), this.dh.asked);
		frames(1, true);
		assertEquals(List.of("pack"), this.dh.asked);
	}

	@Test
	void oneDefinitionServesEverySwitch() {
		PackRenderDefinition dhs = new PackRenderDefinition(null);  // any definition: only its identity counts
		PackRenderDefinition pack = DistantDefinitionSwitch.packOver(dhs, null);
		assertSame(pack, DistantDefinitionSwitch.packOver(dhs, pack));
		assertNotSame(pack, DistantDefinitionSwitch.packOver(new PackRenderDefinition(null), pack), "DH changed its own renderer");
	}
}
