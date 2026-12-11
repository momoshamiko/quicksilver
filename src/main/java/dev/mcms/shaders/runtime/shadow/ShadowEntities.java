// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.shadow;

import dev.mcms.shaders.runtime.terrain.ShadowTerrain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.animal.happyghast.HappyGhast;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.monster.Guardian;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.monster.illager.Illusioner;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;

/**
 * The shadow entity list (plan.md E5, "Entities for the shadow"): a second extraction of the level's entities with the
 * light's {@code Frustum}, run at the tail of {@code LevelExtractor.extractVisibleEntities} (after the camera's
 * extraction, so the camera's view scale and its per-entity resets are already done) and kept in an engine list. The
 * game's list is untouched: the camera's {@code LevelRenderState.entityRenderStates} stays as the camera extracted it.
 *
 * <p>Why a second list and not forcing visibility on the camera's list: the camera's list is culled by the camera's
 * frustum and sections, and the pack's shadow must include casters outside them (a caster behind the camera still shades
 * what the light sees). Forcing the camera's list to the light's visibility would also add draws to the camera's own
 * frame. The rules are {@link ShadowEntitySelection}'s.
 *
 * <p>Sodium's entity culling: Sodium wraps {@code EntityRenderer.shouldRender} with its camera-visibility test
 * ({@code SodiumWorldRenderer.isEntityVisible}, javap beta.1 and beta.5 identical). While the light's frustum test runs,
 * {@link #cameraCullingWaived} is true, and {@code SodiumEngineEntityCullMixin} answers that test true, so the light's
 * frustum alone decides.
 *
 * <p>Per-frame CPU optimizations (guarded by {@code -Dmcms.shaders.shadowEntityOpt}, default on):
 * <ul>
 * <li>Honours the pack's {@code entityShadowDistanceMul} via {@link ShadowCamera#effectiveEntityCullRadius()} (with the
 * local player and its mount exempt from shrink so player shadows stay intact).</li>
 * <li>Rejects out-of-range entities before {@code dispatcher.shouldRender} (checking squared center distance first, then
 * AABB distance for large entities near the edge), and rejects entities that cannot shade the camera view
 * ({@link ShadowTerrain#mayShadeEntity}) or lie wholly inside occluded underground sections
 * ({@link ShadowTerrain#isEntityAreaLit}).</li>
 * <li>Reuses {@link EntityRenderState} instances already extracted by the main camera pass in the same
 * {@code LevelExtractor.extractVisibleEntities} call via a reusable identity table ({@link IdentityStateCache}), cleared
 * in {@code finally} at the end of every extraction and on detach so zero entity references ever outlive the call.</li>
 * </ul>
 *
 * <p>Inert while no set is active: {@link #attach} is called at a set's activation and {@link #detach} at its release; with
 * no camera attached, {@link #extract} returns on one null check.
 */
public final class ShadowEntities {

	/** Fast-reject padding in blocks past {@code activeCull} before reading an entity's bounding box. */
	private static final double FAR_CENTER_PADDING = 16.0;

	private static final ShadowEntities INSTANCE = new ShadowEntities();

	public static ShadowEntities get() {
		return INSTANCE;
	}

	/**
	 * Reusable open-addressing identity cache from {@link Entity} (or any object key in tests) to its camera-extracted
	 * {@link EntityRenderState}. Allocates nothing after warmup; {@link #clear()} drops every reference.
	 */
	static final class IdentityStateCache {
		private static final int INITIAL_CAPACITY = 64;
		private Object[] keys;
		private EntityRenderState[] values;
		private int mask;
		private int size;

		IdentityStateCache() {
			this(INITIAL_CAPACITY);
		}

		IdentityStateCache(int initialCapacity) {
			int cap = 16;
			while (cap < initialCapacity) {
				cap <<= 1;
			}
			this.keys = new Object[cap];
			this.values = new EntityRenderState[cap];
			this.mask = cap - 1;
		}

		void put(Object key, EntityRenderState value) {
			if (key == null || value == null) {
				return;
			}
			if ((this.size + 1) * 2 > this.keys.length) {
				grow();
			}
			insert(key, value);
		}

		private void insert(Object key, EntityRenderState value) {
			Object[] ks = this.keys;
			int m = this.mask;
			int idx = mix(System.identityHashCode(key)) & m;
			while (true) {
				Object existing = ks[idx];
				if (existing == null) {
					ks[idx] = key;
					this.values[idx] = value;
					this.size++;
					return;
				}
				if (existing == key) {
					this.values[idx] = value;
					return;
				}
				idx = (idx + 1) & m;
			}
		}

		@Nullable EntityRenderState get(Object key) {
			if (this.size == 0 || key == null) {
				return null;
			}
			Object[] ks = this.keys;
			int m = this.mask;
			int idx = mix(System.identityHashCode(key)) & m;
			while (true) {
				Object existing = ks[idx];
				if (existing == null) {
					return null;
				}
				if (existing == key) {
					return this.values[idx];
				}
				idx = (idx + 1) & m;
			}
		}

		void clear() {
			if (this.size > 0) {
				Arrays.fill(this.keys, null);
				Arrays.fill(this.values, null);
				this.size = 0;
			}
		}

		int size() {
			return this.size;
		}

		int capacity() {
			return this.keys.length;
		}

		private void grow() {
			Object[] oldKeys = this.keys;
			EntityRenderState[] oldValues = this.values;
			int newCap = oldKeys.length << 1;
			this.keys = new Object[newCap];
			this.values = new EntityRenderState[newCap];
			this.mask = newCap - 1;
			this.size = 0;
			for (int i = 0; i < oldKeys.length; i++) {
				if (oldKeys[i] != null) {
					insert(oldKeys[i], oldValues[i]);
				}
			}
		}

		private static int mix(int h) {
			h *= 0x9E3779B9;
			return h ^ (h >>> 16);
		}
	}

	private @Nullable ShadowCamera camera;
	private ShadowPassSequence.@Nullable Content content;
	private final List<EntityRenderState> entityStates = new ArrayList<>();
	private final IdentityStateCache cameraStates = new IdentityStateCache();
	private boolean capturingCameraStates;
	/** The light's frustum matrix (player space to clip space), copied from the camera each frame. */
	private final Matrix4f lightMatrix = new Matrix4f();
	/**
	 * The {@code Frustum}'s left factor: its planes are {@code frustumStorage * lightMatrix} (javap {@code Frustum.calculateFrustum}:
	 * {@code arg2.mul(arg1, matrix)}). It stays the identity, so the planes come from the light's matrix alone; nothing writes it.
	 */
	private final Matrix4f frustumStorage = new Matrix4f();
	/** True while the light's frustum test runs: Sodium's camera-visibility test answers true (see the class comment). */
	private boolean cameraCullingWaived;

	ShadowEntities() {
	}

	/** Whether shadow entity CPU optimizations run ({@code -Dmcms.shaders.shadowEntityOpt}, default on). */
	public static boolean optimizationEnabled() {
		return !"false".equals(System.getProperty("mcms.shaders.shadowEntityOpt"));
	}

	/** Attaches the set's shadow camera and content switches (set activation). */
	public void attach(ShadowCamera shadowCamera, ShadowPassSequence.Content switches) {
		this.camera = shadowCamera;
		this.content = switches;
		this.entityStates.clear();
		endCameraExtraction();
	}

	/** Detaches at the set's release (off, pack switch, reload, device close); the list is dropped. */
	public void detach() {
		this.camera = null;
		this.content = null;
		this.entityStates.clear();
		endCameraExtraction();
	}

	/** Whether a set's camera is attached (the entity mixin reads nothing else while none is). */
	public boolean attached() {
		return this.camera != null;
	}

	/** The shadow entity states of this frame, in extraction order (read by the submit step). */
	public List<EntityRenderState> entityStates() {
		return this.entityStates;
	}

	/** Whether Sodium's camera-visibility test is waived for the light's frustum test (read by {@code SodiumEngineEntityCullMixin}). */
	public boolean cameraCullingWaived() {
		return this.cameraCullingWaived;
	}

	/**
	 * The effective entity and block-entity shadow culling radius in blocks for the active set, or {@code -1.0} when no
	 * camera is attached or shadow entity optimization is disabled.
	 */
	public double effectiveEntityCullRadius() {
		ShadowCamera shadow = this.camera;
		return shadow != null && optimizationEnabled() ? shadow.effectiveEntityCullRadius() : -1.0;
	}

	/** Starts capturing camera-extracted {@link EntityRenderState}s at the head of {@code LevelExtractor.extractVisibleEntities}. */
	public void beginCameraExtraction() {
		this.cameraStates.clear();
		this.capturingCameraStates = optimizationEnabled() && this.camera != null
			&& this.content != null && this.content.entityList();
	}

	/** Whether camera-extracted {@link EntityRenderState}s should be recorded for reuse by {@link #extract}. */
	public boolean capturingCameraStates() {
		return this.capturingCameraStates;
	}

	/** Records one camera-extracted {@link EntityRenderState} for reuse in this frame's shadow extraction. */
	public void recordCameraState(Entity entity, EntityRenderState state) {
		if (this.capturingCameraStates) {
			this.cameraStates.put(entity, state);
		}
	}

	/** Ends camera-state capture and clears every retained entity and render-state reference. */
	public void endCameraExtraction() {
		this.capturingCameraStates = false;
		this.cameraStates.clear();
	}

	/**
	 * The second extraction. Called at the tail of {@code LevelExtractor.extractVisibleEntities}: {@code camera} is the
	 * same camera, {@code deltaTracker} the same tracker, and the level's entities are read in the game's order.
	 *
	 * <p>The per-entity reset of a new entity ({@code tickCount == 0}: {@code xOld}/{@code yOld}/{@code zOld} equal the
	 * position) is the camera loop's write, repeated with the same values: idempotent, so an entity the camera loop
	 * already reset is not changed, and an entity only the shadow sees is reset the same way.
	 */
	public void extract(Minecraft mc, EntityRenderDispatcher dispatcher, Camera camera, DeltaTracker deltaTracker,
			ClientLevel level) {
		ShadowCamera shadow = this.camera;
		ShadowPassSequence.Content switches = this.content;
		this.entityStates.clear();
		try {
			if (shadow == null || switches == null || !switches.entityList()) {
				return;
			}
			boolean opt = optimizationEnabled();
			double camX = camera.position().x;
			double camY = camera.position().y;
			double camZ = camera.position().z;
			this.lightMatrix.set(shadow.viewProjection());
			Frustum frustum = new Frustum(this.lightMatrix, this.frustumStorage);
			frustum.prepare(camX, camY, camZ);
			double terrainCull = shadow.cullRadius();
			double entityCull = opt ? shadow.effectiveEntityCullRadius() : terrainCull;
			ShadowTerrain terrain = ShadowTerrain.get();
			boolean checkCasters = shouldCheckCasters(opt, terrain.castersActive(), camera);
			boolean checkOcclusion = opt && terrain.occlusionActive();
			Entity cameraEntity = camera.entity();
			LocalPlayer player = mc.player;
			boolean entitiesOn = switches.entities();
			boolean playerOn = switches.player();
			for (Entity entity : level.entitiesForRendering()) {
				boolean isLocalPlayer = entity instanceof LocalPlayer;
				if (isLocalPlayer && entity != cameraEntity) {
					continue;
				}
				boolean carries = player != null && entity.hasIndirectPassenger(player);
				// With the entities switch off only the player and its vehicle can be kept: the others skip the frustum test.
				if (!ShadowEntitySelection.mayKeep(entitiesOn, isLocalPlayer, carries)) {
					continue;
				}
				boolean isPlayerOrVehicle = isLocalPlayer || carries;
				double activeCull = ShadowEntitySelection.activeCullRadius(isLocalPlayer, carries, terrainCull, entityCull);
				double keepDistSq;
				AABB box = null;
				if (opt) {
					boolean exemptCulling = !isPlayerOrVehicle && skipExtraCulling(entity);
					if (activeCull == 0.0) {
						continue;
					}
					if (activeCull > 0.0) {
						double limitSq = activeCull * activeCull;
						double dx = entity.getX() - camX;
						double dy = entity.getY() - camY;
						double dz = entity.getZ() - camZ;
						double centerDistSq = dx * dx + dy * dy + dz * dz;
						if (centerDistSq > limitSq) {
							box = keptFarEntityBounds(entity, exemptCulling, activeCull, centerDistSq, camX, camY, camZ);
							if (box == null) {
								continue;
							}
							keepDistSq = ShadowEntitySelection.aabbDistanceSquared(
								box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ, camX, camY, camZ);
						} else {
							keepDistSq = centerDistSq;
						}
					} else {
						keepDistSq = 0.0;
					}
					if (!isPlayerOrVehicle && !exemptCulling && (checkCasters || checkOcclusion)) {
						if (box == null) {
							box = entityBounds(entity);
						}
						if (checkCasters && !terrain.mayShadeEntity(
								box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ, camX, camY, camZ)) {
							continue;
						}
						if (checkOcclusion && !terrain.isEntityAreaLit(
								box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ)) {
							continue;
						}
					}
				} else {
					keepDistSq = activeCull >= 0.0 ? dispatcher.distanceToSqr(entity) : 0.0;
				}
				float partialTick = deltaTracker.getGameTimeDeltaPartialTick(!level.tickRateManager().isEntityFrozen(entity));
				this.cameraCullingWaived = true;
				boolean inFrustum;
				try {
					inFrustum = dispatcher.shouldRender(entity, frustum, camX, camY, camZ, partialTick);
				} finally {
					this.cameraCullingWaived = false;
				}
				if (!ShadowEntitySelection.keep(inFrustum, carries, entity == cameraEntity, isLocalPlayer,
						keepDistSq, entitiesOn, playerOn, activeCull)) {
					continue;
				}
				if (opt) {
					EntityRenderState reused = this.cameraStates.get(entity);
					if (reused != null) {
						this.entityStates.add(reused);
						continue;
					}
				}
				if (entity.tickCount == 0) {
					entity.xOld = entity.getX();
					entity.yOld = entity.getY();
					entity.zOld = entity.getZ();
				}
				this.entityStates.add(dispatcher.extractEntity(entity, partialTick));
			}
		} finally {
			endCameraExtraction();
		}
	}

	/**
	 * Whether the shadow entity caster cull runs for this extraction: disabled on debug captured-frustum frames so
	 * frozen-frustum inspection matches the captured view.
	 */
	static boolean shouldCheckCasters(boolean opt, boolean castersActive, Camera camera) {
		return opt && castersActive && camera.getCapturedFrustum() == null;
	}

	/**
	 * Whether the entity may be rejected by the fast {@link #FAR_CENTER_PADDING} center-distance shortcut without
	 * reading its bounding box. Exempt entities and all {@link Display} entities (even with
	 * {@code affectedByCulling() == true}, because their custom culling box can exceed 16 blocks) always evaluate
	 * {@link #entityBounds(Entity)} against {@code activeCull}.
	 */
	static boolean allowFarCenterReject(Entity entity, boolean exemptCulling) {
		return !exemptCulling && !(entity instanceof Display);
	}

	/**
	 * Tests whether an entity whose center is outside {@code activeCull} survives distance culling via its bounding
	 * box. Returns {@code null} when rejected, or the entity's {@link #entityBounds(Entity)} when kept so the caller
	 * can reuse it for caster/occlusion checks without a second lookup.
	 */
	static @Nullable AABB keptFarEntityBounds(Entity entity, boolean exemptCulling, double activeCull,
			double centerDistSq, double camX, double camY, double camZ) {
		if (allowFarCenterReject(entity, exemptCulling)) {
			double farLimit = activeCull + FAR_CENTER_PADDING;
			if (centerDistSq > farLimit * farLimit) {
				return null;
			}
		}
		AABB box = entityBounds(entity);
		double aabbDistSq = ShadowEntitySelection.aabbDistanceSquared(
			box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ, camX, camY, camZ);
		return ShadowEntitySelection.withinDistance(centerDistSq, aabbDistSq, activeCull) ? box : null;
	}

	/**
	 * Entities whose renderer disables frustum culling or extends beyond {@code getBoundingBox() + 2.0} (beams,
	 * leashes, custom minecart display blocks, Illusioner clones, HappyGhast tentacles, Shulker peek/teleport span)
	 * skip the extra caster/occlusion pre-culls and fast far-center reject so they stay conservative.
	 */
	static boolean skipExtraCulling(Entity entity) {
		if (entity instanceof EnderDragon || entity instanceof LightningBolt || entity instanceof FishingHook
			|| entity instanceof Illusioner || entity instanceof HappyGhast || entity instanceof Shulker) {
			return true;
		}
		if (entity instanceof EndCrystal crystal && crystal.getBeamTarget() != null) {
			return true;
		}
		if (entity instanceof Guardian guardian && guardian.hasActiveAttackTarget()) {
			return true;
		}
		if (entity instanceof AbstractMinecart minecart && !minecart.getDisplayBlockState().isAir()) {
			return true;
		}
		if (entity instanceof Display display && !display.affectedByCulling()) {
			return true;
		}
		return entity instanceof Leashable leashable && leashable.mayBeLeashed();
	}

	/** Zero-allocation bounding box for ordinary entities; uses {@link Display}'s custom culling box when present. */
	private static AABB entityBounds(Entity entity) {
		if (entity instanceof Display display) {
			return display.getInterpolatedBoundingBox(1.0f);
		}
		return entity.getBoundingBox();
	}
}
