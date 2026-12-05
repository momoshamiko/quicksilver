// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.terrain;

import java.util.HashMap;
import java.util.Map;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import net.caffeinemc.mods.sodium.client.render.chunk.occlusion.DirectionalVisGraph;
import net.caffeinemc.mods.sodium.client.render.chunk.occlusion.VisibilityEncoding;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.storage.SectionStorage;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.minecraft.client.renderer.chunk.VisibilitySet;
import net.minecraft.core.SectionPos;
import dev.mcms.shaders.pack.ConstValue;
import dev.mcms.shaders.runtime.shadow.ShadowCamera;

/**
 * A synthetic world for {@code ShadowOcclusionTest}: a heightmap of section layouts, each a real Sodium
 * {@link DirectionalVisGraph} resolved into a real {@link RenderSection} (its {@code visibilityData} encoded by
 * {@link VisibilityEncoding#encode}), plus a camera-relative {@link ShadowCamera} whose light direction the test picks.
 *
 * <p>Sections are indexed in section coordinates. A section whose layout is {@code null} is absent from the storage (the
 * loaded edge); one built from a layout is built, with the layout's own flags (block geometry when the layout has any
 * opaque block, so a solid section is not "invisible").
 *
 * <p>{@link #camera} takes the direction <em>toward</em> the light (the {@code ShadowCamera.update} convention), not the
 * light's travel direction. The {@link SectionLayout} of a section is its built info; {@link #buriedZeroQuad} is the
 * opaque-everywhere layout Sodium gives a fully enclosed section (no render pass, {@code visibilityData == [0L]}, so it
 * reads as invisible yet connects nothing).
 */
public final class ShadowFixture {

	/** Section-grid extent of the fixture: the sections it can build. */
	public final int minSectionX, maxSectionX, minSectionY, maxSectionY, minSectionZ, maxSectionZ;

	private final Storage storage = new Storage();
	/** The sections by key in Sodium's own long-keyed map shape (no boxing per lookup, as its storage has none). */
	private final Long2ObjectOpenHashMap<RenderSection> sections = new Long2ObjectOpenHashMap<>();
	/** One region per section: a region holds 8 x 4 x 8 sections, and the fixture's sections may collide in one. */
	private final Map<Long, RenderRegion> regions = new HashMap<>();

	public ShadowFixture(int minX, int maxX, int minY, int maxY, int minZ, int maxZ) {
		this.minSectionX = minX;
		this.maxSectionX = maxX;
		this.minSectionY = minY;
		this.maxSectionY = maxY;
		this.minSectionZ = minZ;
		this.maxSectionZ = maxZ;
	}

	/** Fills every section of the box with {@code layout} (or removes it when {@code layout} is null). */
	public ShadowFixture fill(SectionLayout layout) {
		for (int y = this.minSectionY; y <= this.maxSectionY; y++) {
			for (int z = this.minSectionZ; z <= this.maxSectionZ; z++) {
				for (int x = this.minSectionX; x <= this.maxSectionX; x++) {
					put(x, y, z, layout);
				}
			}
		}
		return this;
	}

	/**
	 * Puts one section built from {@code layout}. A section with any opaque block gets block geometry (so it is not
	 * "invisible"); an empty one is Sodium's {@link BuiltSectionInfo#EMPTY}.
	 */
	public ShadowFixture put(int x, int y, int z, SectionLayout layout) {
		long key = SectionPos.asLong(x, y, z);
		if (layout == null) {
			this.sections.remove(key);
			return this;
		}
		RenderSection section = createSection(x, y, z);
		section.setInfo(layout.info());
		this.sections.put(key, section);
		return this;
	}

	/** Puts an unbuilt section: no {@code visibilityData}, no flags (so {@code isInvisible()} is true). */
	public ShadowFixture putUnbuilt(int x, int y, int z) {
		long key = SectionPos.asLong(x, y, z);
		RenderSection section = createSection(x, y, z);
		section.setInfo(null);  // no flags, no visibility data: unbuilt
		this.sections.put(key, section);
		return this;
	}

	/** A section in its own fresh region, registered with the region. */
	private RenderSection createSection(int x, int y, int z) {
		RenderRegion region = region(x, y, z);
		RenderSection section = new RenderSection(region, x, y, z);
		region.addSection(section);
		return section;
	}

	/**
	 * An all-air world for the near-plane band tests: the band is exactly the sections the low sun's near plane dips into,
	 * so a test places its run, buried section and cave at the coordinates it probes, and every other column stays clean.
	 */
	public static ShadowFixture bandSky() {
		ShadowFixture world = new ShadowFixture(-14, 6, -8, 4, -3, 3);
		world.fill(ShadowFixture.air());
		return world;
	}

	/** The unit light direction the band tests use: toward a 20-degree sun east and above, so the light travels west and down. */
	public static double[] lowSunTravel() {
		double elevation = Math.toRadians(20.0);
		return new double[] {-Math.cos(elevation), -Math.sin(elevation)};
	}

	/**
	 * A camera at {@code (cx, cy, cz)} whose light lies along the direction <em>toward</em> the light, with the given
	 * {@code sunPathRotation}, shadow distance and {@code shadowIntervalSize}.
	 */
	public static ShadowCamera shadowCamera(double cx, double cy, double cz, double travelX, double travelY,
			float pathRotation, float distance, float intervalSize) {
		Map<String, ConstValue> constants = new HashMap<>();
		constants.put("shadowDistance", ConstValue.parse("float", Float.toString(distance)).orElseThrow());
		constants.put("shadowIntervalSize", ConstValue.parse("float", Float.toString(intervalSize)).orElseThrow());
		ShadowCamera camera = new ShadowCamera();
		camera.configure(ShadowCamera.Settings.of(constants, pathRotation));
		camera.update(cx, cy, cz, (float) -travelX, (float) -travelY, 0f);
		return camera;
	}

	/**
	 * Links every section to its Y neighbours the way Sodium's {@code connectNeighborNodes} does: {@code adjacentUp} and
	 * {@code adjacentDown} on both sides. Call after the world is filled; a section added later is not linked unless this
	 * runs again.
	 */
	public ShadowFixture wireColumns() {
		for (RenderSection section : this.sections.values()) {
			RenderSection up = this.sections.get(SectionPos.asLong(section.getChunkX(), section.getChunkY() + 1,
				section.getChunkZ()));
			RenderSection down = this.sections.get(SectionPos.asLong(section.getChunkX(), section.getChunkY() - 1,
				section.getChunkZ()));
			section.adjacentUp = up;
			section.adjacentDown = down;
		}
		return this;
	}

	/** How many consistent lookups the storage answered since the last {@link #resetLookups} (the column walk's cost). */
	public int lookups() {
		return this.storage.lookups;
	}

	/** Zeroes the lookup counter (before a timed or counted build). */
	public ShadowFixture resetLookups() {
		this.storage.lookups = 0;
		return this;
	}

	/** Disposes one section (Sodium's {@code RenderSection.delete}), leaving it in the storage as Sodium does. */
	public ShadowFixture disposeSection(int x, int y, int z) {
		RenderSection section = this.sections.get(SectionPos.asLong(x, y, z));
		if (section != null) {
			section.delete();
		}
		return this;
	}

	/** The built info the section at these coordinates carries (tests: a comparison baseline). */
	public BuiltSectionInfo infoOf(int x, int y, int z) {
		RenderSection section = this.sections.get(SectionPos.asLong(x, y, z));
		if (section == null) {
			return null;
		}
		// A section does not expose its stored info, so rebuild an equal one from its own encoded data and flags.
		BuiltSectionInfo.Builder builder = new BuiltSectionInfo.Builder();
		if (!section.isInvisible()) {
			builder.addRenderPass(DefaultTerrainRenderPasses.SOLID);
		}
		builder.setOcclusionData(SectionLayout.decode(section.getVisibilityData()));
		return builder.build();
	}

	/** The section built at these coordinates, or null when absent (tests). */
	public RenderSection section(int x, int y, int z) {
		return this.sections.get(SectionPos.asLong(x, y, z));
	}

	/** A fresh region per section (a region's own section index is its chunk modulo 8 x 4 x 8). */
	private RenderRegion region(int x, int y, int z) {
		RenderRegion region = new RenderRegion(x, y, z, null);
		this.regions.put(SectionPos.asLong(x, y, z), region);
		return region;
	}

	public SectionStorage storage() {
		return this.storage;
	}

	/**
	 * A camera at {@code (cx, cy, cz)} whose light lies along {@code towardLight} (unit, pointing toward the light, as
	 * {@code ShadowCamera.update} takes it), with a {@code sunPathRotation} of {@code pathRotation} degrees and the given
	 * shadow distance (the light's frustum's half-width, which the grid is clipped to).
	 *
	 * @param towardLightX the light's X in player space, pointing toward the light
	 * @param towardLightY the light's Y in player space
	 * @param towardLightZ the light's Z in player space
	 */
	public ShadowCamera camera(double cx, double cy, double cz, float towardLightX, float towardLightY,
			float towardLightZ, float pathRotation, float distance) {
		Map<String, ConstValue> constants = new HashMap<>();
		constants.put("shadowDistance", ConstValue.parse("float", Float.toString(distance)).orElseThrow());
		ShadowCamera camera = new ShadowCamera();
		camera.configure(ShadowCamera.Settings.of(constants, pathRotation));
		camera.update(cx, cy, cz, towardLightX, towardLightY, towardLightZ);
		return camera;
	}

	/**
	 * A fully opaque section with no render pass: Sodium's {@code VisibilitySet[]} of one all-zero set encodes to
	 * {@code [0L]}, and with no render pass, entities or sprites the section reads as <em>invisible</em>. This is the
	 * buried zero-quad section ADR 0011's near-plane band guards: invisible, but it connects nothing.
	 */
	public static SectionLayout buriedZeroQuad() {
		BuiltSectionInfo.Builder builder = new BuiltSectionInfo.Builder();
		builder.setOcclusionData(new VisibilitySet[] {new VisibilitySet()});  // all false: nothing connects
		return new SectionLayout(builder.build());
	}

	/** One section's layout: opaque blocks in section-local coordinates 0..15, or a pure-air section. */
	public static SectionLayout layout(java.util.function.IntPredicate solid) {
		DirectionalVisGraph graph = new DirectionalVisGraph();
		boolean any = false;
		for (int y = 0; y < 16; y++) {
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					if (solid.test(local(x, y, z))) {
						graph.setOpaque(x, y, z);
						any = true;
					}
				}
			}
		}
		VisibilitySet[] sets = graph.resolve();
		BuiltSectionInfo.Builder builder = new BuiltSectionInfo.Builder();
		if (any) {
			builder.addRenderPass(DefaultTerrainRenderPasses.SOLID);
		}
		builder.setOcclusionData(sets);
		return new SectionLayout(builder.build());
	}

	/** The synthetic layouts' common case: a 16-block floor at local Y 0, open air above. */
	public static boolean solidFloor(int p) {
		return (p >> 8 & 15) == 0;
	}

	/** A pure-air section: Sodium's {@code BuiltSectionInfo.EMPTY} (all faces connected, no geometry). */
	public static SectionLayout air() {
		return new SectionLayout(BuiltSectionInfo.EMPTY);
	}

	public static int local(int x, int y, int z) {
		return (y << 8) | (z << 4) | x;
	}

	/** One section's built info and its encoded visibility data. */
	public record SectionLayout(BuiltSectionInfo info) {
		/** The visibility sets an encoded array stands for (tests: rebuild a comparison info). */
		static VisibilitySet[] decode(long[] encoded) {
			if (encoded == null) {
				return new VisibilitySet[] {new VisibilitySet()};
			}
			VisibilitySet[] sets = new VisibilitySet[encoded.length];
			for (int i = 0; i < encoded.length; i++) {
				VisibilitySet set = new VisibilitySet();
				for (int from = 0; from < 6; from++) {
					for (int to = 0; to < 6; to++) {
						if ((encoded[i] & (1L << VisibilityEncoding.bit(from, to))) != 0L) {
							set.set(net.minecraft.core.Direction.values()[from],
								net.minecraft.core.Direction.values()[to], true);
						}
					}
				}
				sets[i] = set;
			}
			return sets;
		}
	}

	private final class Storage implements SectionStorage {
		int lookups;

		@Override
		public RenderSection getCurrent(long key) {
			return sections.get(key);
		}

		@Override
		public RenderSection getConsistent(long key) {
			this.lookups++;
			return sections.get(key);
		}

		@Override
		public boolean hasSectionConsistent(long key) {
			return sections.containsKey(key);
		}

		@Override
		public void queuePut(long key, RenderSection section) {
			throw new UnsupportedOperationException();
		}

		@Override
		public RenderSection queueRemove(long key) {
			throw new UnsupportedOperationException();
		}

		@Override
		public void deleteAll() {
			throw new UnsupportedOperationException();
		}

		@Override
		public int size() {
			return sections.size();
		}

		@Override
		public void startSafeReadPhase() {
			throw new UnsupportedOperationException();
		}

		@Override
		public void endSafeReadPhase() {
			throw new UnsupportedOperationException();
		}

		@Override
		public String getDebugInfo() {
			return "fixture";
		}
	}
}
