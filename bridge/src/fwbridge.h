#pragma once
// fwbridge: runs NVIDIA Frame Warp (nvngx_latewarp.dll) in D3D12 on textures an OpenGL app shares with it.
// Plain C ABI so Java can call it through the FFM API (java.lang.foreign).
//
// Matrices: 16 floats in OpenGL / JOML layout (column-major, clip = P * V * world), exactly what
// JOML's Matrix4f.get(float[]) gives. Projection uses GL clip space (z in [-1,1]). Depth texture holds
// GL window depth (0 near .. 1 far). Textures are in GL's bottom-up row order. The bridge converts all of it.
#include <stdint.h>

#ifdef FWBRIDGE_EXPORTS
#define FW_API __declspec(dllexport)
#else
#define FW_API __declspec(dllimport)
#endif

#ifdef __cplusplus
extern "C" {
#endif

// NT handles to import into GL. Owned by the bridge: valid until the next fw_resize or fw_shutdown.
typedef struct FwShared {
    void* color;          // RGBA8. GL: GL_HANDLE_TYPE_D3D12_RESOURCE_EXT, glTexStorageMem2DEXT(GL_RGBA8)
    void* depth;          // R32F, GL window depth copied into it. GL: GL_R32F
    void* output;         // RGBA8, the warped image. GL: GL_RGBA8
    uint64_t colorSize, depthSize, outputSize;  // bytes, for glImportMemoryWin32HandleEXT
    void* fence;          // GL: glImportSemaphoreWin32HandleEXT(GL_HANDLE_TYPE_D3D12_FENCE_EXT)
    void* mask;           // R8, non-zero = leave this pixel unwarped (first-person hand). GL: GL_R8
    uint64_t maskSize;
} FwShared;

// latewarpDir: folder holding nvngx_latewarp.dll. logDir: writable folder for logs.
// glLuid: the 8 bytes of GL_DEVICE_LUID_EXT, so the bridge uses the same GPU as GL. Returns 0 on success.
FW_API int fw_init(const wchar_t* latewarpDir, const wchar_t* logDir, const uint8_t glLuid[8]);
// (Re)creates the shared textures. Wait for GL to finish with the old ones first. Returns 0 on success.
FW_API int fw_resize(uint32_t width, uint32_t height, FwShared* out);
// Queues the warp of one frame. GL signals the fence with waitValue after writing color, depth and mask. On the GPU
// the bridge waits for that AND for fw_warp_latch, then warps from the rendered camera to the latched one into output
// and signals signalValue. GL waits for signalValue before reading output. Returns right away. Returns 0 on success.
FW_API int fw_warp_begin(uint64_t waitValue, uint64_t signalValue, const float renderedView[16], const float renderedProj[16]);
// Gives the queued warp its target camera (as late as possible, e.g. the next frame's camera) and lets it run.
// If it is not called within 50 ms, or before the next fw_warp_begin / fw_resize, the warp runs without moving
// the image. Returns 1 if it latched, 0 if nothing was waiting.
FW_API int fw_warp_latch(const float targetView[16], const float targetProj[16]);
// How many warps the 50 ms watchdog had to release unwarped.
FW_API uint64_t fw_latch_timeouts(void);
// Presenting through D3D12 instead of GL. Creates a swap chain on the game window and a shared RGBA8 texture
// (top-down rows) that GL blits its finished frame into; texHandle/texSize are for glImportMemoryWin32HandleEXT.
FW_API int fw_present_init(void* hwnd, uint32_t width, uint32_t height, void** texHandle, uint64_t* texSize);
// After the window size changed: resizes the swap chain and replaces the texture (the old handle is closed).
FW_API int fw_present_resize(uint32_t width, uint32_t height, void** texHandle, uint64_t* texSize);
// GL signals waitValue after writing the texture; the bridge copies it to the back buffer, signals signalValue
// (GL must wait for it before writing the texture again) and presents. syncInterval 0 = no vsync.
FW_API int fw_present(uint64_t waitValue, uint64_t signalValue, uint32_t syncInterval);
// Frame generation (DLSS-G through Streamline). Call fw_streamline_enable before fw_init with the folder holding
// sl.interposer.dll and its plugins; fw_fg_available says afterwards whether it came up.
FW_API void fw_streamline_enable(const wchar_t* dir);
FW_API int fw_fg_available(void);
// Folder with AMD's amd_fidelityfx_loader_dx12.dll and amd_fidelityfx_framegeneration_dx12.dll. Call before fw_init.
// FSR 3.1 frame generation is used when Streamline is not (not enabled, or failed to come up).
FW_API void fw_fsr_enable(const wchar_t* dir);
FW_API int fw_fg_backend(void);  // 0 none, 1 DLSS-G, 2 FSR 3.1; valid after fw_present_init
FW_API int fw_antilag2(void);    // 1 if AMD Anti-Lag 2 is active (AMD driver only)
// Driver low latency on/off: Reflex through Streamline (DLSS mode), Reflex through NVAPI (FSR mode on NVIDIA), or Anti-Lag 2.
FW_API void fw_low_latency(int on);
// 1 if NVIDIA Frame Warp came up. Without it (no nvngx_latewarp.dll, AMD/Intel/older GPUs) the bridge still presents,
// runs FSR frame generation and low latency; only fw_warp_begin is refused.
FW_API int fw_warp_available(void);
FW_API int fw_latency_mode(void);  // 0 none (the mod falls back to its own limiter), 1 Reflex via Streamline, 2 Reflex via NVAPI, 3 Anti-Lag 2
typedef struct FwFgInputs {
    void* depth;    // R32F window depth, top-down rows
    void* mvec;     // RG16F motion in pixels, from the pixel to where it was last frame, top-down rows
    void* hudless;  // RGBA8 frame without the HUD, top-down rows
    uint64_t depthSize, mvecSize, hudlessSize;
} FwFgInputs;
// (Re)creates the FG input textures at the present size. Returns 0 on success.
FW_API int fw_fg_inputs(uint32_t width, uint32_t height, FwFgInputs* out);
// Frame markers: start of a frame (Reflex sleep inside), and end of simulation / start of rendering.
// The frame ends in fw_present, which also tags the inputs.
FW_API void fw_frame_begin(void);
FW_API void fw_frame_render_start(void);
// Camera constants of this frame: row-major row-vector matrices (= JOML column-major bytes) in D3D clip space,
// camera-relative. Returns 1 if accepted.
FW_API int fw_fg_constants(const float viewToClip[16], const float clipToView[16], const float clipToPrevClip[16],
                           const float prevClipToClip[16], const float up[3], const float right[3], const float fwd[3],
                           float nearZ, float farZ, float fovY, float aspect, int reset);
FW_API int fw_fg_set(int framesToGenerate);  // 0 = off, 1 = 2x, 2 = 3x, 3 = 4x
FW_API int fw_fg_max(void);                   // most frames this GPU can generate per rendered frame (1 on RTX 40)
FW_API uint32_t fw_gpu_vendor(void);          // PCI vendor id: 0x10DE NVIDIA, 0x1002/0x1022 AMD, 0x8086 Intel
// DLSS-G status (0 = ok, see sl::DLSSGStatus) and frames presented since the last call.
FW_API uint32_t fw_fg_state(uint32_t* presentedSinceLastCall);
FW_API void fw_shutdown(void);
// Last error or state, for logging.
FW_API const char* fw_status(void);

#ifdef __cplusplus
}
#endif
