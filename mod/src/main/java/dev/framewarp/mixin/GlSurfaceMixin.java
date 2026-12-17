package dev.framewarp.mixin;

import dev.framewarp.LatencyMeter;
import dev.framewarp.Present;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "com.mojang.renderpearl.backend.opengl.GlSurface")
abstract class GlSurfaceMixin {
	@Unique private boolean framewarp$presented;

	@Inject(method = "blitFromTexture", at = @At("HEAD"), cancellable = true)
	private void framewarp$beforeBlit(CallbackInfo ci) {
		LatencyMeter.onPresent();
		framewarp$presented = Present.onPresentFrame();
		if (framewarp$presented) ci.cancel();  // shown through D3D12 instead of the GL backbuffer
	}

	@Inject(method = "present", at = @At("HEAD"), cancellable = true)
	private void framewarp$skipSwap(CallbackInfo ci) {
		if (framewarp$presented) ci.cancel();
	}
}
