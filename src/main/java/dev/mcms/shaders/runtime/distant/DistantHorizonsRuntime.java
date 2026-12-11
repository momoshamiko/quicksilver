// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.distant;

import net.fabricmc.loader.api.FabricLoader;
import org.jspecify.annotations.Nullable;

/**
 * Whether Distant Horizons 3.3.4, 3.4.0 or 3.4.1 runs and draws its terrain in this session (plan.md E7, "Decisions" item 8): the mod is
 * loaded at a version the engine is written for, and its "render LODs" option is on. The pack's macros
 * ({@code DISTANT_HORIZONS}, {@code DH_BLOCK_*}) follow this, so a pack sees the define exactly when DH draws.
 *
 * <p>DH's classes are touched only after the mod is confirmed loaded: the config entry lives in a nested class that
 * is loaded on first use, so the engine runs without DH and {@code McmsMetalMixinPlugin} can call the pure version
 * helpers before game, Sodium, renderpearl or DH classes load.
 */
public final class DistantHorizonsRuntime {

	/** The mod id and the Distant Horizons versions the engine's DH code is written for (3.3.4, 3.4.0 and 3.4.1). */
	public static final String MOD_ID = "distanthorizons";
	public static final String VERSION_334 = "3.3.4";
	public static final String VERSION_340 = "3.4.0";
	public static final String VERSION_341 = "3.4.1";

	/** Terrain vertex strides in bytes for the supported Distant Horizons releases (16 in 3.3.4, 24 in 3.4.0 and 3.4.1). */
	public static final int STRIDE_334 = 16;
	public static final int STRIDE_340 = 24;

	private DistantHorizonsRuntime() {
	}

	/** Strips any build metadata after {@code +} (for example {@code 3.4.1+mc26.3} -> {@code 3.4.1}). */
	private static @Nullable String baseVersion(@Nullable String version) {
		if (version == null) {
			return null;
		}
		int plus = version.indexOf('+');
		return plus >= 0 ? version.substring(0, plus) : version;
	}

	/** Whether {@code version} names Distant Horizons 3.3.4 (ignoring any {@code +...} build suffix). */
	public static boolean is334(@Nullable String version) {
		return VERSION_334.equals(baseVersion(version));
	}

	/** Whether {@code version} names Distant Horizons 3.4.0 (ignoring any {@code +...} build suffix). */
	public static boolean is340(@Nullable String version) {
		return VERSION_340.equals(baseVersion(version));
	}

	/** Whether {@code version} names Distant Horizons 3.4.1 (ignoring any {@code +...} build suffix). */
	public static boolean is341(@Nullable String version) {
		return VERSION_341.equals(baseVersion(version));
	}

	/** Whether {@code version} names a supported Distant Horizons 3.4.x release (3.4.0 or 3.4.1). */
	public static boolean is34(@Nullable String version) {
		return is340(version) || is341(version);
	}

	/** Whether {@code version} is one of the Distant Horizons versions the shader engine supports (3.3.4, 3.4.0 or 3.4.1). */
	public static boolean supportedVersion(@Nullable String version) {
		return is334(version) || is34(version);
	}

	/** Terrain vertex stride in bytes for {@code version}: 24 for DH 3.4.0 and 3.4.1, 16 otherwise. */
	public static int vertexStrideFor(@Nullable String version) {
		return is34(version) ? STRIDE_340 : STRIDE_334;
	}

	/** Installed Distant Horizons version string, or null when DH is absent or Fabric is not booted. */
	static @Nullable String installedVersion() {
		try {
			FabricLoader loader = FabricLoader.getInstance();
			if (loader == null) {
				return null;
			}
			return loader.getModContainer(MOD_ID)
				.map(mod -> mod.getMetadata().getVersion().getFriendlyString()).orElse(null);
		} catch (RuntimeException notBooted) {
			return null;
		}
	}

	/** Terrain vertex stride for the installed Distant Horizons release (24 for DH 3.4.0 and 3.4.1, 16 otherwise). */
	public static int activeVertexStride() {
		return vertexStrideFor(installedVersion());
	}

	/** Whether DH 3.3.4, 3.4.0 or 3.4.1 is loaded and its rendering is enabled. False without DH. */
	public static boolean active() {
		return supportedVersion(installedVersion()) && Settings.renderingEnabled();
	}

	/** DH's config, read only once DH is known to be loaded. */
	private static final class Settings {
		private Settings() {
		}

		static boolean renderingEnabled() {
			return Boolean.TRUE.equals(com.seibel.distanthorizons.core.config.Config.Client.quickEnableRendering.get());
		}
	}
}
