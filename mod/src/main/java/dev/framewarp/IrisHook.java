package dev.framewarp;

import com.mojang.renderpearl.backend.opengl.GlTexture;
import net.fabricmc.loader.api.FabricLoader;

import java.lang.reflect.Field;

/**
 * The one piece of Iris internals the warp needs: the depth copies Iris keeps every frame (the pack's depthtex1 and
 * depthtex2), used to find the hand. Reflection instead of a mixin so the mod still loads without Iris.
 * Tested against Iris 1.11.4+26.1; any Iris change here just turns the hand mask off (logged once).
 */
final class IrisHook {
	private static final boolean IRIS = FabricLoader.getInstance().isModLoaded("iris");
	private static Field renderTargets;
	private static boolean failed;

	private IrisHook() {}

	/**
	 * GL ids of {depth before translucents (has the solid hand), depth before the hand}, or null when no shader pack is
	 * active (or Iris changed). Iris's order each frame: copy no-hand depth, draw solid hand, copy no-translucent depth,
	 * draw water/glass. So the two copies differ only where the solid hand is. (Comparing against the final depth would
	 * also mark water and glass, which then do not warp.) Translucent held items are not masked.
	 */
	static int[] handMaskDepthTextures() {
		if (!IRIS || failed) return null;
		try {
			Object pipeline = net.irisshaders.iris.Iris.getPipelineManager().getPipelineNullable();
			if (!(pipeline instanceof net.irisshaders.iris.pipeline.IrisRenderingPipeline)) return null;  // vanilla pipeline: no pack
			if (renderTargets == null) {
				renderTargets = net.irisshaders.iris.pipeline.IrisRenderingPipeline.class.getDeclaredField("renderTargets");
				renderTargets.setAccessible(true);
			}
			var targets = (net.irisshaders.iris.targets.RenderTargets) renderTargets.get(pipeline);
			return new int[]{((GlTexture) targets.getDepthTextureNoTranslucents()).glId(), ((GlTexture) targets.getDepthTextureNoHand()).glId()};
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			failed = true;
			FrameWarp.LOG.error("Iris hand mask unavailable, the hand will warp with shaders on", e);
			return null;
		}
	}
}
