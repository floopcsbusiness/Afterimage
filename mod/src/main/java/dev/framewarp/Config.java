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
	public static boolean warp = true, frameGen = true, overlay = true, itemCursor = true;
	public static int multiplier = 2;  // frame generation: 2x, 3x or 4x
	public static boolean forceFsr = false;  // use FSR 3.1 frame generation even where DLSS-G works (read once at startup)
	public static int overscan = 10;  // percent wider render behind the warp, 0 to 50

	private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("framewarp.properties");

	static {
		load();
	}

	private Config() {}

	private static void load() {
		Properties p = read();
		warp = Boolean.parseBoolean(p.getProperty("frameWarp", "true"));
		frameGen = Boolean.parseBoolean(p.getProperty("frameGen", "true"));
		forceFsr = "fsr".equalsIgnoreCase(p.getProperty("frameGenBackend", "auto").trim());
		overlay = Boolean.parseBoolean(p.getProperty("overlay", "true"));
		itemCursor = Boolean.parseBoolean(p.getProperty("itemCursor", "true"));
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
		p.setProperty("frameGen", Boolean.toString(frameGen));
		p.setProperty("frameGenBackend", forceFsr ? "fsr" : "auto");
		p.setProperty("overlay", Boolean.toString(overlay));
		p.setProperty("itemCursor", Boolean.toString(itemCursor));
		p.setProperty("overscan", Integer.toString(overscan));
		p.setProperty("frameGenMultiplier", Integer.toString(multiplier));
		try (Writer w = Files.newBufferedWriter(FILE)) {
			p.store(w, "Frame Warp settings");
		} catch (IOException e) {
			FrameWarp.LOG.warn("could not save {}", FILE, e);
		}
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
