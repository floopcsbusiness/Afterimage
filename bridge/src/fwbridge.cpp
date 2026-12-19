#define FWBRIDGE_EXPORTS
#include "fwbridge.h"
#include "latewarp.h"

#include <wrl/client.h>
#include <cstdarg>
#include <cstdio>
#include <chrono>
#include <condition_variable>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>

#include <sl.h>
#include <sl_consts.h>
#include <sl_dlss_g.h>
#include <sl_pcl.h>
#include <sl_reflex.h>

#include <ffx_api.h>
#include <ffx_api_loader.h>
#include <dx12/ffx_api_dx12.h>
#include <ffx_framegeneration.h>
#include <dx12/ffx_api_framegeneration_dx12.h>
#include <ffx_antilag2_dx12.h>
#include <nvapi.h>

// Streamline (DLSS Frame Generation) is sl.interposer.dll from the user's THE FINALS install, loaded at run time.
// These definitions satisfy the headers' helpers (slDLSSGSetOptions and so on).
static HMODULE g_sl;
template <class F> static F* slFn(const char* name) { return reinterpret_cast<F*>(GetProcAddress(g_sl, name)); }
extern "C" {
sl::Result slInit(const sl::Preferences& p, uint64_t v) { return slFn<decltype(slInit)>("slInit")(p, v); }
sl::Result slShutdown() { return slFn<decltype(slShutdown)>("slShutdown")(); }
sl::Result slGetFeatureFunction(sl::Feature f, const char* n, void*& fn) { return slFn<decltype(slGetFeatureFunction)>("slGetFeatureFunction")(f, n, fn); }
sl::Result slGetNewFrameToken(sl::FrameToken*& t, const uint32_t* i) { return slFn<decltype(slGetNewFrameToken)>("slGetNewFrameToken")(t, i); }
sl::Result slSetTagForFrame(const sl::FrameToken& f, const sl::ViewportHandle& v, const sl::ResourceTag* r, uint32_t n, sl::CommandBuffer* c) {
    return slFn<decltype(slSetTagForFrame)>("slSetTagForFrame")(f, v, r, n, c);
}
sl::Result slSetConstants(const sl::Constants& c, const sl::FrameToken& f, const sl::ViewportHandle& v) { return slFn<decltype(slSetConstants)>("slSetConstants")(c, f, v); }
sl::Result slSetD3DDevice(void* d) { return slFn<decltype(slSetD3DDevice)>("slSetD3DDevice")(d); }
sl::Result slUpgradeInterface(void** i) { return slFn<decltype(slUpgradeInterface)>("slUpgradeInterface")(i); }
}
static std::wstring g_slDir, g_fsrDir;

using Microsoft::WRL::ComPtr;

namespace {
constexpr int kSlots = 3;  // command allocators and matrix buffers in flight
constexpr auto kLatchTimeout = std::chrono::milliseconds(50);

struct Bridge {
    ComPtr<IDXGIAdapter1> adapter;
    uint32_t vendorId = 0;
    ComPtr<ID3D12Device> device;
    ComPtr<ID3D12CommandQueue> queue;
    ComPtr<ID3D12CommandAllocator> alloc[kSlots];
    ComPtr<ID3D12GraphicsCommandList> list;
    ComPtr<ID3D12Fence> fence;
    HANDLE fenceHandle = nullptr, fenceEvent = nullptr;
    uint64_t slotValue[kSlots] = {};
    uint64_t lastSignal = 0;
    unsigned frame = 0;
    ComPtr<ID3D12Resource> color, depth, output, mask;
    HANDLE colorHandle = nullptr, depthHandle = nullptr, outputHandle = nullptr, maskHandle = nullptr;
    uint32_t width = 0, height = 0;
    Latewarp warp;
    FILE* log = nullptr;

    // Queued warp: the D3D12 queue waits on cpuFence until the camera is latched into the slot's matrix buffer.
    ComPtr<ID3D12Fence> cpuFence;
    uint64_t cpuValue = 0;
    ComPtr<ID3D12Resource> matBuf[kSlots];
    float* matMap[kSlots] = {};
    float renderedView[kSlots][16] = {}, renderedProj[kSlots][16] = {};  // proj already in D3D form
    std::mutex m;
    std::condition_variable cv;
    bool pending = false, stop = false;
    unsigned pendingSlot = 0;
    uint64_t pendingTicket = 0, timeouts = 0;
    std::chrono::steady_clock::time_point pendingSince;
    std::thread watchdog;

    // Presenting through D3D12 (FG1): GL blits its finished frame, flipped to top-down rows, into presentTex.
    ComPtr<IDXGISwapChain3> swap;
    bool tearing = false;
    ComPtr<ID3D12Resource> presentTex;
    HANDLE presentHandle = nullptr;
    ComPtr<ID3D12CommandAllocator> presentAlloc[kSlots];
    ComPtr<ID3D12GraphicsCommandList> presentList;
    uint64_t presentSlotValue[kSlots] = {};
    unsigned presentFrame = 0;
    uint32_t presentW = 0, presentH = 0;

    // Frame generation (FG2): inputs GL writes each frame, top-down rows like the present texture.
    bool sl = false, fgOn = false, fgHasInputs = false;
    ComPtr<ID3D12Device> slDevice;  // proxy, only to create the queue Streamline must see
    sl::FrameToken* token = nullptr;
    uint32_t frameIndex = 0;
    ComPtr<ID3D12Resource> fgDepth, fgMvec, fgHudless;
    HANDLE fgDepthHandle = nullptr, fgMvecHandle = nullptr, fgHudlessHandle = nullptr;
    sl::DLSSGState fgState{};

    // FSR 3.1 frame generation (AMD FidelityFX), when Streamline is not available. Same inputs as DLSS-G.
    bool fsrLoaded = false, fsr = false;
    ffxFunctions ffx{};
    ffxContext fsrSwapCtx = nullptr, fsrFgCtx = nullptr;
    uint64_t fsrFrameId = 0;
    float fsrNear = 0.05f, fsrFar = 1000.f, fsrFov = 1.f, fsrUp[3] = {0, 1, 0}, fsrRight[3] = {1, 0, 0}, fsrFwd[3] = {0, 0, 1};
    bool fsrReset = true;
    uint32_t fsrPresented = 0;
    std::chrono::steady_clock::time_point fsrLast = std::chrono::steady_clock::now();

    // AMD Anti-Lag 2: needs AMD's driver (amdxc64.dll); Initialize fails harmlessly elsewhere.
    AMD::AntiLag2DX12::Context antiLag{};
    bool antiLag2 = false;

    // Reflex through NVAPI when Streamline isn't loaded (FSR mode on NVIDIA).
    bool nvReflex = false, lowLatency = true;
    bool warpOk = false;  // Frame Warp is optional: everything else works without it
    uint64_t nvFrame = 0;
} *g;

std::string g_status = "not initialised";

static int g_initResult = -1;

int fail(const char* what, HRESULT hr = S_OK) {
    char buf[200];
    snprintf(buf, sizeof(buf), "%s failed (0x%08X)", what, static_cast<unsigned>(hr));
    g_status = buf;
    logf("[fwbridge] %s", buf);
    return -1;
}

#define CHECK(expr, what) do { HRESULT hr__ = (expr); if (FAILED(hr__)) return fail(what, hr__); } while (0)

// GL clip space (y up, z in [-1,1]) -> D3D clip space of the same image read top-down (y flipped, z in [0,1]).
// In: column-major GL matrix. Out: row-major, row-vector matrix as the wrapper wants. For a column-major
// array those are the same bytes, so only the clip-space rows change: y' = -y, z' = 0.5 z + 0.5 w.
void toD3DProj(const float in[16], float out[16]) {
    memcpy(out, in, sizeof(float) * 16);
    // MC 26.3 clip z is already 0..1 (reversed), so only Y flips.
    for (int c = 0; c < 4; ++c) out[c * 4 + 1] = -in[c * 4 + 1];
}

void waitFor(uint64_t value) {
    if (g->fence->GetCompletedValue() >= value) return;
    g->fence->SetEventOnCompletion(value, g->fenceEvent);
    WaitForSingleObject(g->fenceEvent, INFINITE);
}

void releaseTextures() {
    for (HANDLE* h : {&g->colorHandle, &g->depthHandle, &g->outputHandle, &g->maskHandle})
        if (*h) { CloseHandle(*h); *h = nullptr; }
    g->color.Reset(); g->depth.Reset(); g->output.Reset(); g->mask.Reset();
}

int makeShared(DXGI_FORMAT format, D3D12_RESOURCE_FLAGS flags, ComPtr<ID3D12Resource>& res, HANDLE& handle, uint64_t& size,
               uint32_t width = 0, uint32_t height = 0) {
    D3D12_HEAP_PROPERTIES heap{D3D12_HEAP_TYPE_DEFAULT};
    D3D12_RESOURCE_DESC desc{};
    desc.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
    desc.Width = width ? width : g->width;
    desc.Height = height ? height : g->height;
    desc.DepthOrArraySize = 1;
    desc.MipLevels = 1;
    desc.Format = format;
    desc.SampleDesc.Count = 1;
    desc.Flags = flags;
    CHECK(g->device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_SHARED, &desc, D3D12_RESOURCE_STATE_COMMON, nullptr, IID_PPV_ARGS(&res)),
          "create shared texture");
    CHECK(g->device->CreateSharedHandle(res.Get(), nullptr, GENERIC_ALL, nullptr, &handle), "share texture");
    size = g->device->GetResourceAllocationInfo(0, 1, &desc).SizeInBytes;
    return 0;
}

// Writes the camera for the pending warp and releases it. target == nullptr: no warp (target = rendered camera).
// Caller holds g->m.
void latchLocked(const float* targetView, const float* targetProjGL) {
    if (!g->pending) return;
    const unsigned s = g->pendingSlot;
    float tp[16];
    if (targetProjGL) toD3DProj(targetProjGL, tp);
    Latewarp::buildMatrixBuffer(g->matMap[s], targetView ? targetView : g->renderedView[s], targetProjGL ? tp : g->renderedProj[s],
                                g->renderedView[s], g->renderedProj[s]);
    g->cpuFence->Signal(g->pendingTicket);
    g->pending = false;
}

// If the game never latches (stall, crash, a swap that waits for this very frame), the GPU must not wait forever.
void watchdogLoop() {
    std::unique_lock<std::mutex> lk(g->m);
    while (!g->stop) {
        g->cv.wait(lk, [] { return g->stop || g->pending; });
        if (g->stop) break;
        const uint64_t ticket = g->pendingTicket;
        if (!g->cv.wait_until(lk, g->pendingSince + kLatchTimeout, [&] { return g->stop || !g->pending || g->pendingTicket != ticket; })) {
            latchLocked(nullptr, nullptr);
            ++g->timeouts;
        }
    }
}

void transition(ID3D12Resource* r, D3D12_RESOURCE_STATES from, D3D12_RESOURCE_STATES to, D3D12_RESOURCE_BARRIER& b) {
    b = {};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Transition.pResource = r;
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = from;
    b.Transition.StateAfter = to;
}
}  // namespace

// The wrapper logs through this.
void logf(const char* fmt, ...) {
    if (!g || !g->log) return;
    va_list a;
    va_start(a, fmt);
    vfprintf(g->log, fmt, a);
    va_end(a);
    fputc('\n', g->log);
    fflush(g->log);
}

extern "C" {

FW_API const char* fw_status(void) { return g_status.c_str(); }

FW_API uint32_t fw_gpu_vendor(void) { return g ? g->vendorId : 0; }

void nvSleepMode();

FW_API int fw_init(const wchar_t* latewarpDir, const wchar_t* logDir, const uint8_t glLuid[8]) {
    if (g) return g_initResult;  // a failed init stays failed; fw_status says why
    g = new Bridge();
    CreateDirectoryW(logDir, nullptr);
    g->log = _wfopen((std::wstring(logDir) + L"\\fwbridge.log").c_str(), L"w");

    ComPtr<IDXGIFactory4> factory;
    CHECK(CreateDXGIFactory1(IID_PPV_ARGS(&factory)), "DXGI factory");
    LUID luid;
    memcpy(&luid, glLuid, sizeof(luid));
    CHECK(factory->EnumAdapterByLuid(luid, IID_PPV_ARGS(&g->adapter)), "find GL's GPU by LUID");
    DXGI_ADAPTER_DESC1 ad;
    g->adapter->GetDesc1(&ad);
    g->vendorId = ad.VendorId;
    logf("[fwbridge] adapter: %ls (vendor 0x%04X)", ad.Description, ad.VendorId);

    if (!g_slDir.empty()) {
        // shortcut: no signature check of sl.interposer.dll itself (Streamline checks its plugins); it comes from the
        // user's own game install. Add WinVerifyTrust before a public release.
        g_sl = LoadLibraryW((g_slDir + L"\\sl.interposer.dll").c_str());
        if (!g_sl) logf("[fwbridge] no sl.interposer.dll in %ls: frame generation unavailable", g_slDir.c_str());
    }
    if (g_sl) {
        static sl::Feature features[] = {sl::kFeatureReflex, sl::kFeaturePCL, sl::kFeatureDLSS_G};
        static const wchar_t* paths[1];
        paths[0] = g_slDir.c_str();
        static std::wstring logs;
        logs = logDir;
        sl::Preferences pref{};
        pref.pathsToPlugins = paths;
        pref.numPathsToPlugins = 1;
        pref.pathToLogsAndData = logs.c_str();
        pref.featuresToLoad = features;
        pref.numFeaturesToLoad = 3;
        pref.flags = sl::PreferenceFlags::eDisableCLStateTracking | sl::PreferenceFlags::eUseManualHooking |
                     sl::PreferenceFlags::eUseFrameBasedResourceTagging;  // no OTA downloads
        pref.engine = sl::EngineType::eCustom;
        pref.engineVersion = "framewarp";
        pref.projectId = "6b1d2c3e-7f0a-4c55-9a1e-2f3b4c5d6e7f";
        pref.renderAPI = sl::RenderAPI::eD3D12;
        g->sl = slInit(pref, sl::kSDKVersion) == sl::Result::eOk;
        if (!g->sl) logf("[fwbridge] slInit failed: frame generation unavailable");
    }
    CHECK(D3D12CreateDevice(g->adapter.Get(), D3D_FEATURE_LEVEL_12_0, IID_PPV_ARGS(&g->device)), "D3D12 device");
    D3D12_COMMAND_QUEUE_DESC qd{D3D12_COMMAND_LIST_TYPE_DIRECT};
    if (g->sl) {
        // Manual hooking: native device everywhere, except that the queue and swap chain come from proxies.
        slSetD3DDevice(g->device.Get());
        g->slDevice = g->device;
        g->sl = slUpgradeInterface(reinterpret_cast<void**>(g->slDevice.GetAddressOf())) == sl::Result::eOk;
        sl::ReflexOptions reflex{};
        reflex.mode = sl::ReflexMode::eLowLatency;
        if (g->sl) g->sl = slReflexSetOptions(reflex) == sl::Result::eOk;
        logf("[fwbridge] Streamline %s", g->sl ? "ready (Reflex low latency)" : "failed");
    }
    if (!g->sl && !g_fsrDir.empty()) {
        // The loader opens the frame generation DLL by name; loading it first by full path makes that find our copy.
        HMODULE fg = LoadLibraryW((g_fsrDir + L"\\amd_fidelityfx_framegeneration_dx12.dll").c_str());
        HMODULE loader = fg ? LoadLibraryW((g_fsrDir + L"\\amd_fidelityfx_loader_dx12.dll").c_str()) : nullptr;
        if (loader) {
            ffxLoadFunctions(&g->ffx, loader);
            g->fsrLoaded = g->ffx.CreateContext && g->ffx.Configure && g->ffx.Dispatch && g->ffx.DestroyContext;
        }
        logf("[fwbridge] FSR 3.1 frame generation %s (%ls)", g->fsrLoaded ? "loaded" : "unavailable: AMD DLLs not found", g_fsrDir.c_str());
    }
    g->antiLag2 = AMD::AntiLag2DX12::Initialize(&g->antiLag, g->device.Get()) == S_OK;
    logf("[fwbridge] AMD Anti-Lag 2 %s", g->antiLag2 ? "active" : "not available (needs an AMD GPU and driver)");
    if (!g->sl && g->vendorId == 0x10DE && NvAPI_Initialize() == NVAPI_OK) {
        g->nvReflex = true;
        nvSleepMode();
    }
    if (!g->sl && g->vendorId == 0x10DE) logf("[fwbridge] Reflex through NVAPI %s", g->nvReflex ? "ready" : "unavailable");
    CHECK((g->sl ? g->slDevice : g->device)->CreateCommandQueue(&qd, IID_PPV_ARGS(&g->queue)), "command queue");
    for (auto& a : g->alloc)
        CHECK(g->device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&a)), "command allocator");
    CHECK(g->device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT, g->alloc[0].Get(), nullptr, IID_PPV_ARGS(&g->list)), "command list");
    g->list->Close();
    CHECK(g->device->CreateFence(0, D3D12_FENCE_FLAG_SHARED, IID_PPV_ARGS(&g->fence)), "shared fence");
    CHECK(g->device->CreateSharedHandle(g->fence.Get(), nullptr, GENERIC_ALL, nullptr, &g->fenceHandle), "share fence");
    g->fenceEvent = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    CHECK(g->device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&g->cpuFence)), "latch fence");
    for (int i = 0; i < kSlots; ++i) {
        D3D12_HEAP_PROPERTIES heap{D3D12_HEAP_TYPE_UPLOAD};
        D3D12_RESOURCE_DESC desc{};
        desc.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
        desc.Width = 256;  // 128 bytes used: Latewarp.MatrixBuffer
        desc.Height = desc.DepthOrArraySize = desc.MipLevels = 1;
        desc.SampleDesc.Count = 1;
        desc.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
        CHECK(g->device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_NONE, &desc, D3D12_RESOURCE_STATE_GENERIC_READ, nullptr,
                                                 IID_PPV_ARGS(&g->matBuf[i])), "matrix buffer");
        CHECK(g->matBuf[i]->Map(0, nullptr, reinterpret_cast<void**>(&g->matMap[i])), "map matrix buffer");
    }

    g->warpOk = latewarpDir && *latewarpDir && g->warp.init(g->device.Get(), g->adapter.Get(), latewarpDir, logDir);
    logf("[fwbridge] Frame Warp %s", g->warpOk ? "ready" : ("unavailable: " + (latewarpDir && *latewarpDir ? g->warp.status() : std::string("no nvngx_latewarp.dll"))).c_str());
    g->watchdog = std::thread(watchdogLoop);
    g_status = g->warpOk ? "ready" : "ready (no Frame Warp)";
    return g_initResult = 0;
}

FW_API int fw_resize(uint32_t width, uint32_t height, FwShared* out) {
    if (!g || !g->device) return fail("fw_resize before fw_init");
    { std::lock_guard<std::mutex> lk(g->m); latchLocked(nullptr, nullptr); }
    waitFor(g->lastSignal);  // GPU idle on our side before the old textures go
    if (g->warpOk) g->warp.releaseFeature();
    releaseTextures();
    g->width = width;
    g->height = height;
    *out = {};
    if (makeShared(DXGI_FORMAT_R8G8B8A8_UNORM, D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET, g->color, g->colorHandle, out->colorSize) ||
        makeShared(DXGI_FORMAT_R32_FLOAT, D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET, g->depth, g->depthHandle, out->depthSize) ||
        makeShared(DXGI_FORMAT_R8G8B8A8_UNORM, D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, g->output, g->outputHandle, out->outputSize) ||
        makeShared(DXGI_FORMAT_R8_UNORM, D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET, g->mask, g->maskHandle, out->maskSize))
        return -1;
    out->color = g->colorHandle;
    out->depth = g->depthHandle;
    out->output = g->outputHandle;
    out->fence = g->fenceHandle;
    out->mask = g->maskHandle;
    logf("[fwbridge] textures %ux%u", width, height);
    return 0;
}

FW_API int fw_warp_begin(uint64_t waitValue, uint64_t signalValue, const float renderedView[16], const float renderedProj[16]) {
    if (!g || !g->color) return fail("fw_warp_begin before fw_resize");
    if (!g->warpOk) return fail("fw_warp_begin without Frame Warp");
    std::lock_guard<std::mutex> lk(g->m);
    latchLocked(nullptr, nullptr);  // the previous warp was never latched: release it unwarped
    const unsigned slot = g->frame++ % kSlots;
    waitFor(g->slotValue[slot]);  // its allocator and matrix buffer are free again
    CHECK(g->alloc[slot]->Reset(), "allocator reset");
    CHECK(g->list->Reset(g->alloc[slot].Get(), nullptr), "list reset");

    // Shared textures sit in COMMON between APIs.
    D3D12_RESOURCE_BARRIER b[4];
    transition(g->color.Get(), D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE, b[0]);
    transition(g->depth.Get(), D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE, b[1]);
    transition(g->output.Get(), D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_UNORDERED_ACCESS, b[2]);
    transition(g->mask.Get(), D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE, b[3]);
    g->list->ResourceBarrier(4, b);

    memcpy(g->renderedView[slot], renderedView, sizeof(float) * 16);
    toD3DProj(renderedProj, g->renderedProj[slot]);
    WarpInputs in;
    in.hudless = g->color.Get();
    in.depth = g->depth.Get();
    in.output = g->output.Get();
    in.noWarpMask = g->mask.Get();
    in.width = g->width;
    in.height = g->height;
    in.depthInverted = true;
    in.matrixBuffer = g->matBuf[slot].Get();  // read by the GPU when the warp runs, after fw_warp_latch wrote it
    const bool ok = g->warp.evaluate(g->list.Get(), in);

    for (auto& x : b) std::swap(x.Transition.StateBefore, x.Transition.StateAfter);
    g->list->ResourceBarrier(4, b);
    CHECK(g->list->Close(), "list close");

    g->queue->Wait(g->fence.Get(), waitValue);       // GL finished writing colour, depth, mask
    g->queue->Wait(g->cpuFence.Get(), ++g->cpuValue);  // the camera is latched
    ID3D12CommandList* lists[] = {g->list.Get()};
    if (ok) g->queue->ExecuteCommandLists(1, lists);
    g->queue->Signal(g->fence.Get(), signalValue);  // always signal, so GL never waits forever
    g->slotValue[slot] = g->lastSignal = signalValue;

    g->pending = true;
    g->pendingSlot = slot;
    g->pendingTicket = g->cpuValue;
    g->pendingSince = std::chrono::steady_clock::now();
    g->cv.notify_all();
    return ok ? 0 : fail(("warp: " + g->warp.status()).c_str());
}

FW_API int fw_warp_latch(const float targetView[16], const float targetProj[16]) {
    if (!g) return 0;
    std::lock_guard<std::mutex> lk(g->m);
    if (!g->pending) return 0;  // nothing queued, or the watchdog already released it
    latchLocked(targetView, targetProj);
    g->cv.notify_all();
    return 1;
}

FW_API uint64_t fw_latch_timeouts(void) {
    if (!g) return 0;
    std::lock_guard<std::mutex> lk(g->m);
    return g->timeouts;
}

void releaseFgInputs() {
    for (HANDLE* h : {&g->fgDepthHandle, &g->fgMvecHandle, &g->fgHudlessHandle})
        if (*h) { CloseHandle(*h); *h = nullptr; }
    g->fgDepth.Reset(); g->fgMvec.Reset(); g->fgHudless.Reset();
}

void nvSleepMode() {
    NV_SET_SLEEP_MODE_PARAMS p{};
    p.version = NV_SET_SLEEP_MODE_PARAMS_VER;
    p.bLowLatencyMode = g->lowLatency;
    p.bUseMarkersToOptimize = g->lowLatency;
    if (NvAPI_D3D_SetSleepMode(g->device.Get(), &p) != NVAPI_OK) { logf("[fwbridge] NVAPI sleep mode failed: Reflex off"); g->nvReflex = false; }
}

void nvMarker(NV_LATENCY_MARKER_TYPE type) {
    if (!g->nvReflex) return;
    NV_LATENCY_MARKER_PARAMS p{};
    p.version = NV_LATENCY_MARKER_PARAMS_VER;
    p.frameID = g->nvFrame;
    p.markerType = type;
    NvAPI_D3D_SetLatencyMarker(g->device.Get(), &p);
}

// (Re)creates the FSR frame generation context for this display size. Returns true on success.
bool createFsrFg(uint32_t w, uint32_t h) {
    if (g->fsrFgCtx) { g->ffx.DestroyContext(&g->fsrFgCtx, nullptr); g->fsrFgCtx = nullptr; }
    ffxCreateContextDescFrameGeneration fg{};
    fg.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_FRAMEGENERATION;
    fg.flags = FFX_FRAMEGENERATION_ENABLE_DEPTH_INVERTED;  // MC 26.3 is reversed-Z; its far plane is finite
    fg.displaySize = {w, h};
    fg.maxRenderSize = {w, h};
    fg.backBufferFormat = FFX_API_SURFACE_FORMAT_R8G8B8A8_UNORM;
    ffxCreateContextDescFrameGenerationHudless hud{};
    hud.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_FRAMEGENERATION_HUDLESS;
    hud.hudlessBackBufferFormat = FFX_API_SURFACE_FORMAT_R8G8B8A8_UNORM;
    ffxCreateBackendDX12Desc be{};
    be.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_BACKEND_DX12;
    be.device = g->device.Get();
    ffxCreateContextDescFrameGenerationVersion ver{};
    ver.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_FRAMEGENERATION_VERSION;
    ver.version = FFX_FRAMEGENERATION_VERSION;
    fg.header.pNext = &hud.header;
    hud.header.pNext = &be.header;
    be.header.pNext = &ver.header;
    const ffxReturnCode_t rc = g->ffx.CreateContext(&g->fsrFgCtx, &fg.header, nullptr);
    if (rc != FFX_API_RETURN_OK) { logf("[fwbridge] FSR frame generation context failed (%u)", rc); g->fsrFgCtx = nullptr; return false; }
    g->fsrReset = true;
    return true;
}

int makePresentTexture(uint32_t w, uint32_t h, void** handle, uint64_t* size) {
    if (g->presentHandle) CloseHandle(g->presentHandle);
    g->presentHandle = nullptr;
    g->presentTex.Reset();
    if (makeShared(DXGI_FORMAT_R8G8B8A8_UNORM, D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET, g->presentTex, g->presentHandle, *size, w, h)) return -1;
    g->presentW = w;
    g->presentH = h;
    *handle = g->presentHandle;
    return 0;
}

FW_API int fw_present_init(void* hwnd, uint32_t width, uint32_t height, void** texHandle, uint64_t* texSize) {
    if (!g || !g->device) return fail("fw_present_init before fw_init");
    ComPtr<IDXGIFactory5> factory;
    CHECK(CreateDXGIFactory1(IID_PPV_ARGS(&factory)), "DXGI factory");
    BOOL allow = FALSE;
    g->tearing = SUCCEEDED(factory->CheckFeatureSupport(DXGI_FEATURE_PRESENT_ALLOW_TEARING, &allow, sizeof(allow))) && allow;
    DXGI_SWAP_CHAIN_DESC1 sd{};
    sd.Width = width;
    sd.Height = height;
    sd.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    sd.SampleDesc.Count = 1;
    sd.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    sd.BufferCount = 3;
    sd.SwapEffect = DXGI_SWAP_EFFECT_FLIP_DISCARD;
    sd.Flags = g->tearing ? DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING : 0;
    if (g->sl) CHECK(slUpgradeInterface(reinterpret_cast<void**>(factory.GetAddressOf())) == sl::Result::eOk ? S_OK : E_FAIL, "Streamline factory");
    if (g->fsrLoaded) {
        // FSR owns the swap chain like Streamline does: AMD's proxy presents the generated frames itself.
        IDXGISwapChain4* swap4 = nullptr;
        ffxCreateContextDescFrameGenerationSwapChainForHwndDX12 scd{};
        scd.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_FRAMEGENERATIONSWAPCHAIN_FOR_HWND_DX12;
        scd.swapchain = &swap4;
        scd.hwnd = static_cast<HWND>(hwnd);
        scd.desc = &sd;
        scd.dxgiFactory = factory.Get();
        scd.gameQueue = g->queue.Get();
        ffxCreateContextDescFrameGenerationSwapChainVersionDX12 ver{};
        ver.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_FRAMEGENERATIONSWAPCHAIN_VERSION_DX12;
        ver.version = FFX_FRAMEGENERATION_SWAPCHAIN_DX12_VERSION;
        scd.header.pNext = &ver.header;
        const ffxReturnCode_t rc = g->ffx.CreateContext(&g->fsrSwapCtx, &scd.header, nullptr);
        if (rc == FFX_API_RETURN_OK && swap4) {
            g->swap.Attach(swap4);
            g->fsr = createFsrFg(width, height);
        } else {
            logf("[fwbridge] FSR swap chain failed (%u): presenting without frame generation", rc);
            g->fsrSwapCtx = nullptr;
        }
    }
    if (!g->swap) {
        ComPtr<IDXGISwapChain1> sc;
        CHECK(factory->CreateSwapChainForHwnd(g->queue.Get(), static_cast<HWND>(hwnd), &sd, nullptr, nullptr, &sc), "swap chain on the game window");
        CHECK(sc.As(&g->swap), "IDXGISwapChain3");
    }
    factory->MakeWindowAssociation(static_cast<HWND>(hwnd), DXGI_MWA_NO_ALT_ENTER);  // GLFW owns fullscreen
    for (auto& a : g->presentAlloc)
        CHECK(g->device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&a)), "present allocator");
    CHECK(g->device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT, g->presentAlloc[0].Get(), nullptr, IID_PPV_ARGS(&g->presentList)), "present list");
    g->presentList->Close();
    logf("[fwbridge] presenting through D3D12, %ux%u, tearing %s, frame generation: %s", width, height, g->tearing ? "yes" : "no",
         g->sl ? "DLSS-G" : g->fsr ? "FSR 3.1" : "none");
    return makePresentTexture(width, height, texHandle, texSize);
}

FW_API int fw_present_resize(uint32_t width, uint32_t height, void** texHandle, uint64_t* texSize) {
    if (!g || !g->swap) return fail("fw_present_resize before fw_present_init");
    waitFor(g->lastSignal);  // no copy may still read the old texture or back buffers
    CHECK(g->swap->ResizeBuffers(0, width, height, DXGI_FORMAT_UNKNOWN, g->tearing ? DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING : 0), "resize swap chain");
    if (g->fsr) g->fsr = createFsrFg(width, height);
    return makePresentTexture(width, height, texHandle, texSize);
}

FW_API int fw_present(uint64_t waitValue, uint64_t signalValue, uint32_t syncInterval) {
    if (!g || !g->swap) return fail("fw_present before fw_present_init");
    const unsigned slot = g->presentFrame++ % kSlots;
    waitFor(g->presentSlotValue[slot]);
    CHECK(g->presentAlloc[slot]->Reset(), "present allocator reset");
    CHECK(g->presentList->Reset(g->presentAlloc[slot].Get(), nullptr), "present list reset");
    ComPtr<ID3D12Resource> back;
    CHECK(g->swap->GetBuffer(g->swap->GetCurrentBackBufferIndex(), IID_PPV_ARGS(&back)), "back buffer");
    D3D12_RESOURCE_BARRIER b[2];
    transition(g->presentTex.Get(), D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_COPY_SOURCE, b[0]);
    transition(back.Get(), D3D12_RESOURCE_STATE_PRESENT, D3D12_RESOURCE_STATE_COPY_DEST, b[1]);
    if (g->sl && g->token && g->fgOn && g->fgHasInputs) {
        // Streamline copies eOnlyValidNow inputs on this list, so GL may overwrite them once we signal.
        sl::Extent ext{0, 0, g->presentW, g->presentH};
        sl::Resource d(sl::ResourceType::eTex2d, g->fgDepth.Get(), D3D12_RESOURCE_STATE_COMMON);
        sl::Resource m(sl::ResourceType::eTex2d, g->fgMvec.Get(), D3D12_RESOURCE_STATE_COMMON);
        sl::Resource h(sl::ResourceType::eTex2d, g->fgHudless.Get(), D3D12_RESOURCE_STATE_COMMON);
        sl::ResourceTag tags[] = {
            {&d, sl::kBufferTypeDepth, sl::ResourceLifecycle::eOnlyValidNow, &ext},
            {&m, sl::kBufferTypeMotionVectors, sl::ResourceLifecycle::eOnlyValidNow, &ext},
            {&h, sl::kBufferTypeHUDLessColor, sl::ResourceLifecycle::eOnlyValidNow, &ext},
        };
        slSetTagForFrame(*g->token, sl::ViewportHandle(0u), tags, 3, g->presentList.Get());
    }
    if (g->fsr) {
        const bool on = g->fgOn && g->fgHasInputs;
        const auto now = std::chrono::steady_clock::now();
        const float dtMs = std::chrono::duration<float, std::milli>(now - g->fsrLast).count();
        g->fsrLast = now;
        ffxConfigureDescFrameGeneration cfg{};
        cfg.header.type = FFX_API_CONFIGURE_DESC_TYPE_FRAMEGENERATION;
        cfg.swapChain = g->swap.Get();
        cfg.frameGenerationEnabled = on;
        cfg.frameGenerationCallback = [](ffxDispatchDescFrameGeneration* p, void* ctx) -> ffxReturnCode_t {
            return g->ffx.Dispatch(static_cast<ffxContext*>(ctx), &p->header);
        };
        cfg.frameGenerationCallbackUserContext = &g->fsrFgCtx;
        if (on) cfg.HUDLessColor = ffxApiGetResourceDX12(g->fgHudless.Get(), FFX_API_RESOURCE_STATE_COMMON);
        cfg.generationRect = {0, 0, int32_t(g->presentW), int32_t(g->presentH)};
        cfg.frameID = ++g->fsrFrameId;
        if (g->ffx.Configure(&g->fsrFgCtx, &cfg.header) != FFX_API_RETURN_OK) logf("[fwbridge] FSR configure failed");
        if (on) {
            ffxDispatchDescFrameGenerationPrepareV2 prep{};
            prep.header.type = FFX_API_DISPATCH_DESC_TYPE_FRAMEGENERATION_PREPARE_V2;
            prep.frameID = g->fsrFrameId;
            prep.commandList = g->presentList.Get();
            prep.renderSize = {g->presentW, g->presentH};
            prep.jitterOffset = {0, 0};
            prep.motionVectorScale = {1, 1};  // GL writes motion in pixels, current to previous, top-down like FSR wants
            prep.frameTimeDelta = dtMs;
            prep.reset = g->fsrReset;
            prep.cameraNear = g->fsrNear;
            prep.cameraFar = g->fsrFar;
            prep.cameraFovAngleVertical = g->fsrFov;
            prep.viewSpaceToMetersFactor = 1.f;  // a block is a meter
            prep.depth = ffxApiGetResourceDX12(g->fgDepth.Get(), FFX_API_RESOURCE_STATE_COMMON);
            prep.motionVectors = ffxApiGetResourceDX12(g->fgMvec.Get(), FFX_API_RESOURCE_STATE_COMMON);
            memcpy(prep.cameraUp, g->fsrUp, sizeof(prep.cameraUp));
            memcpy(prep.cameraRight, g->fsrRight, sizeof(prep.cameraRight));
            memcpy(prep.cameraForward, g->fsrFwd, sizeof(prep.cameraForward));  // camera-relative: position stays 0
            if (g->ffx.Dispatch(&g->fsrFgCtx, &prep.header) != FFX_API_RETURN_OK) logf("[fwbridge] FSR prepare failed");
            g->fsrReset = false;
        }
        g->fsrPresented += on ? 2 : 1;  // shortcut: assumes FSR showed every generated frame; ask FFX if the overlay must be exact
    }
    g->presentList->ResourceBarrier(2, b);
    g->presentList->CopyResource(back.Get(), g->presentTex.Get());
    for (auto& x : b) std::swap(x.Transition.StateBefore, x.Transition.StateAfter);
    g->presentList->ResourceBarrier(2, b);
    CHECK(g->presentList->Close(), "present list close");

    g->queue->Wait(g->fence.Get(), waitValue);  // GL finished the frame
    if (g->sl && g->token) slPCLSetMarker(sl::PCLMarker::eRenderSubmitEnd, *g->token);
    nvMarker(RENDERSUBMIT_END);
    ID3D12CommandList* lists[] = {g->presentList.Get()};
    g->queue->ExecuteCommandLists(1, lists);
    g->queue->Signal(g->fence.Get(), signalValue);  // GL may write the present texture again
    g->presentSlotValue[slot] = g->lastSignal = signalValue;
    if (g->sl && g->token) slPCLSetMarker(sl::PCLMarker::ePresentStart, *g->token);
    nvMarker(PRESENT_START);
    if (g->antiLag2) {
        if (g->fsr) {
            // AMD's FSR swap chain tells Anti-Lag 2 which presented frames are generated, given the context this way.
            static const GUID IID_IFfxAntiLag2Data = {0x5083ae5b, 0x8070, 0x4fca, {0x8e, 0xe5, 0x35, 0x82, 0xdd, 0x36, 0x7d, 0x13}};
            struct { AMD::AntiLag2DX12::Context* context; bool enabled; } data{&g->antiLag, true};
            g->swap->SetPrivateData(IID_IFfxAntiLag2Data, sizeof(data), &data);
        }
        AMD::AntiLag2DX12::MarkEndOfFrameRendering(&g->antiLag);
    }
    const HRESULT hr = g->swap->Present(syncInterval, syncInterval == 0 && g->tearing ? DXGI_PRESENT_ALLOW_TEARING : 0);
    nvMarker(PRESENT_END);
    if (g->sl && g->token) {
        slPCLSetMarker(sl::PCLMarker::ePresentEnd, *g->token);
        sl::DLSSGState st{};
        if (slDLSSGGetState(sl::ViewportHandle(0u), st, nullptr) == sl::Result::eOk) {
            g->fgState.status = st.status;
            g->fgState.numFramesActuallyPresented += st.numFramesActuallyPresented;
        }
        g->token = nullptr;
    }
    return FAILED(hr) ? fail("Present", hr) : 0;
}

FW_API void fw_streamline_enable(const wchar_t* dir) { g_slDir = dir ? dir : L""; }

FW_API int fw_fg_available(void) { return g && (g->sl || g->fsr) ? 1 : 0; }

FW_API void fw_fsr_enable(const wchar_t* dir) { g_fsrDir = dir ? dir : L""; }

FW_API int fw_fg_backend(void) { return !g ? 0 : g->sl ? 1 : g->fsr ? 2 : 0; }

FW_API int fw_antilag2(void) { return g && g->antiLag2 ? 1 : 0; }

FW_API void fw_low_latency(int on) {
    if (!g || g->lowLatency == (on != 0)) return;
    g->lowLatency = on != 0;
    if (g->sl) {
        sl::ReflexOptions reflex{};
        reflex.mode = g->lowLatency ? sl::ReflexMode::eLowLatency : sl::ReflexMode::eOff;
        slReflexSetOptions(reflex);
    }
    if (g->nvReflex) nvSleepMode();
}

FW_API int fw_warp_available(void) { return g && g->warpOk ? 1 : 0; }

FW_API int fw_latency_mode(void) { return !g ? 0 : g->sl ? 1 : g->nvReflex ? 2 : g->antiLag2 ? 3 : 0; }

FW_API int fw_fg_inputs(uint32_t width, uint32_t height, FwFgInputs* out) {
    if (!g || !(g->sl || g->fsr)) return fail("fw_fg_inputs without frame generation");
    waitFor(g->lastSignal);
    releaseFgInputs();
    *out = {};
    if (makeShared(DXGI_FORMAT_R32_FLOAT, D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET, g->fgDepth, g->fgDepthHandle, out->depthSize, width, height) ||
        makeShared(DXGI_FORMAT_R16G16_FLOAT, D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET, g->fgMvec, g->fgMvecHandle, out->mvecSize, width, height) ||
        makeShared(DXGI_FORMAT_R8G8B8A8_UNORM, D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET, g->fgHudless, g->fgHudlessHandle, out->hudlessSize, width, height))
        return -1;
    out->depth = g->fgDepthHandle;
    out->mvec = g->fgMvecHandle;
    out->hudless = g->fgHudlessHandle;
    g->fgHasInputs = true;
    return 0;
}

FW_API void fw_frame_begin(void) {
    if (!g) return;
    if (g->antiLag2) AMD::AntiLag2DX12::Update(&g->antiLag, g->lowLatency, 0);  // just before Minecraft reads input
    if (g->nvReflex) {
        ++g->nvFrame;
        if (g->lowLatency) NvAPI_D3D_Sleep(g->device.Get());
        nvMarker(SIMULATION_START);
    }
    if (!g->sl) return;
    ++g->frameIndex;
    if (slGetNewFrameToken(g->token, &g->frameIndex) != sl::Result::eOk) { g->token = nullptr; return; }
    slReflexSleep(*g->token);
    slPCLSetMarker(sl::PCLMarker::eSimulationStart, *g->token);
}

FW_API void fw_frame_render_start(void) {
    if (g) { nvMarker(SIMULATION_END); nvMarker(RENDERSUBMIT_START); }
    if (!g || !g->token) return;
    slPCLSetMarker(sl::PCLMarker::eSimulationEnd, *g->token);
    slPCLSetMarker(sl::PCLMarker::eRenderSubmitStart, *g->token);
}

FW_API int fw_fg_constants(const float viewToClip[16], const float clipToView[16], const float clipToPrevClip[16],
                           const float prevClipToClip[16], const float up[3], const float right[3], const float fwd[3],
                           float nearZ, float farZ, float fovY, float aspect, int reset) {
    if (g && g->fsr) {
        g->fsrNear = nearZ; g->fsrFar = farZ; g->fsrFov = fovY;
        memcpy(g->fsrUp, up, sizeof(g->fsrUp)); memcpy(g->fsrRight, right, sizeof(g->fsrRight)); memcpy(g->fsrFwd, fwd, sizeof(g->fsrFwd));
        if (reset) g->fsrReset = true;
        return 1;
    }
    if (!g || !g->token) return 0;
    auto m = [](const float* a) { sl::float4x4 r; memcpy(&r, a, sizeof(r)); return r; };
    sl::Constants c{};
    c.cameraViewToClip = m(viewToClip);
    c.clipToCameraView = m(clipToView);
    c.clipToLensClip = sl::float4x4{};
    for (uint32_t i = 0; i < 4; ++i) c.clipToLensClip.setRow(i, sl::float4(i == 0, i == 1, i == 2, i == 3));
    c.clipToPrevClip = m(clipToPrevClip);
    c.prevClipToClip = m(prevClipToClip);
    c.jitterOffset = {0, 0};
    c.mvecScale = {1.f / g->presentW, 1.f / g->presentH};  // GL writes motion in pixels
    c.cameraPinholeOffset = {0, 0};
    c.cameraPos = {0, 0, 0};  // matrices are camera-relative
    c.cameraUp = {up[0], up[1], up[2]};
    c.cameraRight = {right[0], right[1], right[2]};
    c.cameraFwd = {fwd[0], fwd[1], fwd[2]};
    c.cameraNear = nearZ;
    c.cameraFar = farZ;
    c.cameraFOV = fovY;
    c.cameraAspectRatio = aspect;
    c.motionVectorsInvalidValue = 0;
    c.depthInverted = sl::Boolean::eTrue;
    c.cameraMotionIncluded = sl::Boolean::eTrue;
    c.motionVectors3D = sl::Boolean::eFalse;
    c.reset = reset ? sl::Boolean::eTrue : sl::Boolean::eFalse;
    return slSetConstants(c, *g->token, sl::ViewportHandle(0u)) == sl::Result::eOk ? 1 : 0;
}

FW_API int fw_fg_set(int framesToGenerate) {
    if (g && g->fsr) {
        if (framesToGenerate > 0 && !g->fgOn) g->fsrReset = true;  // no stale history after menus
        g->fgOn = framesToGenerate > 0;  // FSR 3.1 generates one frame: 2x only
        return 0;
    }
    if (!g || !g->sl) return 0;
    const int on = framesToGenerate > 0;
    sl::DLSSGOptions o{};
    o.mode = on ? sl::DLSSGMode::eOn : sl::DLSSGMode::eOff;
    o.numFramesToGenerate = on ? uint32_t(framesToGenerate) : 1u;
    o.flags = sl::DLSSGFlags::eRetainResourcesWhenOff;  // menus toggle it often
    if (slDLSSGSetOptions(sl::ViewportHandle(0u), o) != sl::Result::eOk) return fail("DLSS-G options");
    g->fgOn = on != 0;
    return 0;
}

FW_API int fw_fg_max(void) {
    if (g && g->fsr) return 1;
    if (!g || !g->sl) return 0;
    sl::DLSSGState st{};
    return slDLSSGGetState(sl::ViewportHandle(0u), st, nullptr) == sl::Result::eOk ? int(st.numFramesToGenerateMax) : 0;
}

FW_API uint32_t fw_fg_state(uint32_t* presentedSinceLastCall) {
    if (g && g->fsr) {
        *presentedSinceLastCall = g->fsrPresented;
        g->fsrPresented = 0;
        return 0;
    }
    if (!g || !g->sl) return 0xFFFFFFFF;
    *presentedSinceLastCall = g->fgState.numFramesActuallyPresented;
    g->fgState.numFramesActuallyPresented = 0;
    return static_cast<uint32_t>(g->fgState.status);
}

FW_API void fw_shutdown(void) {
    if (!g) return;
    {
        std::lock_guard<std::mutex> lk(g->m);
        g->stop = true;
        latchLocked(nullptr, nullptr);
        g->cv.notify_all();
    }
    if (g->watchdog.joinable()) g->watchdog.join();
    waitFor(g->lastSignal);
    releaseFgInputs();
    if (g->fsrFgCtx) g->ffx.DestroyContext(&g->fsrFgCtx, nullptr);
    g->swap.Reset();
    if (g->fsrSwapCtx) g->ffx.DestroyContext(&g->fsrSwapCtx, nullptr);
    if (g->antiLag2) AMD::AntiLag2DX12::DeInitialize(&g->antiLag);
    if (g->presentHandle) CloseHandle(g->presentHandle);
    if (g->sl) slShutdown();
    g->warp.shutdown();
    releaseTextures();
    if (g->fenceHandle) CloseHandle(g->fenceHandle);
    if (g->fenceEvent) CloseHandle(g->fenceEvent);
    if (g->log) fclose(g->log);
    delete g;
    g = nullptr;
    g_status = "shut down";
}

}  // extern "C"
