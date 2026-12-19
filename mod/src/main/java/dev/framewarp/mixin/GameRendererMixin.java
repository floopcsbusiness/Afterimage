package dev.framewarp.mixin;

import dev.framewarp.RenderScale;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;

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
			target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"), index = 0)
	private Matrix4f framewarp$captureProjection(Matrix4f projection) {
		FrameWarp.captureProjection(projection);
		return projection;
	}

	// World finished, hand and HUD not drawn yet.
	@Inject(method = "render3dHud", at = @At(value = "INVOKE_STRING",
			target = "Lnet/minecraft/util/profiling/ProfilerFiller;popPush(Ljava/lang/String;)V", args = "ldc=hand"))
	private void framewarp$warp(CallbackInfo ci, @Local(argsOnly = true) CameraRenderState cameraState) {
		FrameWarp.onWorldDone(cameraState);
	}

	@Inject(method = "render", at = @At("HEAD"))
	private void framewarp$frameStart(CallbackInfo ci) {
		RenderScale.frameStart();
	}

	// Render Scale: upscale the world into the full-size target and draw the GUI there. Before the depth clear, so
	// the GUI gets the full-size target's depth cleared.
	@Inject(method = "render", at = @At(value = "INVOKE",
			target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;clearDepthTexture(Lcom/mojang/renderpearl/api/textures/GpuTexture;D)V"))
	private void framewarp$beforeGuiDepthClear(CallbackInfo ci) {
		RenderScale.beforeGui();
	}

	// render() resizes the main target whenever it differs from the window; with Render Scale it is meant to differ.
	// Only the comparison reads (ordinal 0); the resize call's own reads (ordinal 1) stay full size for the hooks below.
	@ModifyExpressionValue(method = "render", at = @At(value = "FIELD", ordinal = 0,
			target = "Lnet/minecraft/client/renderer/state/WindowRenderState;width:I"))
	private int framewarp$expectedWidth(int width) {
		return RenderScale.expectedMainSize(width);
	}

	@ModifyExpressionValue(method = "render", at = @At(value = "FIELD", ordinal = 0,
			target = "Lnet/minecraft/client/renderer/state/WindowRenderState;height:I"))
	private int framewarp$expectedHeight(int height) {
		return RenderScale.expectedMainSize(height);
	}

	// Window resize: the world targets get the scaled size, the display target the full size.
	@ModifyVariable(method = "resize", at = @At("HEAD"), argsOnly = true, ordinal = 0)
	private int framewarp$scaledWidth(int width) {
		return RenderScale.onResizeWidth(width);
	}

	@ModifyVariable(method = "resize", at = @At("HEAD"), argsOnly = true, ordinal = 1)
	private int framewarp$scaledHeight(int height) {
		return RenderScale.onResizeHeight(height);
	}

	// Frame finished (world and hand), HUD not drawn yet: the HUD-less image frame generation wants.
	@Inject(method = "render", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/gui/render/GuiRenderer;render()V"))
	private void framewarp$beforeGui(CallbackInfo ci) {
		FrameGen.onBeforeGui();
	}

	@Inject(method = "render", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
			target = "Lnet/minecraft/client/gui/render/GuiRenderer;render()V"))
	private void framewarp$afterGui(CallbackInfo ci) {
		ItemCursor.afterGui();
	}
}
