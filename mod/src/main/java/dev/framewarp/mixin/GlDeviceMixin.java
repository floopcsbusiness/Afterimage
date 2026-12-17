package dev.framewarp.mixin;

import dev.framewarp.LatencyMeter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// GlDevice is package-private, so it is named by string.
@Mixin(targets = "com.mojang.blaze3d.opengl.GlDevice")
abstract class GlDeviceMixin {
	@Inject(method = "presentFrame", at = @At("HEAD"))
	private void framewarp$beforeSwap(CallbackInfo ci) {
		LatencyMeter.onPresent();
	}
}
