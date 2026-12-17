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
	public static boolean warp = true, frameGen = true, overlay = true;
	public static int multiplier = 2;  // frame generation: 2x, 3x or 4x

	private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("framewarp.properties");

	static {
		load();
	}

	private Config() {}

	private static void load() {
		Properties p = read();
		warp = Boolean.parseBoolean(p.getProperty("frameWarp", "true"));
		frameGen = Boolean.parseBoolean(p.getProperty("frameGen", "true"));
		overlay = Boolean.parseBoolean(p.getProperty("overlay", "true"));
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
		p.setProperty("overlay", Boolean.toString(overlay));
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
