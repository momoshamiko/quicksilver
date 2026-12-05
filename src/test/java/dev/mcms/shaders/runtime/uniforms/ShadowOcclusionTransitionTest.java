// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.uniforms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import dev.mcms.shaders.pack.ConstValue;
import dev.mcms.shaders.runtime.shadow.ShadowCamera;
import dev.mcms.shaders.runtime.terrain.ShadowFixture;
import dev.mcms.shaders.runtime.terrain.ShadowOcclusion;

/**
 * The shadow occlusion grid across consecutive frames at the light's transitions (ADR 0011 rule 1; verification item 1).
 * {@code ShadowTerrain.build} runs at the tail of {@code setupTerrain}, which precedes the frame-start hook that updates the
 * shadow camera, so the grid is built from frame N-1's light while the shadow pass draws with frame N's.
 *
 * <p>Each path is walked in 0.2-degree steps from outside a transition window, through it, and out the other side. Every
 * frame asserts {@code active()} outside the window and {@code !active()} inside it (a gate must close, never a stale
 * grid). Every consecutive pair with both frames active asserts equal {@link ShadowOcclusion#exitMask()}, and every pair
 * compares the grid built from frame N-1 against frame N's own grid over a world whose lit set depends on the octant (a cave
 * open on one side only). The angles are the game's sun angle: {@code 0} is noon ({@code L.x} crosses zero) and {@code 90} is
 * sunset, where the pack swaps the sun for the moon ({@code L.y} crosses zero).
 */
class ShadowOcclusionTransitionTest {

	private static final float STEP = 0.2f;

	@Test
	void acrossNoonTheGateClosesAndNoSectionIsLost() {
		sweep(-2f, 2f, 0f);
	}

	@Test
	void acrossSunsetTheGateClosesAndNoSectionIsLost() {
		sweep(88f, 92f, 0f);
	}

	@Test
	void acrossSunriseTheGateClosesAndNoSectionIsLost() {
		sweep(268f, 272f, 0f);
	}

	@Test
	void acrossATiltedNoonTheGateClosesAndNoSectionIsLost() {
		sweep(-2f, 2f, -40f);
	}

	@Test
	void acrossATiltedSunsetTheGateClosesAndNoSectionIsLost() {
		sweep(88f, 92f, -40f);
	}

	private static void sweep(float from, float to, float pathRotation) {
		ShadowFixture world = world();
		assertOctantDependent(world);
		ShadowCamera previousCamera = null;
		ShadowOcclusion previous = null;
		boolean sawActiveOutside = false;
		boolean sawInactiveInside = false;
		int graphVersion = 0;
		for (float angle = from; angle <= to + 1e-3f; angle += STEP) {
			graphVersion++;
			ShadowCamera camera = cameraAt(angle, pathRotation);
			ShadowOcclusion grid = new ShadowOcclusion();
			grid.build(camera, true, world.storage(), graphVersion, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
			float lx = -camera.modelView().m02();
			float ly = -camera.modelView().m12();
			boolean inside = Math.abs(lx) < ShadowOcclusion.AXIS_FLIP_EPS
				|| Math.abs(ly) < ShadowOcclusion.HORIZON_EPS
				|| (Math.abs(lzOf(camera)) >= ShadowOcclusion.AXIS_FLIP_EPS ? false : pathRotation != 0f);
			if (inside) {
				sawInactiveInside = true;
				assertFalse(grid.active(), "angle " + angle + " is inside a transition window (L=" + lx + "," + ly
					+ "): the cull must be off");
			} else {
				sawActiveOutside = true;
				assertTrue(grid.active(), "angle " + angle + " is outside every window (L=" + lx + "," + ly
					+ "): the cull must be on");
			}
			if (previous != null && previous.active() && grid.active()) {
				assertEquals(previous.exitMask(), grid.exitMask(),
					"two consecutive active frames must agree on the light's octant (angles " + (angle - STEP) + " and "
						+ angle + ")");
				List<String> lost = new ArrayList<>();
				for (int sy = world.minSectionY; sy <= world.maxSectionY; sy++) {
					for (int sx = world.minSectionX; sx <= world.maxSectionX; sx++) {
						// The world's cave is dark from most octants and lit from one; a section frame N's grid lights
						// must not be culled by the grid frame N-1 built.
						if (grid.isLit(sx, sy, 0) && !previous.isLit(sx, sy, 0)) {
							lost.add(sx + "," + sy);
						}
					}
				}
				assertTrue(lost.isEmpty(), "frame " + (angle - STEP) + "->" + angle + " culls " + lost);
			}
			previous = grid;
			previousCamera = camera;
		}
		assertTrue(sawActiveOutside, "the walk must reach frames outside the window (from " + from + " to " + to + ")");
		assertTrue(sawInactiveInside, "the walk must pass through the window");
		assertTrue(previousCamera != null, "the walk made frames");
	}

	/**
	 * A world whose lit set depends on the octant: a roof at section row 1 and a floor at row -1 seal the Y boundary seeds
	 * off, and row 0 is open air in sections 0, 1 and 3 with section 2 solid between them. A light that travels west (its
	 * toward-light east) lights sections 2 and 3 only; a light that travels east lights sections 0 and 1 instead. So a grid
	 * built from the wrong octant would cull a lit section, which is what the sweep checks.
	 */
	private static ShadowFixture world() {
		ShadowFixture world = new ShadowFixture(0, 3, -1, 1, 0, 0);
		world.fill(ShadowFixture.layout(p -> true));
		for (int x : new int[] {0, 1, 3}) {
			world.put(x, 0, 0, ShadowFixture.air());
		}
		return world;
	}

	/** Asserts the world is octant-dependent, so a wrong-octant comparison cannot pass vacuously. */
	private static void assertOctantDependent(ShadowFixture world) {
		ShadowCamera morning = cameraAt(20f, 0f);     // before noon: the light is toward +X, so it travels west
		ShadowCamera afternoon = cameraAt(340f, 0f); // after noon: the light is toward -X, so it travels east
		ShadowOcclusion a = new ShadowOcclusion();
		a.build(morning, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		ShadowOcclusion b = new ShadowOcclusion();
		b.build(afternoon, true, world.storage(), 1, world.minSectionY, world.maxSectionY, 0.0, 0.0, 0.0);
		boolean differs = false;
		for (int sx = world.minSectionX; sx <= world.maxSectionX; sx++) {
			differs |= a.isLit(sx, 0, 0) != b.isLit(sx, 0, 0);
		}
		assertTrue(differs, "the transition world must light a different set from the two X octants");
	}

	/** The light's Z travel component of a frame (negative for a tilted path's after-noon sun). */
	private static float lzOf(ShadowCamera camera) {
		return -camera.modelView().m22();
	}

	/** The frame's shadow camera for a game sun angle (degrees) and a sun path tilt (degrees). */
	private static ShadowCamera cameraAt(float sunAngleDegrees, float pathRotation) {
		FrameUniformsTest.TestInputs in = new FrameUniformsTest.TestInputs();
		in.sunAngleDegrees = sunAngleDegrees;
		FrameUniforms uniforms = new FrameUniforms();
		Map<String, ConstValue> constants = Map.of("shadowDistance",
			ConstValue.parse("float", "140").orElseThrow());
		uniforms.setShadowSettings(ShadowCamera.Settings.of(constants, pathRotation));
		uniforms.setSunPathRotation(pathRotation);
		uniforms.advance(in.build(), 0.05f, -1f);
		return uniforms.shadow();
	}
}
