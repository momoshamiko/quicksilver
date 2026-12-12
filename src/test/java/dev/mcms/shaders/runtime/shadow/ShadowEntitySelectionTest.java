// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The shadow entity selection rules (plan.md E5, "Entities for the shadow"; the Ordering page's {@code shadowEntities} and
 * {@code shadowPlayer} switches; see {@link ShadowEntitySelection}).
 */
final class ShadowEntitySelectionTest {

	private static final double NO_CULL = -1;

	/** A plain entity, next to the camera, not the camera's own. */
	private static ShadowEntitySelection.Facts caster(boolean inFrustum) {
		return new ShadowEntitySelection.Facts(inFrustum, false, false, false, 4.0);
	}

	/** The local player's own body (the camera's entity; a {@code LocalPlayer} the camera loop skips is not this). */
	private static ShadowEntitySelection.Facts player() {
		return new ShadowEntitySelection.Facts(true, false, true, true, 0.0);
	}

	/** The entity the player rides: it carries the player, and is an ordinary entity for the camera's list. */
	private static ShadowEntitySelection.Facts vehicle(boolean inFrustum) {
		return new ShadowEntitySelection.Facts(inFrustum, true, false, false, 4.0);
	}

	@Test
	void anEntityInTheLightFrustumIsKeptWhenEntitiesAreOn() {
		assertTrue(ShadowEntitySelection.keep(caster(true), true, false, NO_CULL));
	}

	@Test
	void theLightFrustumAloneDecidesAPlainEntity() {
		// Only the light's frustum is a visibility fact: the camera's sections and its frustum are not inputs.
		assertFalse(ShadowEntitySelection.keep(caster(false), true, true, NO_CULL));
	}

	@Test
	void aPlainEntityIsDroppedWhenEntitiesAreOff() {
		assertFalse(ShadowEntitySelection.keep(caster(true), false, true, NO_CULL));
	}

	@Test
	void aVehicleCarryingThePlayerIsKeptOutsideTheFrustum() {
		// The game keeps a player's vehicle or mount whatever the frustum says (shouldRender || hasIndirectPassenger).
		assertTrue(ShadowEntitySelection.keep(vehicle(false), true, false, NO_CULL));
	}

	@Test
	void theCullRadiusDropsFartherEntitiesOnlyWhenItIsSet() {
		var far = new ShadowEntitySelection.Facts(true, false, false, false, 400.0 * 400.0);
		assertFalse(ShadowEntitySelection.keep(far, true, true, 160.0));
		assertTrue(ShadowEntitySelection.keep(far, true, true, NO_CULL));
	}

	@Test
	void shadowPlayerIsForcedOnWhileShadowEntitiesIsOn() {
		// The Ordering page: "This is forced on if shadowEntities is enabled." The player keeps its shadow with the switch off.
		assertTrue(ShadowEntitySelection.keep(player(), true, false, NO_CULL));
		assertTrue(ShadowEntitySelection.keep(vehicle(true), true, false, NO_CULL));
	}

	@Test
	void withEntitiesOffThePlayerAndItsVehicleFollowShadowPlayer() {
		assertTrue(ShadowEntitySelection.keep(player(), false, true, NO_CULL));
		assertTrue(ShadowEntitySelection.keep(vehicle(true), false, true, NO_CULL));
		assertFalse(ShadowEntitySelection.keep(player(), false, false, NO_CULL));
		assertFalse(ShadowEntitySelection.keep(vehicle(true), false, false, NO_CULL));
	}

	@Test
	void withEntitiesOffAndShadowPlayerOnOnlyThePlayerAndItsVehicleAreKept() {
		assertFalse(ShadowEntitySelection.keep(caster(true), false, true, NO_CULL));
		assertFalse(ShadowEntitySelection.keep(caster(false), false, true, NO_CULL));
	}

	@Test
	void anotherLocalPlayerIsDropped() {
		// The game's extraction skips every LocalPlayer that is not the camera's entity; the shadow does the same.
		var other = new ShadowEntitySelection.Facts(true, false, false, true, 4.0);
		assertFalse(ShadowEntitySelection.keep(other, true, true, NO_CULL));
	}

	@Test
	void thePreFilterNeverDropsAnEntityThatKeepWouldKeep() {
		// ShadowEntities runs mayKeep before the frustum test: wherever it says no, keep must say no for both frustum answers.
		boolean[] flags = {false, true};
		for (boolean entities : flags) {
			for (boolean player : flags) {
				for (boolean localPlayer : flags) {
					for (boolean carries : flags) {
						for (boolean cameraEntity : flags) {
							if (ShadowEntitySelection.mayKeep(entities, localPlayer, carries)) {
								continue;
							}
							for (boolean inFrustum : flags) {
								var facts = new ShadowEntitySelection.Facts(inFrustum, carries, cameraEntity, localPlayer, 0.0);
								assertFalse(ShadowEntitySelection.keep(facts, entities, player, NO_CULL),
									"mayKeep said no, so keep must drop the entity");
							}
						}
					}
				}
			}
		}
		assertTrue(ShadowEntitySelection.mayKeep(false, true, false), "the player is never pre-filtered");
		assertTrue(ShadowEntitySelection.mayKeep(false, false, true), "the vehicle is never pre-filtered");
		assertFalse(ShadowEntitySelection.mayKeep(false, false, false), "a plain entity is pre-filtered with entities off");
	}

	@Test
	void primitiveKeepMatchesRecordKeepExhaustively() {
		boolean[] flags = {false, true};
		double[] distances = {0.0, 25.0, 100.0, 100.01};
		double[] radii = {-1.0, 0.0, 10.0};
		for (boolean inFrustum : flags) {
			for (boolean carries : flags) {
				for (boolean camEntity : flags) {
					for (boolean localPlayer : flags) {
						for (boolean entities : flags) {
							for (boolean player : flags) {
								for (double distSq : distances) {
									var facts = new ShadowEntitySelection.Facts(inFrustum, carries, camEntity, localPlayer, distSq);
									for (double radius : radii) {
										assertEquals(
											ShadowEntitySelection.keep(facts, entities, player, radius),
											ShadowEntitySelection.keep(inFrustum, carries, camEntity, localPlayer, distSq,
												entities, player, radius),
											() -> "mismatch for " + facts + " radius=" + radius);
									}
								}
							}
						}
					}
				}
			}
		}
	}

	@Test
	void aabbDistanceSquaredCoversInsideEdgeOutsideLargeAndDegenerateBoxes() {
		// Point inside the box: 0.
		assertEquals(0.0, ShadowEntitySelection.aabbDistanceSquared(-2, 0, -2, 2, 4, 2, 0, 2, 0), 0.0);
		// Point on a face/corner: 0.
		assertEquals(0.0, ShadowEntitySelection.aabbDistanceSquared(-2, 0, -2, 2, 4, 2, 2, 4, -2), 0.0);
		// Outside on a single axis: 3^2 = 9.
		assertEquals(9.0, ShadowEntitySelection.aabbDistanceSquared(10, 0, 0, 14, 4, 4, 7, 2, 2), 1e-12);
		// Outside on all three axes: 3^2 + 4^2 + 12^2 = 169.
		assertEquals(169.0, ShadowEntitySelection.aabbDistanceSquared(3, 4, 12, 5, 6, 14, 0, 0, 0), 1e-12);
		// Large entity whose center is at x = 25 (outside radius 20) but closest edge is at x = 18 (inside radius 20).
		double edgeDistSq = ShadowEntitySelection.aabbDistanceSquared(18, -2, -2, 32, 6, 2, 0, 0, 0);
		assertEquals(18.0 * 18.0, edgeDistSq, 1e-12);
		assertTrue(ShadowEntitySelection.withinDistance(25.0 * 25.0, edgeDistSq, 20.0));
		assertFalse(ShadowEntitySelection.withinDistance(25.0 * 25.0, edgeDistSq, 17.5));
		// Degenerate inverted box or NaN stays conservative (0.0).
		assertEquals(0.0, ShadowEntitySelection.aabbDistanceSquared(5, 0, 0, 2, 4, 4, 100, 0, 0), 0.0);
		assertEquals(0.0, ShadowEntitySelection.aabbDistanceSquared(Double.NaN, 0, 0, 2, 4, 4, 100, 0, 0), 0.0);
	}

	@Test
	void withinDistanceHandlesUnlimitedZeroAndPositiveRadii() {
		assertTrue(ShadowEntitySelection.withinDistance(1e9, 1e9, -1.0), "negative radius disables distance cull");
		assertFalse(ShadowEntitySelection.withinDistance(0.0, 0.0, 0.0), "zero radius disables non-player shadows even at distance 0");
		assertTrue(ShadowEntitySelection.withinDistance(100.0, 100.0, 10.0), "exact boundary is kept");
		assertFalse(ShadowEntitySelection.withinDistance(100.01, 100.01, 10.0), "outside boundary is dropped");
		assertTrue(ShadowEntitySelection.withinDistance(400.0, 81.0, 10.0), "AABB edge inside keeps large entity");
	}

	@Test
	void playerAndVehicleAreExemptFromSmallOrZeroEntityShadowDistanceMul() {
		double terrainCull = 128.0;
		// Pack sets entityShadowDistanceMul = 0.0 (disabled) or small (3.2 blocks) while player in 3rd person is 4 blocks away.
		for (double entityCull : new double[] {0.0, 3.2}) {
			double playerRadius = ShadowEntitySelection.activeCullRadius(true, false, terrainCull, entityCull);
			double vehicleRadius = ShadowEntitySelection.activeCullRadius(false, true, terrainCull, entityCull);
			double mobRadius = ShadowEntitySelection.activeCullRadius(false, false, terrainCull, entityCull);
			assertEquals(terrainCull, playerRadius, 0.0);
			assertEquals(terrainCull, vehicleRadius, 0.0);
			assertEquals(entityCull, mobRadius, 0.0);

			// At 4 blocks (distSq = 16): player and mount stay kept; plain mob is dropped.
			assertTrue(ShadowEntitySelection.keep(true, false, true, true, 16.0, true, true, playerRadius));
			assertTrue(ShadowEntitySelection.keep(false, true, false, false, 16.0, false, true, vehicleRadius));
			assertFalse(ShadowEntitySelection.withinDistance(16.0, 16.0, mobRadius));
			assertFalse(ShadowEntitySelection.keep(true, false, false, false, 16.0, true, true, mobRadius));
		}
	}
}
