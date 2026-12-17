package dev.framewarp.mixin;

import dev.framewarp.ItemCursor;
import net.minecraft.client.gui.render.GuiItemAtlas;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.renderer.state.gui.GuiItemRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GuiRenderer.class)
abstract class GuiRendererMixin {
	// Where in the item atlas each drawn item's icon is; ItemCursor picks out the carried one.
	@Inject(method = "submitBlitFromItemAtlas", at = @At("HEAD"))
	private void framewarp$atlasBlit(GuiItemRenderState itemState, GuiItemAtlas.SlotView slotView, CallbackInfo ci) {
		ItemCursor.onAtlasBlit(itemState.x(), itemState.y(), slotView);
	}
}
