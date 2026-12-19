package dev.framewarp.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Render Scale swaps the main target between the scaled world target and the full-size display target. */
@Mixin(GameRenderer.class)
public interface GameRendererAccessor {
	@Mutable
	@Accessor("mainRenderTarget")
	void framewarp$setMainRenderTarget(RenderTarget target);
}
