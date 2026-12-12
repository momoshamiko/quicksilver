// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.terrain;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.mcms.shaders.pack.ConstValue;
import dev.mcms.shaders.pack.ShaderProperties.ShadowCulling;
import dev.mcms.shaders.runtime.shadow.ShadowCamera;
import java.util.List;
import java.util.Map;
import org.joml.Matrix4f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link ShadowTerrain#mayShadeEntity} and {@link ShadowTerrain#isEntityAreaLit} against the real caster cull and
 * shadow occlusion grid.
 */
final class ShadowTerrainEntityCullTest {

	/** 90-degree perspective camera looking down -Z (camera-relative). */
	private static final Matrix4f PERSPECTIVE = new Matrix4f().setPerspective((float) Math.toRadians(90.0), 1f, 0.05f, 512f);
	/** Orthographic camera looking down -Z with exact side planes x in [-10, 10] and y in [-10, 10]. */
	private static final Matrix4f ORTHO = new Matrix4f().setOrtho(-10f, 10f, -10f, 10f, 0.1f, 100f);

	@AfterEach
	void cleanup() {
		System.clearProperty("mcms.shaders.shadowCasterCull");
		System.clearProperty("mcms.shaders.shadowOcclusion");
		ShadowTerrain.get().detach();
	}

	private static ShadowCamera overheadCamera(ShadowCulling culling, float voxelDistance) {
		ShadowCamera cam = new ShadowCamera();
		cam.configure(ShadowCamera.Settings.of(Map.of(
			"shadowDistance", new ConstValue("float", List.of(128.0)),
			"voxelDistance", new ConstValue("float", List.of((double) voxelDistance))),
			0f, culling));
		// Sun straight overhead (+Y): light travels straight down (-Y).
		cam.update(0.0, 64.0, 0.0, 0f, 1f, 0f);
		return cam;
	}

	@Test
	void mayShadeEntityKeepsEverythingWhenCastersAreInactive() {
		ShadowTerrain terrain = ShadowTerrain.get();
		terrain.detach();
		assertFalse(terrain.castersActive());
		assertTrue(terrain.mayShadeEntity(-5, 60, 40, 5, 68, 50, 0, 64, 0), "detached -> conservative true");

		// attach resets castersActive to false until configureCasters / build runs.
		ShadowCamera cam = overheadCamera(ShadowCulling.TRUE, 160f);
		terrain.attach(cam, true);
		assertFalse(terrain.castersActive());
		assertTrue(terrain.mayShadeEntity(-5, 60, 40, 5, 68, 50, 0, 64, 0));

		// shadow.culling = FALSE leaves castersActive false.
		ShadowCamera noCull = overheadCamera(ShadowCulling.FALSE, 160f);
		terrain.attach(noCull, false);
		assertFalse(terrain.configureCasters(noCull, PERSPECTIVE));
		assertFalse(terrain.castersActive());
		assertTrue(terrain.mayShadeEntity(-5, 60, 40, 5, 68, 50, 0, 64, 0));

		// -Dmcms.shaders.shadowCasterCull=false leaves castersActive false.
		System.setProperty("mcms.shaders.shadowCasterCull", "false");
		terrain.attach(cam, true);
		assertFalse(terrain.configureCasters(cam, PERSPECTIVE));
		assertFalse(terrain.castersActive());
		assertTrue(terrain.mayShadeEntity(-5, 60, 40, 5, 68, 50, 0, 64, 0));
	}

	@Test
	void mayShadeEntityCullsBehindCameraAndRespectsTwoBlockMargin() {
		ShadowTerrain terrain = ShadowTerrain.get();
		ShadowCamera cam = overheadCamera(ShadowCulling.TRUE, 160f);
		terrain.attach(cam, true);
		assertTrue(terrain.configureCasters(cam, PERSPECTIVE));
		assertTrue(terrain.castersActive());

		double camX = 100.0, camY = 64.0, camZ = -200.0;
		// Entity in front of camera (-Z): kept.
		assertTrue(terrain.mayShadeEntity(camX - 1, camY - 1, camZ - 20, camX + 1, camY + 1, camZ - 18, camX, camY, camZ));
		// Entity well behind camera (+Z) under overhead light: culled.
		assertFalse(terrain.mayShadeEntity(camX - 1, camY - 1, camZ + 20, camX + 1, camY + 1, camZ + 22, camX, camY, camZ));
		// Narrow box centered at x = 0: inflated half-width is 2.5, so behind camera at z = +5..+6 (inflated minZ = +3.0 > 2.5) is culled.
		assertFalse(terrain.mayShadeEntity(camX - 0.5, camY - 0.5, camZ + 5.0, camX + 0.5, camY + 0.5, camZ + 6.0,
			camX, camY, camZ));
		// Non-finite or inverted AABB stays conservative.
		assertTrue(terrain.mayShadeEntity(Double.NaN, 0, 20, 1, 1, 21, 0, 0, 0));
		assertTrue(terrain.mayShadeEntity(5, 0, 20, 1, 1, 21, 0, 0, 0));

		// Orthographic left plane at x >= -10 tests the exact 2.0-block ENTITY_CASTER_MARGIN:
		assertTrue(terrain.configureCasters(cam, ORTHO));
		// maxX = -11.5 -> inflated maxX = -9.5 >= -10 -> kept!
		assertTrue(terrain.mayShadeEntity(camX - 12.5, camY - 1, camZ - 20, camX - 11.5, camY + 1, camZ - 18,
			camX, camY, camZ));
		// maxX = -12.5 -> inflated maxX = -10.5 < -10 -> culled!
		assertFalse(terrain.mayShadeEntity(camX - 13.5, camY - 1, camZ - 20, camX - 12.5, camY + 1, camZ - 18,
			camX, camY, camZ));
	}

	@Test
	void mayShadeEntityRespectsReversedVoxelDistanceKeepCube() {
		ShadowTerrain terrain = ShadowTerrain.get();
		ShadowCamera cam = overheadCamera(ShadowCulling.REVERSED, 24f);
		terrain.attach(cam, false);
		assertTrue(terrain.configureCasters(cam, PERSPECTIVE));
		assertTrue(terrain.castersActive());

		// Behind camera at z = +20: inside voxelDistance = 24 keep cube -> kept.
		assertTrue(terrain.mayShadeEntity(-1, 63, 19, 1, 65, 21, 0, 64, 0));
		// Behind camera at z = +35: outside voxelDistance + ENTITY_CASTER_MARGIN -> culled.
		assertFalse(terrain.mayShadeEntity(-1, 63, 35, 1, 65, 37, 0, 64, 0));
	}

	@Test
	void isEntityAreaLitCullsUndergroundEntitiesAndKeepsAirborneStraddlingAndGiantEntities() {
		// World with solid rock underground (sy < 0), solid floor at sy = 0, open air above (sy > 0), and a sealed
		// underground air pocket at (0, -2, 0) surrounded on all sides by solid rock.
		ShadowFixture world = new ShadowFixture(-8, 8, -4, 4, -8, 8);
		world.fill(ShadowFixture.layout(p -> true));
		ShadowFixture.SectionLayout floor = ShadowFixture.layout(ShadowFixture::solidFloor);
		for (int sx = -8; sx <= 8; sx++) {
			for (int sz = -8; sz <= 8; sz++) {
				world.put(sx, 0, sz, floor);
				for (int sy = 1; sy <= 4; sy++) {
					world.put(sx, sy, sz, ShadowFixture.air());
				}
			}
		}
		world.put(0, -2, 0, ShadowFixture.air());
		// Light pointing from east/above (+0.1, +0.995, 0), traveling west/down (-0.1, -0.995, 0).
		ShadowCamera cam = world.camera(0.0, 24.0, 0.0, 0.1f, 0.995f, 0f, 0f, 64f);
		ShadowTerrain terrain = ShadowTerrain.get();
		terrain.detach();
		// Inactive occlusion always returns true.
		assertTrue(terrain.isEntityAreaLit(2.0, -30.0, 2.0, 3.0, -28.0, 3.0));

		terrain.attach(cam, true);
		terrain.buildOcclusion(cam, world.storage(), null, -4, 4, 0.0, 24.0, 0.0);
		assertTrue(terrain.occlusionActive(), "occlusion grid must be active for the test fixture");

		// Airborne entity in lit air section (sx=0, sy=2, sz=0 -> world y = 32..34): kept.
		assertTrue(terrain.isEntityAreaLit(2.0, 32.0, 2.0, 3.0, 34.0, 3.0), "airborne entity in lit section");

		// Underground entity wholly inside sealed dark cave section (sx=0, sy=-2, sz=0 -> world y = -30..-28): culled!
		assertFalse(terrain.isEntityAreaLit(2.0, -30.0, 2.0, 3.0, -28.0, 3.0),
			"underground entity inside sealed cave beneath solid floor is culled");

		// Entity straddling lit section (sy=0, floor top is lit from above) and unlit section (sy=-1): kept!
		assertTrue(terrain.isEntityAreaLit(2.0, -1.0, 2.0, 3.0, 1.0, 3.0),
			"entity straddling lit and unlit sections must be kept");

		// Box spanning exactly 64 wholly unlit underground sections (sx=-4..3, sz=-4..3, sy=-2 after +2.0 inflation) is culled.
		assertFalse(terrain.isEntityAreaLit(-62.0, -28.0, -62.0, 61.0, -24.0, 61.0),
			"64 unlit underground sections stay culled");

		// Giant entity spanning > 64 wholly unlit underground sections (sx=-5..4, sz=-5..4, sy=-2 -> 100 sections): conservative true!
		assertTrue(terrain.isEntityAreaLit(-64.0, -28.0, -64.0, 65.0, -24.0, 65.0),
			"giant entity spanning >64 sections falls back to true");

		// Non-finite or inverted bounds stay conservative.
		assertTrue(terrain.isEntityAreaLit(Double.NaN, -30, 2, 3, -28, 3));
		assertTrue(terrain.isEntityAreaLit(5, -30, 2, 3, -28, 3));
	}

	@Test
	void isEntityAreaLitInflatesByEntityCasterMarginAcrossSectionBoundaries() {
		// Solid rock underground for sx <= 0 with a sealed cave at (0, -2, 0) beneath a solid floor at sy = 0;
		// open sunlit chasm at sx >= 1 (x = 16..31) all the way down through sy = -4..4.
		// Light comes from west/above (-0.1, +0.995, 0) and travels east/down (+0.1, -0.995, 0), so (0, -2, 0) stays
		// unlit while its east neighbor (1, -2, 0) is directly sunlit.
		ShadowFixture world = new ShadowFixture(-8, 8, -4, 4, -8, 8);
		world.fill(ShadowFixture.layout(p -> true));
		ShadowFixture.SectionLayout floor = ShadowFixture.layout(ShadowFixture::solidFloor);
		for (int sx = -8; sx <= 8; sx++) {
			for (int sz = -8; sz <= 8; sz++) {
				if (sx <= 0) {
					world.put(sx, 0, sz, floor);
					for (int sy = 1; sy <= 4; sy++) {
						world.put(sx, sy, sz, ShadowFixture.air());
					}
				} else {
					for (int sy = -4; sy <= 4; sy++) {
						world.put(sx, sy, sz, ShadowFixture.air());
					}
				}
			}
		}
		world.put(0, -2, 0, ShadowFixture.air());

		ShadowCamera cam = world.camera(0.0, 24.0, 0.0, -0.1f, 0.995f, 0f, 0f, 64f);
		ShadowTerrain terrain = ShadowTerrain.get();
		terrain.attach(cam, true);
		terrain.buildOcclusion(cam, world.storage(), null, -4, 4, 0.0, 24.0, 0.0);
		assertTrue(terrain.occlusionActive(), "occlusion grid must be active for the boundary fixture");

		// Entity deep inside unlit (0, -2, 0): inflated [2..7, -28..-22, 2..7] stays wholly inside (0, -2, 0) -> culled.
		assertFalse(terrain.isEntityAreaLit(4.0, -26.0, 4.0, 5.0, -24.0, 5.0),
			"entity deep inside unlit section surrounded by unlit sections is culled");

		// Entity > 2.0 blocks from the x = 16 boundary: maxX + 2.0 = 15.5 stays in sx = 0 -> culled.
		assertFalse(terrain.isEntityAreaLit(12.5, -26.0, 4.0, 13.5, -24.0, 5.0),
			"entity more than ENTITY_CASTER_MARGIN away from lit boundary is still culled");

		// Entity sitting just inside unlit (0, -2, 0) near the x = 16 boundary to lit (1, -2, 0):
		// raw box lies wholly in sx = 0, but maxX + ENTITY_CASTER_MARGIN = 17.8 reaches sx = 1 -> kept!
		assertTrue(terrain.isEntityAreaLit(14.5, -26.0, 4.0, 15.8, -24.0, 5.0),
			"entity near lit east section boundary is kept by ENTITY_CASTER_MARGIN inflation");

		// Entity sitting just below lit floor section sy = 0 (y = 0..15) inside unlit (0, -1, 0):
		// raw box lies wholly in sy = -1, but maxY + ENTITY_CASTER_MARGIN = 1.8 reaches sy = 0 -> kept!
		assertTrue(terrain.isEntityAreaLit(4.0, -1.5, 4.0, 5.0, -0.2, 5.0),
			"entity near lit top section boundary is kept by ENTITY_CASTER_MARGIN inflation");

		// Mirror on the negative-X boundary: sunlit chasm at sx <= -1 (x < 0), light from east/above (+0.1, +0.995, 0).
		ShadowFixture westChasm = new ShadowFixture(-8, 8, -4, 4, -8, 8);
		westChasm.fill(ShadowFixture.layout(p -> true));
		for (int sx = -8; sx <= 8; sx++) {
			for (int sz = -8; sz <= 8; sz++) {
				if (sx >= 0) {
					westChasm.put(sx, 0, sz, floor);
					for (int sy = 1; sy <= 4; sy++) {
						westChasm.put(sx, sy, sz, ShadowFixture.air());
					}
				} else {
					for (int sy = -4; sy <= 4; sy++) {
						westChasm.put(sx, sy, sz, ShadowFixture.air());
					}
				}
			}
		}
		westChasm.put(0, -2, 0, ShadowFixture.air());
		ShadowCamera eastCam = westChasm.camera(0.0, 24.0, 0.0, 0.1f, 0.995f, 0f, 0f, 64f);
		terrain.attach(eastCam, true);
		terrain.buildOcclusion(eastCam, westChasm.storage(), null, -4, 4, 0.0, 24.0, 0.0);
		assertTrue(terrain.occlusionActive());

		// Deep inside unlit (0, -2, 0) -> culled.
		assertFalse(terrain.isEntityAreaLit(4.0, -26.0, 4.0, 5.0, -24.0, 5.0));
		// Just inside unlit (0, -2, 0) near x = 0 boundary: minX - 2.0 = -1.8 reaches lit sx = -1 -> kept!
		assertTrue(terrain.isEntityAreaLit(0.2, -26.0, 4.0, 1.5, -24.0, 5.0),
			"entity near lit west section boundary is kept by ENTITY_CASTER_MARGIN inflation");
	}
}
