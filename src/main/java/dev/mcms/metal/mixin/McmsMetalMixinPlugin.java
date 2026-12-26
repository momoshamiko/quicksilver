// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.mixin;

import dev.mcms.metal.MetalSupport;
import dev.mcms.shaders.runtime.distant.DistantHorizonsRuntime;
import java.util.List;
import java.util.Set;

import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.jspecify.annotations.Nullable;

/**
 * Applies Quicksilver's mixins only when Metal can run here ({@link MetalSupport#blocker()} is null and
 * {@link MetalSupport#metalEnabled()} is true), so Quicksilver stays completely inert beside Iris, on unsupported platforms,
 * or when Metal is turned off. Sodium and Distant Horizons mixins are further gated on the target mod being loaded and on
 * the checked releases where internal fields/methods are hooked.
 *
 * <p>Mixin calls this plugin while it prepares the configs, before the game's classes load. So the plugin touches no game,
 * Sodium or renderpearl class: it asks Fabric, {@link MetalSupport}, and the ADR 0007 gate only. The engine's terrain
 * registration runs later, from {@code SodiumEngineStartMixin} (E4-B review item 1).
 */
public final class McmsMetalMixinPlugin implements IMixinConfigPlugin {
	/** Whether the "release not on the allow-list" ERROR was printed (once per game, not once per mixin). */
	private static boolean sodiumReleaseErrorPrinted;
	/** Whether the "mixins skipped because Metal is off/blocked" line was printed once. */
	private static boolean metalOffPrinted;
	/** Cached once per mixin-config prepare so quicksilver.properties is read at most once. */
	private @Nullable Boolean metalAvailable;

	@Override
	public void onLoad(String mixinPackage) {
	}

	@Override
	public String getRefMapperConfig() {
		return null;
	}

	@Override
	public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
		String simpleName = mixinClassName.substring(mixinClassName.lastIndexOf('.') + 1);
		if (this.metalAvailable == null) {
			this.metalAvailable = MetalSupport.blocker() == null && MetalSupport.metalEnabledForMixins();
		}
		if (!this.metalAvailable) {
			if (!metalOffPrinted) {
				metalOffPrinted = true;
				System.out.println("[mcms-metal] Metal is off or unavailable; skipping all Quicksilver mixins");
			}
			return false;
		}
		String sodium = dev.mcms.shaders.runtime.terrain.SodiumAdapter.release();
		boolean sodiumLoaded = FabricLoader.getInstance().isModLoaded("sodium");
		String dhVersion = FabricLoader.getInstance().getModContainer(DistantHorizonsRuntime.MOD_ID)
			.map(mod -> mod.getMetadata().getVersion().getFriendlyString()).orElse(null);
		boolean apply = mixinApplies(simpleName, sodium, dhVersion, sodiumLoaded, dhVersion != null, true);
		if (simpleName.startsWith("SodiumEngine") && sodium != null
				&& !dev.mcms.shaders.runtime.terrain.SodiumAdapter.allowedRelease(sodium) && !sodiumReleaseErrorPrinted) {
			sodiumReleaseErrorPrinted = true;
			System.out.println("[mcms-metal] [ERROR] Sodium " + sodium + " is not on the engine's allow-list "
				+ "(ADR 0007), the engine's Sodium mixins stay off; the game runs without the shader engine");
		}
		if (simpleName.startsWith("DistantHorizons") && !"DistantHorizonsRenderApiMixin".equals(simpleName)
				&& dhVersion != null && !apply && !DistantHorizonsRuntime.supportedVersion(dhVersion)) {
			System.out.println("[mcms-metal] Distant Horizons " + dhVersion + " is not 3.4.0, 3.4.1 or 3.5.0, the versions "
				+ simpleName + " is written for");
		}
		System.out.println("[mcms-metal] " + simpleName + (apply ? " applied" : " off"));
		return apply;
	}

	/**
	 * Pure mixin-application decision for tests and {@link #shouldApplyMixin}.
	 */
	static boolean mixinApplies(String simpleName, @Nullable String sodiumRelease, @Nullable String dhVersion,
			boolean sodiumLoaded, boolean dhLoaded, boolean metalAvailable) {
		if (!metalAvailable) {
			return false;
		}
		if (simpleName.startsWith("Engine") || simpleName.startsWith("SodiumEngine")) {
			return engineMixinApplies(simpleName, sodiumRelease);
		}
		if (simpleName.equals("SodiumBufferArenaAccessor")
				|| simpleName.equals("SodiumSharedArenaMixin")
				|| simpleName.equals("SodiumSingleOwnerArenaMixin")) {
			// Internal BufferArena.textureId leak workaround: the 26.3 builds checked with javap, 0.9.2 and every 0.9.3 prerelease (fixed in 0.9.3).
			return sodiumLoaded && dev.mcms.shaders.runtime.terrain.SodiumAdapter.needsArenaLeakWorkaround(sodiumRelease);
		}
		if (simpleName.startsWith("Sodium")) {
			return sodiumLoaded;
		}
		if (simpleName.equals("DistantHorizonsRenderApiMixin")) {
			// Metal-as-Vulkan API detection applies across DH versions (guarded by require = 0).
			return dhLoaded;
		}
		if (simpleName.equals("DistantHorizons34TerrainRenderMixin") || simpleName.equals("DistantHorizonsDrawOffsetMixin")) {
			// ADR 0019: on 3.5.0 the engine draws the terrain itself and knows each draw's offset.
			return dhLoaded && DistantHorizonsRuntime.is34(dhVersion);
		}
		if (simpleName.equals("DistantHorizons35TerrainRenderMixin")) {
			return dhLoaded && DistantHorizonsRuntime.is350(dhVersion);
		}
		if (simpleName.startsWith("DistantHorizonsHidden")) {
			// ADR 0018: checked against DH 3.4.1 and 3.5.0 (3.4.0's effect classes were not available to check).
			return dhLoaded && (DistantHorizonsRuntime.is341(dhVersion) || DistantHorizonsRuntime.is350(dhVersion));
		}
		if (simpleName.startsWith("DistantHorizons")) {
			return dhLoaded && DistantHorizonsRuntime.supportedVersion(dhVersion);
		}
		return true; // PreferredGraphicsApiMixin
	}

	/**
	 * Whether one of the shader engine's own mixins applies (plan.md E4; ADR 0007 decision 2): every {@code Engine*} hook
	 * (the level, hand, submit and frame hooks), and the {@code SodiumEngine*} ones only on Sodium's allow-list
	 * ({@code sodiumRelease}: the release word with its build part stripped, null without Sodium). Pure: the caller reads
	 * Fabric. Any other name is not the engine's and gets false.
	 *
	 * @param simpleName    the mixin class's simple name
	 * @param sodiumRelease Sodium's release word, or null without Sodium
	 */
	static boolean engineMixinApplies(String simpleName, @Nullable String sodiumRelease) {
		if (!simpleName.startsWith("Engine") && !simpleName.startsWith("SodiumEngine")) {
			return false;
		}
		return !simpleName.startsWith("SodiumEngine")
			|| dev.mcms.shaders.runtime.terrain.SodiumAdapter.allowedRelease(sodiumRelease);
	}

	@Override
	public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
	}

	@Override
	public List<String> getMixins() {
		return null;
	}

	@Override
	public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
	}

	@Override
	public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
	}
}
