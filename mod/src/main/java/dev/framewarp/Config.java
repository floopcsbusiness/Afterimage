package dev.framewarp;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/** Settings in config/framewarp.properties, shared with Setup's latewarpDir. Written whenever one changes. */
public final class Config {
	/** Frame generation choice. DLSS and FSR each need their backend running; the bridge loads one at startup. */
	public enum FgMode { OFF, DLSS, FSR }

	public static boolean warp = true, overlay = true, itemCursor = true, lowLatency = true;
	public static int renderScale = 100, upscaleSharpness = 50;  // percent of the window the world renders at (100 = off)
	public static FgMode fgMode = FgMode.DLSS, fgLast = FgMode.DLSS;  // fgLast: what the hotkey turns back on
	public static int multiplier = 2;  // frame generation: 2x, 3x or 4x
	public static int overscan = 10;  // percent wider render behind the warp, 0 to 50

	private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("framewarp.properties");

	static {
		load();
	}

	private Config() {}

	private static void load() {
		Properties p = read();
		warp = Boolean.parseBoolean(p.getProperty("frameWarp", "true"));
		// Older files had frameGen=true/false and frameGenBackend=auto/fsr.
		FgMode legacy = !Boolean.parseBoolean(p.getProperty("frameGen", "true")) ? FgMode.OFF
				: "fsr".equalsIgnoreCase(p.getProperty("frameGenBackend", "auto").trim()) ? FgMode.FSR : FgMode.DLSS;
		fgMode = mode(p.getProperty("frameGenMode"), legacy);
		fgLast = mode(p.getProperty("frameGenLast"), fgMode == FgMode.OFF ? FgMode.DLSS : fgMode);
		if (fgLast == FgMode.OFF) fgLast = FgMode.DLSS;
		overlay = Boolean.parseBoolean(p.getProperty("overlay", "true"));
		itemCursor = Boolean.parseBoolean(p.getProperty("itemCursor", "true"));
		lowLatency = Boolean.parseBoolean(p.getProperty("lowLatency", "true"));
		renderScale = percent(p.getProperty("renderScale"));
		try {
			upscaleSharpness = Math.clamp(Integer.parseInt(p.getProperty("upscaleSharpness", "50").trim()), 0, 100);
		} catch (NumberFormatException e) {
			upscaleSharpness = 50;
		}
		if (net.fabricmc.loader.api.FabricLoader.getInstance().isDevelopmentEnvironment()) RenderScale.selfCheck();
		try {
			overscan = Math.clamp(Integer.parseInt(p.getProperty("overscan", "10")), 0, 50);
		} catch (NumberFormatException e) {
			overscan = 10;
		}
		try {
			multiplier = Math.clamp(Integer.parseInt(p.getProperty("frameGenMultiplier", "2")), 2, 4);
		} catch (NumberFormatException e) {
			multiplier = 2;
		}
	}

	public static void save() {
		Properties p = read();  // keeps latewarpDir and anything else in the file
		p.setProperty("frameWarp", Boolean.toString(warp));
		p.remove("frameGen");
		p.remove("frameGenBackend");
		p.setProperty("frameGenMode", fgMode.name().toLowerCase());
		p.setProperty("frameGenLast", fgLast.name().toLowerCase());
		p.setProperty("overlay", Boolean.toString(overlay));
		p.setProperty("itemCursor", Boolean.toString(itemCursor));
		p.setProperty("lowLatency", Boolean.toString(lowLatency));
		p.setProperty("renderScale", Integer.toString(renderScale));
		p.setProperty("upscaleSharpness", Integer.toString(upscaleSharpness));
		p.setProperty("overscan", Integer.toString(overscan));
		p.setProperty("frameGenMultiplier", Integer.toString(multiplier));
		try (Writer w = Files.newBufferedWriter(FILE)) {
			p.store(w, "Frame Warp settings");
		} catch (IOException e) {
			FrameWarp.LOG.warn("could not save {}", FILE, e);
		}
	}

	/** A Render Scale percent from the file; anything not offered in the settings loads as 100 (off). */
	static int percent(String s) {
		try {
			int v = Integer.parseInt(s == null ? "" : s.trim());
			for (int ok : RenderScale.PERCENTS) if (ok == v) return v;
		} catch (NumberFormatException ignored) {
		}
		return 100;
	}

	private static FgMode mode(String s, FgMode fallback) {
		if (s == null) return fallback;
		try {
			return FgMode.valueOf(s.trim().toUpperCase());
		} catch (IllegalArgumentException e) {
			return fallback;
		}
	}

	/** Sets the mode and remembers the last non-off one for the hotkey. */
	public static void setFgMode(FgMode m) {
		fgMode = m;
		if (m != FgMode.OFF) fgLast = m;
	}

	/** The backend to load at startup: FSR only when that is what the player picked (or would turn back on). */
	static boolean startWithFsr() {
		return (fgMode == FgMode.OFF ? fgLast : fgMode) == FgMode.FSR;
	}

	private static Properties read() {
		Properties p = new Properties();
		if (Files.exists(FILE)) {
			try (Reader r = Files.newBufferedReader(FILE)) {
				p.load(r);
			} catch (IOException e) {
				FrameWarp.LOG.warn("could not read {}", FILE, e);
			}
		}
		return p;
	}
}
