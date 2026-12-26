// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.shaders.runtime.distant;

import net.fabricmc.loader.api.FabricLoader;
import org.jspecify.annotations.Nullable;

/**
 * Whether a supported Distant Horizons release (3.3.4, 3.4.0, 3.4.1 or 3.5.0, ADR 0019) runs and draws its terrain in this session
 * (plan.md E7, "Decisions" item 8): the mod is loaded at a version the engine is written for, and its "render LODs"
 * option is on. The pack's macros ({@code DISTANT_HORIZONS}, {@code DH_BLOCK_*}) follow this, so a pack sees the define
 * exactly when DH draws.
 *
 * <p>DH's classes are touched only after the mod is confirmed loaded: the config entry lives in a nested class that
 * is loaded on first use, so the engine runs without DH and {@code McmsMetalMixinPlugin} can call the pure version
 * helpers before game, Sodium, renderpearl or DH classes load.
 */
public final class DistantHorizonsRuntime {

	/** The mod id and the Distant Horizons versions the engine's DH code knows (3.3.4, 3.4.0, 3.4.1 and 3.5.0 on MC 26.3). */
	public static final String MOD_ID = "distanthorizons";
	public static final String VERSION_334 = "3.3.4";
	public static final String VERSION_340 = "3.4.0";
	public static final String VERSION_341 = "3.4.1";
	public static final String VERSION_350 = "3.5.0";

	/** Terrain vertex strides in bytes: 16 in 3.3.4, 24 in 3.4.0 and 3.4.1 and in 3.5.0 with the engine's render definition. */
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

	/** Whether {@code version} names Distant Horizons 3.5.0 (ignoring any {@code +...} build suffix). */
	public static boolean is350(@Nullable String version) {
		return VERSION_350.equals(baseVersion(version));
	}

	/** Whether {@code version} is one of the Distant Horizons versions supported on MC 26.3 (3.3.4, 3.4.0, 3.4.1 or 3.5.0). */
	public static boolean supportedVersion(@Nullable String version) {
		return is334(version) || is34(version) || is350(version);
	}

	/** Bytes of one terrain vertex a pack draws on {@code version}: 24 on 3.4.0, 3.4.1 and 3.5.0, 16 otherwise. */
	public static int vertexStrideFor(@Nullable String version) {
		return is34(version) || is350(version) ? STRIDE_340 : STRIDE_334;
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

	/** {@link #vertexStrideFor} of the installed Distant Horizons release. */
	public static int activeVertexStride() {
		return vertexStrideFor(installedVersion());
	}

	/**
	 * Whether the installed DH builds vertices for a pack only under the engine's own render definition (3.5.0, ADR 0019). Asked every
	 * frame, so the version is read once.
	 */
	public static boolean needsRenderDefinition() {
		return Installed.IS_350;
	}

	/** Whether a supported DH release is loaded and its rendering is enabled. False without DH. */
	public static boolean active() {
		return supportedVersion(installedVersion()) && Settings.renderingEnabled();
	}

	private static final class Installed {
		static final boolean IS_350 = is350(installedVersion());

		private Installed() {
		}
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
