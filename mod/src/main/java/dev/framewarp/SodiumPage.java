package dev.framewarp;

import net.caffeinemc.mods.sodium.api.config.ConfigEntryPoint;
import net.caffeinemc.mods.sodium.api.config.structure.ConfigBuilder;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/** Afterimage's page in Sodium's Video Settings sidebar. Same settings as ConfigScreen (Mod Menu). */
public final class SodiumPage implements ConfigEntryPoint {
	@Override
	public void registerConfigLate(ConfigBuilder b) {
		b.registerOwnModOptions().setName("Afterimage").addPage(b.createOptionPage()
				.setName(Component.literal("Settings"))
				.addOptionGroup(b.createOptionGroup()
						.addOption(b.createBooleanOption(id("frame_warp"))
								.setName(Component.literal("Frame Warp"))
								.setTooltip(Component.literal("Reprojects each frame to your newest mouse movement right before it is shown. Lowers turning latency. Key bind in Controls (default F8)."))
								.setDefaultValue(true)
								.setBinding(v -> Config.warp = v, () -> Config.warp)
								.setStorageHandler(Config::save))
						.addOption(b.createEnumOption(id("frame_gen_mode"), Config.FgMode.class)
								.setName(Component.literal("Frame Generation"))
								.setTooltip(v -> Component.literal(ConfigScreen.modeTooltip(v)))
								.setElementNameProvider(v -> Component.literal(FrameGen.modeName(v)))
								.setDefaultValue(Config.FgMode.DLSS)
								.setBinding(Config::setFgMode, () -> Config.fgMode)
								.setStorageHandler(Config::save))
						// Only DLSS has 3x and 4x; greyed out for Off and FSR, the tooltip says why.
						.addOption(b.createIntegerOption(id("frame_gen_multiplier"))
								.setName(Component.literal("Frame Gen Multiplier"))
								.setTooltip(v -> Component.literal(ConfigScreen.multiplierTooltip()))
								.setRange(2, 4, 1)
								.setValueFormatter(v -> Component.literal(v + "x"))
								.setEnabledProvider(st -> st.readEnumOption(id("frame_gen_mode"), Config.FgMode.class) == Config.FgMode.DLSS, id("frame_gen_mode"))
								.setDefaultValue(2)
								.setBinding(v -> Config.multiplier = v, () -> Config.multiplier)
								.setStorageHandler(Config::save)))
				.addOptionGroup(b.createOptionGroup()
						.addOption(b.createIntegerOption(id("overscan"))
								.setName(Component.literal("Max Edge Overscan"))
								.setTooltip(Component.literal("Most extra view rendered on fast turns, so Frame Warp has real pixels at the screen edges. Scales with turn speed: none when still, so the image stays sharp. Higher: cleaner edges on the fastest flicks, softer during them."))
								.setRange(0, 50, 5)
								.setValueFormatter(v -> Component.literal(v == 0 ? "Off" : v + "%"))
								.setDefaultValue(10)
								.setBinding(v -> Config.overscan = v, () -> Config.overscan)
								.setStorageHandler(Config::save))
						// Index into RenderScale.PERCENTS: the steps are not evenly spaced.
						.addOption(b.createIntegerOption(id("render_scale"))
								.setName(Component.literal("Render Scale"))
								.setTooltip(Component.literal(ConfigScreen.RENDER_SCALE_TIP))
								.setRange(0, RenderScale.PERCENTS.length - 1, 1)
								.setValueFormatter(v -> Component.literal(RenderScale.PERCENTS[v] == 100 ? "Off" : RenderScale.PERCENTS[v] + "%"))
								.setDefaultValue(0)
								.setBinding(v -> Config.renderScale = RenderScale.PERCENTS[v], () -> java.util.Arrays.stream(RenderScale.PERCENTS).boxed().toList().indexOf(Config.renderScale))
								.setStorageHandler(Config::save))
						.addOption(b.createIntegerOption(id("upscale_sharpness"))
								.setName(Component.literal("Upscale Sharpness"))
								.setTooltip(Component.literal(ConfigScreen.SHARPNESS_TIP))
								.setRange(0, 100, 5)
								.setValueFormatter(v -> Component.literal(String.valueOf(v)))
								.setEnabledProvider(st -> st.readIntOption(id("render_scale")) != 0, id("render_scale"))
								.setDefaultValue(50)
								.setBinding(v -> Config.upscaleSharpness = v, () -> Config.upscaleSharpness)
								.setStorageHandler(Config::save))
						.addOption(b.createBooleanOption(id("low_latency"))
								.setName(Component.literal("Low Latency"))
								.setTooltip(Component.literal(ConfigScreen.LOW_LATENCY_TIP))
								.setDefaultValue(true)
								.setBinding(v -> Config.lowLatency = v, () -> Config.lowLatency)
								.setStorageHandler(Config::save))
						.addOption(b.createBooleanOption(id("item_cursor"))
								.setName(Component.literal("Item Cursor"))
								.setTooltip(Component.literal("The item you carry in an inventory becomes your mouse cursor, so it follows the mouse without lag at any frame rate."))
								.setDefaultValue(true)
								.setBinding(v -> Config.itemCursor = v, () -> Config.itemCursor)
								.setStorageHandler(Config::save))
						.addOption(b.createBooleanOption(id("overlay"))
								.setName(Component.literal("Latency Overlay"))
								.setTooltip(Component.literal("Frame rate and input latency in the top right corner. Key bind in Controls (default F9)."))
								.setDefaultValue(true)
								.setBinding(v -> Config.overlay = v, () -> Config.overlay)
								.setStorageHandler(Config::save))));
	}

	private static Identifier id(String path) {
		return Identifier.fromNamespaceAndPath("framewarp", path);
	}
}
