package dev.framewarp;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** FFM calls into fwbridge.dll. See bridge/src/fwbridge.h for the contract. */
final class Bridge {
	/** Handles and sizes from fw_resize (FwShared). */
	record Shared(long color, long depth, long output, long colorSize, long depthSize, long outputSize, long fence, long mask, long maskSize) {}

	private final MethodHandle init, resize, begin, latch, timeouts, status, presentInit, presentResize, present;
	private final MemorySegment presentOut = Arena.global().allocate(16);
	private final MemorySegment mats = Arena.global().allocate(JAVA_FLOAT, 64);
	private final MemorySegment shared = Arena.global().allocate(72);

	Bridge(Path dll) {
		SymbolLookup lib = SymbolLookup.libraryLookup(dll, Arena.global());
		Linker l = Linker.nativeLinker();
		init = l.downcallHandle(lib.findOrThrow("fw_init"), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
		resize = l.downcallHandle(lib.findOrThrow("fw_resize"), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
		begin = l.downcallHandle(lib.findOrThrow("fw_warp_begin"), FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, ADDRESS, ADDRESS));
		latch = l.downcallHandle(lib.findOrThrow("fw_warp_latch"), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
		timeouts = l.downcallHandle(lib.findOrThrow("fw_latch_timeouts"), FunctionDescriptor.of(JAVA_LONG));
		status = l.downcallHandle(lib.findOrThrow("fw_status"), FunctionDescriptor.of(ADDRESS));
		presentInit = l.downcallHandle(lib.findOrThrow("fw_present_init"), FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS));
		presentResize = l.downcallHandle(lib.findOrThrow("fw_present_resize"), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS));
		present = l.downcallHandle(lib.findOrThrow("fw_present"), FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT));
	}

	String status() {
		try {
			return ((MemorySegment) status.invokeExact()).reinterpret(1024).getString(0);
		} catch (Throwable t) {
			return t.toString();
		}
	}

	void init(Path latewarpDir, Path logDir, byte[] luid) {
		try (Arena a = Arena.ofConfined()) {
			int r = (int) init.invokeExact(wide(a, latewarpDir), wide(a, logDir), a.allocateFrom(java.lang.foreign.ValueLayout.JAVA_BYTE, luid));
			if (r != 0) throw new IllegalStateException("fw_init: " + status());
		} catch (RuntimeException e) {
			throw e;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	Shared resize(int w, int h) {
		try {
			if ((int) resize.invokeExact(w, h, shared) != 0) throw new IllegalStateException("fw_resize: " + status());
		} catch (RuntimeException e) {
			throw e;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
		return new Shared(shared.get(JAVA_LONG, 0), shared.get(JAVA_LONG, 8), shared.get(JAVA_LONG, 16),
				shared.get(JAVA_LONG, 24), shared.get(JAVA_LONG, 32), shared.get(JAVA_LONG, 40), shared.get(JAVA_LONG, 48),
				shared.get(JAVA_LONG, 56), shared.get(JAVA_LONG, 64));
	}

	/** Queues the warp; the GPU runs it once latch() gives it a camera. Matrices in JOML layout. False if it failed. */
	boolean begin(long waitValue, long signalValue, float[] renderedView, float[] renderedProj) {
		MemorySegment.copy(renderedView, 0, mats, JAVA_FLOAT, 0, 16);
		MemorySegment.copy(renderedProj, 0, mats, JAVA_FLOAT, 64, 16);
		try {
			return (int) begin.invokeExact(waitValue, signalValue, mats, mats.asSlice(64)) == 0;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	/** Target camera for the queued warp. False if nothing was waiting (none queued, or the watchdog released it). */
	boolean latch(float[] targetView, float[] targetProj) {
		MemorySegment.copy(targetView, 0, mats, JAVA_FLOAT, 128, 16);
		MemorySegment.copy(targetProj, 0, mats, JAVA_FLOAT, 192, 16);
		try {
			return (int) latch.invokeExact(mats.asSlice(128), mats.asSlice(192)) == 1;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	/** Warps the bridge's 50 ms watchdog had to release unwarped. */
	long timeouts() {
		try {
			return (long) timeouts.invokeExact();
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	/** Swap chain on the window (hwnd == 0: resize the existing one). Returns {texture handle, size}. */
	long[] presentTexture(long hwnd, int w, int h) {
		try {
			int r = hwnd != 0 ? (int) presentInit.invokeExact(hwnd, w, h, presentOut, presentOut.asSlice(8))
					: (int) presentResize.invokeExact(w, h, presentOut, presentOut.asSlice(8));
			if (r != 0) throw new IllegalStateException("present setup: " + status());
		} catch (RuntimeException e) {
			throw e;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
		return new long[]{presentOut.get(JAVA_LONG, 0), presentOut.get(JAVA_LONG, 8)};
	}

	boolean present(long waitValue, long signalValue, int syncInterval) {
		try {
			return (int) present.invokeExact(waitValue, signalValue, syncInterval) == 0;
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	private static MemorySegment wide(Arena a, Path p) {
		return a.allocateFrom(p.toAbsolutePath().toString(), StandardCharsets.UTF_16LE);
	}
}
