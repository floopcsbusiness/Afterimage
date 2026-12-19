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

		// Only what this GPU can do: RTX 40 stops at 2x, 3x and 4x need RTX 50.
		int max = FrameGen.maxMultiplier();
		List<Integer> modes = new ArrayList<>();
		modes.add(0);
		for (int m = 2; m <= Math.max(2, max); m++) modes.add(m);
		int current = Config.frameGen ? Math.min(Config.multiplier, Math.max(2, max)) : 0;
		CycleButton<Integer> fg = addRenderableWidget(CycleButton.<Integer>builder(v -> Component.literal(v == 0 ? "Off" : v + "x"), current)
				.withValues(modes)
				.withTooltip(v -> Tooltip.create(Component.literal("DLSS Frame Generation: shows " + (v == 0 ? "only rendered" : v + "x the")
						+ " frames. Smoother, adds a little click latency. Key bind in Controls (default F7)." + (max < 4 ? " 3x and 4x need an RTX 50 series GPU." : ""))))
				.create(x, y + 24, 310, 20, Component.literal("Frame Generation"), (b, v) -> set(() -> {
					Config.frameGen = v > 0;
					if (v > 0) Config.multiplier = v;
				})));
		fg.active = FrameGen.available();
		if (!fg.active) {
			Bridge rb = FrameWarp.readyBridge();
			fg.setTooltip(Tooltip.create(Component.literal(Gpu.unavailableReason(rb != null ? rb.gpuVendor() : 0))));
		}

		addRenderableWidget(CycleButton.onOffBuilder(Config.overlay)
				.withTooltip(v -> Tooltip.create(Component.literal("Frame rate and input latency in the top right corner. Key bind in Controls (default F9).")))
				.create(x, y + 48, 310, 20, Component.literal("Latency Overlay"), (b, v) -> set(() -> Config.overlay = v)));

		addRenderableWidget(CycleButton.onOffBuilder(Config.itemCursor)
				.withTooltip(v -> Tooltip.create(Component.literal("The item you carry in an inventory becomes your mouse cursor, so it follows the mouse without lag at any frame rate.")))
				.create(x, y + 72, 310, 20, Component.literal("Item Cursor"), (b, v) -> set(() -> Config.itemCursor = v)));

		addRenderableWidget(CycleButton.<Integer>builder(v -> Component.literal(v == 0 ? "Off" : v + "%"), Config.overscan)
				.withValues(0, 5, 10, 15, 20, 25, 30, 40, 50)
				.withTooltip(v -> Tooltip.create(Component.literal("Most extra view rendered on fast turns, so Frame Warp has real pixels at the screen edges. Scales with turn speed: none when still, so the image stays sharp. Higher: cleaner edges on the fastest flicks, softer during them.")))
				.create(x, y + 96, 310, 20, Component.literal("Max Edge Overscan"), (b, v) -> set(() -> Config.overscan = v)));

		addRenderableWidget(CycleButton.onOffBuilder(Config.forceFsr)
				.withTooltip(v -> Tooltip.create(Component.literal("Use AMD FSR 3.1 frame generation instead of DLSS, even on cards that run DLSS. FSR is 2x only. Takes effect after restarting Minecraft.")))
				.create(x, y + 120, 310, 20, Component.literal("FSR Instead of DLSS"), (b, v) -> set(() -> Config.forceFsr = v)));

		addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> onClose()).bounds(width / 2 - 100, height - 27, 200, 20).build());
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
