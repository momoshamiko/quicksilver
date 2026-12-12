// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.mcms.shaders.pack.ConstValue;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.animal.happyghast.HappyGhast;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.monster.ElderGuardian;
import net.minecraft.world.entity.monster.Guardian;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.monster.illager.Illusioner;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.entity.vehicle.minecart.Minecart;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for shadow entity CPU optimizations: camera {@link EntityRenderState} identity cache,
 * {@link ShadowEntities#optimizationEnabled()} / {@link ShadowEntities#effectiveEntityCullRadius()}, block-entity
 * distance culling, and empty-pipeline prepare skip.
 */
final class ShadowEntityOptimizationTest {

	@AfterEach
	void cleanup() {
		System.clearProperty("mcms.shaders.shadowEntityOpt");
		ShadowEntities.get().detach();
	}

	@Test
	void identityStateCacheMatchesByIdentityGrowsReusesCapacityAndClearsReferences() {
		ShadowEntities.IdentityStateCache cache = new ShadowEntities.IdentityStateCache(16);
		String keyA = new String("same");
		String keyB = new String("same");
		EntityRenderState stateA = new EntityRenderState();
		EntityRenderState stateB = new EntityRenderState();
		EntityRenderState stateA2 = new EntityRenderState();

		assertNull(cache.get(keyA));
		cache.put(keyA, stateA);
		cache.put(keyB, stateB);
		assertSame(stateA, cache.get(keyA), "lookup matches exact object identity");
		assertSame(stateB, cache.get(keyB), "distinct equal-by-equals objects stay separate");
		assertEquals(2, cache.size());

		// Updating an existing identity replaces its state without growing size.
		cache.put(keyA, stateA2);
		assertSame(stateA2, cache.get(keyA));
		assertEquals(2, cache.size());

		// Growth past initial capacity keeps every entry.
		Object[] keys = new Object[200];
		EntityRenderState[] states = new EntityRenderState[200];
		for (int i = 0; i < keys.length; i++) {
			keys[i] = new Object();
			states[i] = new EntityRenderState();
			cache.put(keys[i], states[i]);
		}
		assertEquals(202, cache.size());
		for (int i = 0; i < keys.length; i++) {
			assertSame(states[i], cache.get(keys[i]), "entry " + i + " survives resize");
		}
		int warmedCapacity = cache.capacity();

		// clear drops every entry and subsequent frame of the same size allocates no new table.
		cache.clear();
		assertEquals(0, cache.size());
		assertNull(cache.get(keyA));
		assertNull(cache.get(keys[0]));
		for (int i = 0; i < keys.length; i++) {
			cache.put(keys[i], states[i]);
		}
		assertEquals(warmedCapacity, cache.capacity(), "warmed table reuses its arrays without reallocating");
		cache.clear();
		assertEquals(0, cache.size());
	}

	@Test
	void shadowEntitiesEffectiveRadiusAndCaptureStateRespectSwitchAndAttachLifecycle() {
		ShadowEntities entities = ShadowEntities.get();
		entities.detach();
		assertTrue(ShadowEntities.optimizationEnabled(), "on by default");
		assertEquals(-1.0, entities.effectiveEntityCullRadius(), 0.0, "detached -> unlimited");
		entities.beginCameraExtraction();
		assertFalse(entities.capturingCameraStates(), "detached -> never captures");

		ShadowCamera cam = new ShadowCamera();
		cam.configure(ShadowCamera.Settings.of(Map.of(
			"shadowDistance", new ConstValue("float", List.of(160.0)),
			"entityShadowDistanceMul", new ConstValue("float", List.of(0.125))), 0f));
		ShadowPassSequence.Content allOn = new ShadowPassSequence.Content(true, true, true, true, true);
		ShadowPassSequence.Content entitiesOff = new ShadowPassSequence.Content(true, true, false, false, false);

		entities.attach(cam, allOn);
		assertEquals(22.0, entities.effectiveEntityCullRadius(), 1e-4, "20 + 2-block fade margin");
		entities.beginCameraExtraction();
		assertTrue(entities.capturingCameraStates());
		entities.endCameraExtraction();
		assertFalse(entities.capturingCameraStates());

		// When neither shadowEntities nor shadowPlayer is enabled, capture stays off.
		entities.attach(cam, entitiesOff);
		entities.beginCameraExtraction();
		assertFalse(entities.capturingCameraStates());

		// Property off disables optimization and returns -1 for effective radius.
		System.setProperty("mcms.shaders.shadowEntityOpt", "false");
		assertFalse(ShadowEntities.optimizationEnabled());
		entities.attach(cam, allOn);
		assertEquals(-1.0, entities.effectiveEntityCullRadius(), 0.0);
		entities.beginCameraExtraction();
		assertFalse(entities.capturingCameraStates());
	}

	@Test
	void blockEntityDistanceCullCoversUnlimitedZeroAndThreshold() {
		// Negative radius disables culling.
		assertTrue(ShadowEntityDispatch.withinBlockDistance(1000.5, 64.5, -1000.5, 0.0, 64.0, 0.0, -1.0));
		// Zero radius disables block-entity shadows even at the camera's exact position.
		assertFalse(ShadowEntityDispatch.withinBlockDistance(0.0, 64.0, 0.0, 0.0, 64.0, 0.0, 0.0));
		// Exact 3-4-12 = 13 block distance: kept at radius 13, dropped at 12.99.
		assertTrue(ShadowEntityDispatch.withinBlockDistance(3.5, 68.5, -11.5, 0.5, 64.5, 0.5, 13.0));
		assertFalse(ShadowEntityDispatch.withinBlockDistance(3.5, 68.5, -11.5, 0.5, 64.5, 0.5, 12.99));
	}

	@Test
	void emptyPipelineSkipsPrepareWhileSubmittedPipelinePreparesOncePerSubmit() {
		AtomicInteger entityPrepares = new AtomicInteger();
		AtomicInteger blockPrepares = new AtomicInteger();
		ShadowEntityDispatch.Pipeline entityPipeline = new ShadowEntityDispatch.Pipeline(null, null, storage -> {
			entityPrepares.incrementAndGet();
			return null;
		});
		ShadowEntityDispatch.Pipeline blockPipeline = new ShadowEntityDispatch.Pipeline(null, null, storage -> {
			blockPrepares.incrementAndGet();
			return null;
		});
		ShadowEntityDispatch dispatch = new ShadowEntityDispatch(null, null, entityPipeline, blockPipeline);
		try {
			// Both empty -> neither prepares.
			dispatch.prepare();
			assertEquals(0, entityPrepares.get());
			assertEquals(0, blockPrepares.get());

			// Only entity pipeline received submits -> block pipeline still skips prepare.
			entityPipeline.markSubmitted();
			dispatch.prepare();
			assertEquals(1, entityPrepares.get());
			assertEquals(0, blockPrepares.get());

			// Next frame with no new submits -> both skip prepare again.
			dispatch.prepare();
			assertEquals(1, entityPrepares.get());
			assertEquals(0, blockPrepares.get());

			// Direct submit into blockPipeline.storage is detected even without markSubmitted().
			blockPipeline.storage.submitShadow(new PoseStack(), 0.5f, List.of());
			assertTrue(ShadowEntityDispatch.hasStorageSubmits(blockPipeline.storage));
			dispatch.prepare();
			assertEquals(1, entityPrepares.get());
			assertEquals(1, blockPrepares.get());
		} finally {
			dispatch.close();
		}
	}

	@Test
	void skipExtraCullingExemptsAllExpandedVanillaEntitiesAndLeashedState() throws Exception {
		ensureBootstrapped();
		// Unconditionally exempt vanilla entities whose renderer disables culling or extends past +2.0 blocks.
		assertTrue(ShadowEntities.skipExtraCulling(allocate(EnderDragon.class)), "EnderDragon");
		assertTrue(ShadowEntities.skipExtraCulling(allocate(LightningBolt.class)), "LightningBolt");
		assertTrue(ShadowEntities.skipExtraCulling(allocate(FishingHook.class)), "FishingHook");
		assertTrue(ShadowEntities.skipExtraCulling(allocate(Illusioner.class)), "Illusioner (+3.0 XZ clones)");
		assertTrue(ShadowEntities.skipExtraCulling(allocate(HappyGhast.class)), "HappyGhast (-bbHeight/2 tentacles)");
		assertTrue(ShadowEntities.skipExtraCulling(allocate(Shulker.class)), "Shulker (peek/teleport span)");

		// EndCrystal: exempt only while healing beam target is present.
		StubEndCrystal crystal = allocate(StubEndCrystal.class);
		crystal.beamTarget = null;
		assertFalse(ShadowEntities.skipExtraCulling(crystal), "EndCrystal without beam");
		crystal.beamTarget = new BlockPos(0, 80, 0);
		assertTrue(ShadowEntities.skipExtraCulling(crystal), "EndCrystal with active beam");

		// Guardian and ElderGuardian: exempt only while attack beam target is active.
		StubGuardian guardian = allocate(StubGuardian.class);
		guardian.attacking = false;
		assertFalse(ShadowEntities.skipExtraCulling(guardian), "Guardian without attack beam");
		guardian.attacking = true;
		assertTrue(ShadowEntities.skipExtraCulling(guardian), "Guardian with active attack beam");

		StubElderGuardian elder = allocate(StubElderGuardian.class);
		elder.attacking = false;
		assertFalse(ShadowEntities.skipExtraCulling(elder), "ElderGuardian without attack beam");
		elder.attacking = true;
		assertTrue(ShadowEntities.skipExtraCulling(elder), "ElderGuardian with active attack beam");

		// AbstractMinecart: exempt when carrying a non-air display block (offset can extend arbitrarily far in Y).
		StubMinecart minecart = allocate(StubMinecart.class);
		minecart.displayBlock = Blocks.AIR.defaultBlockState();
		assertFalse(ShadowEntities.skipExtraCulling(minecart), "Minecart with air display block");
		minecart.displayBlock = Blocks.STONE.defaultBlockState();
		assertTrue(ShadowEntities.skipExtraCulling(minecart), "Minecart with custom display block");

		// Display: exempt from extra culling only when affectedByCulling() is false.
		StubDisplay display = allocate(StubDisplay.class);
		display.culled = false;
		assertTrue(ShadowEntities.skipExtraCulling(display), "Display with affectedByCulling == false");
		display.culled = true;
		assertFalse(ShadowEntities.skipExtraCulling(display), "Display with affectedByCulling == true");

		// Leashable: exempt whenever mayBeLeashed() is true (getLeashData() != null), covering both delayed and resolved
		// holders in a single lookup without invoking isLeashed() or getLeashHolder().
		StubPlainEntity plain = allocate(StubPlainEntity.class);
		assertFalse(ShadowEntities.skipExtraCulling(plain), "ordinary entity");

		StubLeashable leashable = allocate(StubLeashable.class);
		leashable.setLeashData(null);
		leashable.getLeashDataCalls = 0;
		assertFalse(ShadowEntities.skipExtraCulling(leashable), "unleashed Leashable (getLeashData() == null)");
		assertEquals(1, leashable.getLeashDataCalls, "unleashed Leashable checks getLeashData() once");

		Leashable.LeashData delayedLeashData = allocate(Leashable.LeashData.class);
		leashable.setLeashData(delayedLeashData);
		leashable.getLeashDataCalls = 0;
		assertTrue(ShadowEntities.skipExtraCulling(leashable), "Leashable with delayed/unresolved LeashData");
		assertEquals(1, leashable.getLeashDataCalls, "delayed Leashable checks getLeashData() once");

		Leashable.LeashData resolvedLeashData = allocate(Leashable.LeashData.class);
		resolvedLeashData.setLeashHolder(plain);
		leashable.setLeashData(resolvedLeashData);
		leashable.getLeashDataCalls = 0;
		assertTrue(ShadowEntities.skipExtraCulling(leashable), "Leashable with resolved leash holder");
		assertEquals(1, leashable.getLeashDataCalls, "resolved Leashable checks getLeashData() once");
	}

	@Test
	void largeDisplayWithAffectedByCullingBypassesFarCenterPaddingShortcut() throws Exception {
		ensureBootstrapped();
		// Display with affectedByCulling() == true (not exempt from extra culling), center at x = 100 (far past
		// activeCull + 16 = 66), but custom culling box extends to x = 40 (inside activeCull = 50).
		StubDisplay largeDisplay = allocate(StubDisplay.class);
		largeDisplay.culled = true;
		largeDisplay.customBounds = new AABB(40.0, -10.0, -10.0, 160.0, 10.0, 10.0);
		assertFalse(ShadowEntities.skipExtraCulling(largeDisplay));
		assertFalse(ShadowEntities.allowFarCenterReject(largeDisplay, false),
			"Display entities never use the 16-block FAR_CENTER_PADDING shortcut");
		AABB kept = ShadowEntities.keptFarEntityBounds(largeDisplay, false, 50.0, 100.0 * 100.0, 0.0, 0.0, 0.0);
		assertSame(largeDisplay.customBounds, kept,
			"large Display whose interpolated bounds intersect activeCull must be kept");

		// Display with affectedByCulling() == true whose custom culling box lies outside activeCull is still rejected.
		StubDisplay smallFarDisplay = allocate(StubDisplay.class);
		smallFarDisplay.culled = true;
		smallFarDisplay.customBounds = new AABB(99.0, -1.0, -1.0, 101.0, 1.0, 1.0);
		assertNull(ShadowEntities.keptFarEntityBounds(smallFarDisplay, false, 50.0, 100.0 * 100.0, 0.0, 0.0, 0.0),
			"far Display whose bounds also lie outside activeCull is rejected");

		// Ordinary non-exempt entity past activeCull + 16 is rejected by the FAR_CENTER_PADDING fast path.
		StubPlainEntity plain = allocate(StubPlainEntity.class);
		plain.setBoundingBox(new AABB(40.0, -1.0, -1.0, 160.0, 1.0, 1.0));
		assertTrue(ShadowEntities.allowFarCenterReject(plain, false));
		assertNull(ShadowEntities.keptFarEntityBounds(plain, false, 50.0, 100.0 * 100.0, 0.0, 0.0, 0.0));

		// Exempt entity bypasses FAR_CENTER_PADDING and evaluates its bounds against activeCull.
		assertFalse(ShadowEntities.allowFarCenterReject(plain, true));
		assertNotNull(ShadowEntities.keptFarEntityBounds(plain, true, 50.0, 100.0 * 100.0, 0.0, 0.0, 0.0));
	}

	@Test
	void shouldCheckCastersDisablesCasterCullOnCapturedFrustumFrames() {
		Camera normalCamera = new Camera();
		assertNull(normalCamera.getCapturedFrustum());
		Camera capturedCamera = new Camera() {
			private final Frustum captured = new Frustum(new Matrix4f(), new Matrix4f());

			@Override
			public Frustum getCapturedFrustum() {
				return this.captured;
			}
		};
		assertNotNull(capturedCamera.getCapturedFrustum());

		assertTrue(ShadowEntities.shouldCheckCasters(true, true, normalCamera));
		assertFalse(ShadowEntities.shouldCheckCasters(true, true, capturedCamera),
			"debug captured frustum must disable shadow entity caster culling");
		assertFalse(ShadowEntities.shouldCheckCasters(false, true, normalCamera));
		assertFalse(ShadowEntities.shouldCheckCasters(true, false, normalCamera));
	}

	private static boolean bootstrapped;

	private static void ensureBootstrapped() {
		if (!bootstrapped) {
			SharedConstants.tryDetectVersion();
			PrintStream prevOut = System.out;
			PrintStream prevErr = System.err;
			try {
				Bootstrap.bootStrap();
			} finally {
				System.setOut(prevOut);
				System.setErr(prevErr);
			}
			bootstrapped = true;
		}
	}

	@SuppressWarnings("unchecked")
	private static <T> T allocate(Class<T> type) throws Exception {
		Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
		Field f = unsafeClass.getDeclaredField("theUnsafe");
		f.setAccessible(true);
		Object unsafe = f.get(null);
		Method allocateInstance = unsafeClass.getMethod("allocateInstance", Class.class);
		return (T) allocateInstance.invoke(unsafe, type);
	}

	private static final class StubEndCrystal extends EndCrystal {
		@Nullable BlockPos beamTarget;

		private StubEndCrystal() {
			super(null, null);
		}

		@Override
		public @Nullable BlockPos getBeamTarget() {
			return this.beamTarget;
		}
	}

	private static final class StubGuardian extends Guardian {
		boolean attacking;

		private StubGuardian() {
			super(null, null);
		}

		@Override
		public boolean hasActiveAttackTarget() {
			return this.attacking;
		}
	}

	private static final class StubElderGuardian extends ElderGuardian {
		boolean attacking;

		private StubElderGuardian() {
			super(null, null);
		}

		@Override
		public boolean hasActiveAttackTarget() {
			return this.attacking;
		}
	}

	private static final class StubMinecart extends Minecart {
		BlockState displayBlock;

		private StubMinecart() {
			super(null, null);
		}

		@Override
		public BlockState getDisplayBlockState() {
			return this.displayBlock;
		}
	}

	private static final class StubDisplay extends Display.BlockDisplay {
		boolean culled;
		AABB customBounds;

		private StubDisplay() {
			super(null, null);
		}

		@Override
		public boolean affectedByCulling() {
			return this.culled;
		}

		@Override
		public AABB getInterpolatedBoundingBox(float partialTick) {
			return this.customBounds;
		}
	}

	private static class StubPlainEntity extends Entity {
		private StubPlainEntity() {
			super(null, null);
		}

		@Override
		protected void defineSynchedData(SynchedEntityData.Builder builder) {
		}

		@Override
		public boolean hurtServer(ServerLevel level, DamageSource source, float amount) {
			return false;
		}

		@Override
		protected void readAdditionalSaveData(ValueInput input) {
		}

		@Override
		protected void addAdditionalSaveData(ValueOutput output) {
		}
	}

	private static final class StubLeashable extends StubPlainEntity implements Leashable {
		@Nullable LeashData leashData;
		int getLeashDataCalls;

		@Override
		public @Nullable LeashData getLeashData() {
			this.getLeashDataCalls++;
			return this.leashData;
		}

		@Override
		public void setLeashData(@Nullable LeashData data) {
			this.leashData = data;
		}

		@Override
		public boolean isLeashed() {
			throw new AssertionError("skipExtraCulling should call mayBeLeashed(), not isLeashed()");
		}

		@Override
		public @Nullable Entity getLeashHolder() {
			throw new AssertionError("skipExtraCulling should call mayBeLeashed(), not getLeashHolder()");
		}
	}
}
