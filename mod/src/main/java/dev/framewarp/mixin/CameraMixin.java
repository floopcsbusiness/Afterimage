package dev.framewarp.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import dev.framewarp.Overscan;
import net.minecraft.client.Camera;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Camera.class)
abstract class CameraMixin {
	// Culling and the world projection both follow this, so the wider view is drawn and not culled.
	@ModifyReturnValue(method = "calculateFov", at = @At("RETURN"))
	private float framewarp$overscan(float fov) {
		return Overscan.widenWorldFov(fov, ((Camera) (Object) this).yRot(), ((Camera) (Object) this).xRot());
	}

	@ModifyReturnValue(method = "calculateHudFov", at = @At("RETURN"))
	private float framewarp$overscanHand(float fov) {
		return Overscan.widenHandFov(fov);
	}
}
