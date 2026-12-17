package dev.framewarp.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import dev.framewarp.ItemCursor;
import dev.framewarp.FrameGen;
import dev.framewarp.FrameWarp;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
abstract class GameRendererMixin {
	// The world projection, after view bobbing and nausea were applied. The hand uses the Projection overload instead.
	@ModifyArg(method = "renderLevel", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/blaze3d/buffers/GpuBufferSlice;"))
	private Matrix4f framewarp$captureProjection(Matrix4f projection) {
		FrameWarp.captureProjection(projection);
		return projection;
	}

	// World finished, hand and HUD not drawn yet.
	@Inject(method = "renderLevel", at = @At(value = "INVOKE_STRING",
			target = "Lnet/minecraft/util/profiling/ProfilerFiller;popPush(Ljava/lang/String;)V", args = "ldc=hand"))
	private void framewarp$warp(CallbackInfo ci, @Local CameraRenderState cameraState) {
		FrameWarp.onWorldDone(cameraState);
	}

	// Frame finished (world and hand), HUD not drawn yet: the HUD-less image frame generation wants.
	@Inject(method = "render", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/gui/render/GuiRenderer;render(Lcom/mojang/blaze3d/buffers/GpuBufferSlice;)V"))
	private void framewarp$beforeGui(CallbackInfo ci) {
		FrameGen.onBeforeGui();
	}

	@Inject(method = "render", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
			target = "Lnet/minecraft/client/gui/render/GuiRenderer;render(Lcom/mojang/blaze3d/buffers/GpuBufferSlice;)V"))
	private void framewarp$afterGui(CallbackInfo ci) {
		ItemCursor.afterGui();
	}
}
