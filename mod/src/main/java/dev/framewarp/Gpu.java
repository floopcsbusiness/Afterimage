package dev.framewarp;

/**
 * Frame generation backends. DLSS-G needs NVIDIA RTX 40+ and Streamline; otherwise the bridge uses AMD FSR 3.1,
 * which runs on any D3D12 GPU. shortcut: the bridge still needs Frame Warp (NVIDIA RTX 20+) to start, so AMD and
 * older cards can't reach FSR yet; make Frame Warp optional to open it up.
 */
enum Gpu {
	DLSS, FSR, OTHER;

	private static final int NVIDIA = 0x10DE, AMD1 = 0x1002, AMD2 = 0x1022, INTEL = 0x8086;

	static boolean isNvidia(int vendorId) {
		return vendorId == NVIDIA;
	}

	static boolean isAmdOrIntel(int vendorId) {
		return vendorId == AMD1 || vendorId == AMD2 || vendorId == INTEL;
	}

	/** The backend the bridge actually brought up (Bridge.fgBackend: 0 none, 1 DLSS-G, 2 FSR 3.1). */
	static Gpu fromBackend(int backend) {
		return backend == 1 ? DLSS : backend == 2 ? FSR : OTHER;
	}

	String label() {
		return this == DLSS ? "DLSS" : this == FSR ? "FSR" : "";
	}

	/** Why Frame Generation shows unavailable, for the settings screen's tooltip. */
	static String unavailableReason(int vendorId) {
		if (isAmdOrIntel(vendorId)) return "Unavailable: FSR 3.1 frame generation did not start. See the log.";
		if (isNvidia(vendorId)) return "Unavailable: needs THE FINALS' Streamline files and the D3D12 present path. See the log.";
		return "Unavailable: GPU not detected yet. See the log.";
	}
}
