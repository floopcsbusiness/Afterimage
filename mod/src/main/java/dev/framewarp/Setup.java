package dev.framewarp;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Finds the two DLLs the warp needs. NVIDIA's file is only ever read from the user's own THE FINALS install. */
final class Setup {
	/** nvngx_latewarp.dll 310.7.0 from THE FINALS, the build this mod was tested with. */
	private static final String TESTED_SHA256 = "4cd075c1602458f731480db39c8c84965fb15c36e77c5ecc3304a6c199a893d2";
	private static final String FINALS_SUBDIR = "steamapps/common/THE FINALS/Engine/Plugins/Runtime/Nvidia/StreamlineCore/Binaries/ThirdParty/Win64";

	private Setup() {}

	/** fwbridge.dll: -Dframewarp.bridge in dev, else unpacked from the jar to .minecraft/framewarp/. */
	static Path bridgeDll() throws IOException {
		String prop = System.getProperty("framewarp.bridge");
		if (prop != null) return Path.of(prop);
		Path dir = FabricLoader.getInstance().getGameDir().resolve("framewarp");
		// AMD's FSR DLLs (redistributable) go next to the bridge, which loads them from its own folder.
		for (String name : new String[]{"fwbridge.dll", "amd_fidelityfx_loader_dx12.dll", "amd_fidelityfx_framegeneration_dx12.dll"}) {
			try (InputStream in = Setup.class.getResourceAsStream("/natives/" + name)) {
				if (in == null) throw new IOException(name + " is missing from the mod jar");
				byte[] bytes = in.readAllBytes();
				Path f = dir.resolve(name);
				// A second game instance may have it loaded (locked); an identical copy is fine to reuse.
				if (!Files.isRegularFile(f) || !java.util.Arrays.equals(Files.readAllBytes(f), bytes)) {
					Files.createDirectories(dir);
					Files.write(f, bytes);
				}
			}
		}
		return dir.resolve("fwbridge.dll");
	}

	/** Folder with nvngx_latewarp.dll: -Dframewarp.latewarpDir, then config/framewarp.properties, then Steam libraries. */
	static Path latewarpDir() throws IOException {
		String prop = System.getProperty("framewarp.latewarpDir");
		if (prop != null) return checked(Path.of(prop));

		Path cfgFile = FabricLoader.getInstance().getConfigDir().resolve("framewarp.properties");
		Properties cfg = new Properties();
		if (Files.isRegularFile(cfgFile)) {
			try (Reader r = Files.newBufferedReader(cfgFile)) {
				cfg.load(r);
			}
		} else {
			try (Writer w = Files.newBufferedWriter(cfgFile)) {
				w.write("""
						# Folder that contains nvngx_latewarp.dll from your own THE FINALS install (Steam app 2073850).
						# Leave empty to search your Steam libraries. Example:
						# latewarpDir=D:/SteamLibrary/steamapps/common/THE FINALS/Engine/Plugins/Runtime/Nvidia/StreamlineCore/Binaries/ThirdParty/Win64
						latewarpDir=
						""");
			}
		}
		String configured = cfg.getProperty("latewarpDir", "").trim();
		if (!configured.isEmpty()) return checked(Path.of(configured));

		for (Path lib : steamLibraries()) {
			Path dir = lib.resolve(FINALS_SUBDIR);
			if (Files.isRegularFile(dir.resolve("nvngx_latewarp.dll"))) return checked(dir);
		}
		throw new IOException("nvngx_latewarp.dll not found. Install THE FINALS on Steam, or set latewarpDir in config/framewarp.properties");
	}

	private static Path checked(Path dir) throws IOException {
		Path dll = dir.resolve("nvngx_latewarp.dll");
		if (!Files.isRegularFile(dll)) throw new IOException("nvngx_latewarp.dll not found in " + dir);
		try {
			String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(dll)));
			if (!sha.equals(TESTED_SHA256))
				FrameWarp.LOG.warn("nvngx_latewarp.dll in {} is not the tested 310.7.0 build (SHA-256 {}). It will probably work; if the warp looks wrong, this is why.", dir, sha);
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
		return dir;
	}

	// shortcut: only the default Steam install folder is used to find libraryfolders.vdf; a Steam installed elsewhere
	// needs latewarpDir in the config. Read the SteamPath registry value if that comes up.
	private static List<Path> steamLibraries() {
		List<Path> libs = new ArrayList<>();
		Path steam = Path.of("C:/Program Files (x86)/Steam");
		libs.add(steam);
		try {
			String vdf = Files.readString(steam.resolve("steamapps/libraryfolders.vdf"));
			Matcher m = Pattern.compile("\"path\"\\s+\"([^\"]+)\"").matcher(vdf);
			while (m.find()) libs.add(Path.of(m.group(1).replace("\\\\", "\\")));
		} catch (IOException | RuntimeException ignored) {
			// no Steam there: the config file is the way
		}
		return libs;
	}
}
