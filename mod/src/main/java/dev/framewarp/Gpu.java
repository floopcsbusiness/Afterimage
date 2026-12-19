package dev.framewarp;

/**
 * Which frame generation backend the detected GPU can use. DLSS-G needs NVIDIA RTX 40+ (fgMax > 0 once Streamline
 * is up); everything else capable of D3D12 falls back to FSR 3.1 once that backend exists.
 * shortcut: the FSR 3.1 backend isn't built yet, so OTHER currently just means "no frame generation available".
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

	/** vendorId is 0 before the bridge has initialized; dlssAvailable reflects Streamline actually coming up (fgMax > 0). */
	static Gpu pathFor(int vendorId, boolean dlssAvailable) {
		if (isNvidia(vendorId) && dlssAvailable) return DLSS;
		if (isAmdOrIntel(vendorId) || isNvidia(vendorId)) return FSR;  // not built yet: FrameGen.available() still gates on DLSS
		return OTHER;
	}

	/** Why Frame Generation shows unavailable, for the settings screen's tooltip. */
	static String unavailableReason(int vendorId) {
		if (isAmdOrIntel(vendorId)) return "AMD/Intel GPU detected: DLSS needs NVIDIA, and Afterimage has no FSR 3.1 path yet.";
		if (isNvidia(vendorId)) return "Unavailable: needs THE FINALS' Streamline files and the D3D12 present path. See the log.";
		return "Unavailable: GPU not detected yet. See the log.";
	}
}
