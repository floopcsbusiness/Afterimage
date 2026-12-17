package dev.framewarp.mixin;

import dev.framewarp.FrameGen;
import dev.framewarp.FrameWarp;
import dev.framewarp.LatencyMeter;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class MinecraftMixin {
	// The player has just been turned by this frame's mouse input: the freshest camera there is.
	@Inject(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/MouseHandler;handleAccumulatedMovement()V", shift = At.Shift.AFTER))
	private void framewarp$inputApplied(CallbackInfo ci) {
		FrameWarp.onInputApplied();
		FrameGen.onRenderStart();
	}

	// Minecraft polled input right before runTick: the time the mouse movement of this frame was read.
	@Inject(method = "runTick", at = @At("HEAD"))
	private void framewarp$polled(CallbackInfo ci) {
		LatencyMeter.onPoll();
		FrameGen.onFrameBegin();  // Reflex sleep: after the poll, so the latency overlay still counts it
	}
}
