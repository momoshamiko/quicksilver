// Quicksilver: original code (ADR 0006), Apache-2.0.
package dev.mcms.metal.mixin;

import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.mcms.shaders.runtime.terrain.SectionGraphVersion;
import dev.mcms.shaders.runtime.terrain.ShadowOcclusion;
import dev.mcms.shaders.runtime.terrain.ShadowSectionGraphVersion;

/**
 * The section graph's version (ADR 0011 Revision 2 and 3, rule 5): a counter the shadow occlusion cache compares across
 * frames, counted only inside the grid the last kept build registered ({@link SectionGraphVersion}).
 * Sodium's {@code RenderSectionManager} is the only class that queues a section into {@code SectionStorage} or stores a
 * build result on a {@code RenderSection}, through exactly four methods, so incrementing at the head of each covers every
 * path that can change what the light's sweep would answer.
 *
 * <p>Javap 2026-11-30, identical on {@code 0.9.3-beta.1}, {@code 0.9.3-beta.5} and {@code 0.9.3}:
 * <ul>
 * <li>{@code onSectionAdded(int, int, int)V} and {@code onSectionRemoved(int, int, int)V}: a section enters or leaves the
 * storage, so the graph changed.</li>
 * <li>{@code updateSectionInfo(RenderSection, BuiltSectionInfo)I}: the build result is stored (or cleared). It increments
 * only when {@link ShadowOcclusion#sectionVisibilityChanged} says the visibility encoding or the section's emptiness changed,
 * so a rebuild that only changes mesh data leaves the cache intact.</li>
 * <li>{@code destroy()V}: the manager goes away with its storage.</li>
 * </ul>
 *
 * <p>Applied only on ADR 0007's allow-list ({@code SodiumEngine*} names, the plugin's gate), and audited by
 * {@code MixinAuditTest} against all three releases: the handlers take every target argument and a {@code CallbackInfo}
 * (or a {@code CallbackInfoReturnable} for the one target that returns a value).
 */
@Mixin(RenderSectionManager.class)
abstract class SodiumEngineSectionGraphVersionMixin implements ShadowSectionGraphVersion {

	/** The in-box and out-of-box counters and the registered box (ADR 0011 Revision 3). */
	@Unique
	private final SectionGraphVersion mcmsMetal$version = new SectionGraphVersion();

	@Override
	public int mcmsMetal$graphVersion() {
		return this.mcmsMetal$version.inBoxCount();
	}

	@Override
	public int mcmsMetal$registerBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
		return this.mcmsMetal$version.registerBox(minX, minY, minZ, maxX, maxY, maxZ);
	}

	@Override
	public int mcmsMetal$outOfBoxIncrements() {
		return this.mcmsMetal$version.outOfBoxCount();
	}

	@Inject(method = "onSectionAdded", at = @At("HEAD"))
	private void mcmsMetal$sectionAdded(int x, int y, int z, CallbackInfo ci) {
		this.mcmsMetal$version.mutation(x, y, z);
	}

	@Inject(method = "onSectionRemoved", at = @At("HEAD"))
	private void mcmsMetal$sectionRemoved(int x, int y, int z, CallbackInfo ci) {
		this.mcmsMetal$version.mutation(x, y, z);
	}

	@Inject(method = "destroy", at = @At("HEAD"))
	private void mcmsMetal$destroyed(CallbackInfo ci) {
		this.mcmsMetal$version.destroyed();
	}

	@Inject(method = "updateSectionInfo", at = @At("HEAD"))
	private void mcmsMetal$sectionInfoUpdated(RenderSection section, BuiltSectionInfo info,
			CallbackInfoReturnable<Integer> cir) {
		if (ShadowOcclusion.sectionVisibilityChanged(section, info)) {
			this.mcmsMetal$version.mutation(section.getChunkX(), section.getChunkY(), section.getChunkZ());
		}
	}
}
