package dev.framewarp;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/** Top-right readout: fps and input latency with the warp on and off. F9 hides it. */
public final class Overlay {
	private Overlay() {}

	public static void draw(GuiGraphicsExtractor g) {
		Minecraft mc = Minecraft.getInstance();
		if (!Config.overlay || mc.gui.hud.isHidden()) return;
		Font font = mc.font;
		double on = LatencyMeter.latOn, off = LatencyMeter.latOff;
		String[] lines = {
				String.format("Frame Warp %s  %.0f fps", FrameWarp.enabled() ? "ON" : FrameWarp.unavailable() ? "N/A" : "OFF", LatencyMeter.fps),
				FrameGen.on() ? String.format("Frame Gen %s %dx  %.0f fps shown%s", FrameGen.backend(), Math.min(Config.multiplier, FrameGen.maxMultiplier()), FrameGen.shownFps, FrameGen.status > 0 ? String.format("  status 0x%X", FrameGen.status) : "")
						: Config.fgMode == Config.FgMode.OFF ? "Frame Gen OFF" : "Frame Gen: " + java.util.Objects.requireNonNullElse(FrameGen.blockedReason(Config.fgMode), "paused in menus"),
				"Low latency: " + FrameGen.latencyName(),
				RenderScale.on() && RenderScale.displayTarget() != null ? String.format("Render %dx%d -> %dx%d (%d%%)",
						RenderScale.scaled(RenderScale.displayTarget().width), RenderScale.scaled(RenderScale.displayTarget().height),
						RenderScale.displayTarget().width, RenderScale.displayTarget().height, Config.renderScale) : "Render Scale OFF",
				"Input latency (F8 to compare)",
				String.format("  warp on:  %s", ms(on, LatencyMeter.worstOn)),
				String.format("  warp off: %s", ms(off, LatencyMeter.worstOff)),
				Double.isNaN(on) || Double.isNaN(off) ? "  toggle F8 to fill both" : String.format("  saved: %.1f ms (%.0f%%)", off - on, 100 * (off - on) / off),
		};
		int w = 0;
		for (String l : lines) w = Math.max(w, font.width(l));
		int x = g.guiWidth() - w - 6, y = 4, h = lines.length * 10 + 4;
		g.fill(x - 3, y - 2, x + w + 3, y + h - 2, 0x90000000);
		for (String l : lines) {
			g.text(font, l, x, y, 0xFFFFFFFF, false);
			y += 10;
		}
	}

	private static String ms(double avg, double worst) {
		return Double.isNaN(avg) ? "--" : String.format("%.1f ms (worst %.1f)", avg, worst);
	}
}
