package dev.framewarp.mixin;

import dev.framewarp.Keys;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Options;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;

/** Adds Afterimage's keys before options.txt is read, so saved rebinds load like vanilla ones. */
@Mixin(Options.class)
abstract class OptionsMixin {
	@Mutable @Shadow @Final public KeyMapping[] keyMappings;

	@Inject(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Options;load()V"))
	private void framewarp$addKeys(CallbackInfo ci) {
		KeyMapping[] all = Arrays.copyOf(keyMappings, keyMappings.length + 3);
		all[all.length - 3] = Keys.FRAME_GEN;
		all[all.length - 2] = Keys.WARP;
		all[all.length - 1] = Keys.OVERLAY;
		keyMappings = all;
	}
}
