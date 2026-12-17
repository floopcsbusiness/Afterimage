package dev.framewarp.mixin;

import dev.framewarp.ItemCursor;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.world.item.ItemStack;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(AbstractContainerScreen.class)
abstract class AbstractContainerScreenMixin {
	@Shadow private ItemStack draggingItem;

	// The carried item: drawn as the mouse cursor instead, once it is one.
	@Inject(method = "extractFloatingItem", at = @At("HEAD"), cancellable = true)
	private void framewarp$itemCursor(GuiGraphicsExtractor graphics, ItemStack carried, int x, int y, @Nullable String itemCount, CallbackInfo ci) {
		if (ItemCursor.onFloatingItem(carried, x, y, draggingItem.isEmpty() ? 8 : 16, itemCount)) ci.cancel();
	}
}
