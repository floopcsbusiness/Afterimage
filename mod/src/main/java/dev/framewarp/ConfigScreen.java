package dev.framewarp;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/** Frame Warp and Frame Generation settings, opened from Mod Menu. Changes apply when you are back in the world. */
public final class ConfigScreen extends Screen {
	private final Screen parent;

	public ConfigScreen(Screen parent) {
		super(Component.literal("Frame Warp"));
		this.parent = parent;
	}

	@Override
	protected void init() {
		int x = width / 2 - 155, y = height / 6 + 24;
		addRenderableWidget(CycleButton.onOffBuilder(Config.warp)
				.withTooltip(v -> Tooltip.create(Component.literal("Reprojects each frame to your newest mouse movement right before it is shown. Lowers turning latency. Key bind in Controls (default F8).")))
				.create(x, y, 310, 20, Component.literal("Frame Warp"), (b, v) -> set(() -> Config.warp = v)));

		// Off / DLSS / FSR, then the multiplier slider, which only DLSS uses.
		addRenderableWidget(CycleButton.<Config.FgMode>builder(v -> Component.literal(FrameGen.modeName(v)), Config.fgMode)
				.withValues(Config.FgMode.values())
				.withTooltip(v -> Tooltip.create(Component.literal(modeTooltip(v))))
				.create(x, y + 24, 310, 20, Component.literal("Frame Generation"), (b, v) -> {
					set(() -> Config.setFgMode(v));
					rebuildWidgets();  // the slider below greys out or comes back
				}));
		addRenderableWidget(new MultiplierSlider(x, y + 48, 310, 20));
		addRenderableWidget(CycleButton.onOffBuilder(Config.overlay)
				.withTooltip(v -> Tooltip.create(Component.literal("Frame rate and input latency in the top right corner. Key bind in Controls (default F9).")))
				.create(x, y + 72, 310, 20, Component.literal("Latency Overlay"), (b, v) -> set(() -> Config.overlay = v)));

		addRenderableWidget(CycleButton.onOffBuilder(Config.itemCursor)
				.withTooltip(v -> Tooltip.create(Component.literal("The item you carry in an inventory becomes your mouse cursor, so it follows the mouse without lag at any frame rate.")))
				.create(x, y + 96, 310, 20, Component.literal("Item Cursor"), (b, v) -> set(() -> Config.itemCursor = v)));

		addRenderableWidget(CycleButton.onOffBuilder(Config.lowLatency)
				.withTooltip(v -> Tooltip.create(Component.literal(LOW_LATENCY_TIP)))
				.create(x, y + 144, 310, 20, Component.literal("Low Latency"), (b, v) -> set(() -> Config.lowLatency = v)));

		addRenderableWidget(CycleButton.<Integer>builder(v -> Component.literal(v == 0 ? "Off" : v + "%"), Config.overscan)
				.withValues(0, 5, 10, 15, 20, 25, 30, 40, 50)
				.withTooltip(v -> Tooltip.create(Component.literal("Most extra view rendered on fast turns, so Frame Warp has real pixels at the screen edges. Scales with turn speed: none when still, so the image stays sharp. Higher: cleaner edges on the fastest flicks, softer during them.")))
				.create(x, y + 120, 310, 20, Component.literal("Max Edge Overscan"), (b, v) -> set(() -> Config.overscan = v)));

		addRenderableWidget(CycleButton.<Integer>builder(v -> Component.literal(v == 100 ? "Off" : v + "%"), Config.renderScale)
				.withValues(java.util.Arrays.stream(RenderScale.PERCENTS).boxed().toList())
				.withTooltip(v -> Tooltip.create(Component.literal(RENDER_SCALE_TIP)))
				.create(x, y + 168, 310, 20, Component.literal("Render Scale"), (b, v) -> {
					set(() -> Config.renderScale = v);  // RenderScale.frameStart picks it up next frame
					rebuildWidgets();
				}));
		addRenderableWidget(new SharpnessSlider(x, y + 192, 310, 20));

		addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> onClose()).bounds(width / 2 - 100, height - 27, 200, 20).build());
	}

	static final String RENDER_SCALE_TIP = "Renders the world at a lower resolution and upscales it with AMD FSR 1. More fps, softer image; the hand is upscaled too. HUD stays sharp.";
	static final String SHARPNESS_TIP = "How much FSR 1 sharpens the upscaled image. Higher looks crisper but can make small bright details shimmer.";

	/** 0-100; greyed out when Render Scale is off. */
	private final class SharpnessSlider extends net.minecraft.client.gui.components.AbstractSliderButton {
		SharpnessSlider(int x, int y, int w, int h) {
			super(x, y, w, h, Component.empty(), Config.upscaleSharpness / 100.0);
			active = RenderScale.on();
			setTooltip(Tooltip.create(Component.literal(active ? SHARPNESS_TIP : "Only used when Render Scale is on.")));
			updateMessage();
		}

		@Override
		protected void updateMessage() {
			setMessage(Component.literal("Upscale Sharpness: " + Math.round(value * 100)));
		}

		@Override
		protected void applyValue() {
			set(() -> Config.upscaleSharpness = (int) Math.round(value * 100));
		}
	}

	static final String LOW_LATENCY_TIP = "Stops frames from queuing up before they are shown, so your input reaches the screen sooner. "
			+ "Uses NVIDIA Reflex on NVIDIA (also with FSR) and AMD Anti-Lag 2 on AMD. Other GPUs get Afterimage's cap of 1 queued frame, which is always on. "
			+ "Can cost a few fps when your GPU is maxed out. The overlay shows which one is running.";

	static String modeTooltip(Config.FgMode v) {
		String base = switch (v) {
			case OFF -> "No frame generation. Toggle key in Controls (default F7).";
			case DLSS -> "NVIDIA DLSS Frame Generation: the best quality. Needs an RTX 40 or newer, and THE FINALS' files.";
			case FSR -> "AMD FSR 3.1 frame generation: runs on any GPU, 2x only. A bit more smearing than DLSS.";
		};
		String why = FrameGen.blockedReason(v);
		return why == null ? base : base + " Right now: " + why + ".";
	}

	static String multiplierTooltip() {
		return switch (Config.fgMode) {
			case OFF -> "Frame generation is off.";
			case FSR -> "AMD FSR 3.1 generates one frame for each rendered frame, so it is always 2x. 3x and 4x are DLSS Multi Frame Generation (RTX 50).";
			case DLSS -> {
				int max = FrameGen.maxMultiplier();
				yield "Frames shown per rendered frame." + (Config.multiplier > max ? " Your GPU supports up to " + max + "x (3x and 4x need an RTX 50), so it runs at " + max + "x." : "");
			}
		};
	}

	/** 2x / 3x / 4x. Only DLSS uses it; greyed out (with the reason as tooltip) otherwise. */
	private final class MultiplierSlider extends net.minecraft.client.gui.components.AbstractSliderButton {
		MultiplierSlider(int x, int y, int w, int h) {
			super(x, y, w, h, Component.empty(), (Config.multiplier - 2) / 2.0);
			active = Config.fgMode == Config.FgMode.DLSS;
			setTooltip(Tooltip.create(Component.literal(multiplierTooltip())));
			updateMessage();
		}

		private int multiplier() {
			return 2 + (int) Math.round(value * 2);
		}

		@Override
		protected void updateMessage() {
			setMessage(Component.literal("Frame Gen Multiplier: " + (Config.fgMode == Config.FgMode.FSR ? 2 : multiplier()) + "x"));
		}

		@Override
		protected void applyValue() {
			value = (multiplier() - 2) / 2.0;  // snap to 2x / 3x / 4x
			set(() -> Config.multiplier = multiplier());
			setTooltip(Tooltip.create(Component.literal(multiplierTooltip())));
		}
	}

	private static void set(Runnable change) {
		change.run();
		Config.save();
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float a) {
		super.extractRenderState(graphics, mouseX, mouseY, a);
		graphics.centeredText(font, title, width / 2, 15, 0xFFFFFFFF);
	}

	@Override
	public void onClose() {
		minecraft.gui.setScreen(parent);
	}
}
