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
						// 1 stands for Off on the slider; 3x and 4x only appear on GPUs that support them (RTX 50).
						.addOption(b.createIntegerOption(id("frame_gen"))
								.setName(Component.literal("Frame Generation"))
								.setTooltip(Component.literal("DLSS Frame Generation: shows 2x, 3x or 4x the rendered frames. Smoother, adds a little click latency. 3x and 4x need an RTX 50 series GPU. Key bind in Controls (default F7)."))
								.setRangeProvider(s -> new net.caffeinemc.mods.sodium.api.config.option.Range(1, Math.max(2, FrameGen.maxMultiplier()), 1))
								.setValueFormatter(v -> Component.literal(v == 1 ? "Off" : v + "x"))
								.setEnabledProvider(s -> FrameGen.available())
								.setDefaultValue(2)
								.setBinding(v -> {
									Config.frameGen = v > 1;
									if (v > 1) Config.multiplier = v;
								}, () -> Config.frameGen ? Config.multiplier : 1)
								.setStorageHandler(Config::save))
						.addOption(b.createBooleanOption(id("force_fsr"))
								.setName(Component.literal("FSR Instead of DLSS"))
								.setTooltip(Component.literal("Use AMD FSR 3.1 frame generation instead of DLSS, even on cards that run DLSS. FSR is 2x only. Takes effect after restarting Minecraft."))
								.setDefaultValue(false)
								.setBinding(v -> Config.forceFsr = v, () -> Config.forceFsr)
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
