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

using Microsoft::WRL::ComPtr;

namespace {
constexpr int kSlots = 3;  // command allocators and matrix buffers in flight
constexpr auto kLatchTimeout = std::chrono::milliseconds(50);

struct Bridge {
    ComPtr<IDXGIAdapter1> adapter;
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
} *g;

std::string g_status = "not initialised";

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
    for (int c = 0; c < 4; ++c) {
        out[c * 4 + 1] = -in[c * 4 + 1];
        out[c * 4 + 2] = 0.5f * in[c * 4 + 2] + 0.5f * in[c * 4 + 3];
    }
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

FW_API int fw_init(const wchar_t* latewarpDir, const wchar_t* logDir, const uint8_t glLuid[8]) {
    if (g) return g->warp.ready() ? 0 : -1;  // a failed init stays failed; fw_status says why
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
    logf("[fwbridge] adapter: %ls", ad.Description);

    CHECK(D3D12CreateDevice(g->adapter.Get(), D3D_FEATURE_LEVEL_12_0, IID_PPV_ARGS(&g->device)), "D3D12 device");
    D3D12_COMMAND_QUEUE_DESC qd{D3D12_COMMAND_LIST_TYPE_DIRECT};
    CHECK(g->device->CreateCommandQueue(&qd, IID_PPV_ARGS(&g->queue)), "command queue");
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

    if (!g->warp.init(g->device.Get(), g->adapter.Get(), latewarpDir, logDir)) return fail(("Frame Warp init: " + g->warp.status()).c_str());
    g->watchdog = std::thread(watchdogLoop);
    g_status = "ready";
    return 0;
}

FW_API int fw_resize(uint32_t width, uint32_t height, FwShared* out) {
    if (!g || !g->warp.ready()) return fail("fw_resize before fw_init");
    { std::lock_guard<std::mutex> lk(g->m); latchLocked(nullptr, nullptr); }
    waitFor(g->lastSignal);  // GPU idle on our side before the old textures go
    g->warp.releaseFeature();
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
    in.depthInverted = false;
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
    ComPtr<IDXGISwapChain1> sc;
    CHECK(factory->CreateSwapChainForHwnd(g->queue.Get(), static_cast<HWND>(hwnd), &sd, nullptr, nullptr, &sc), "swap chain on the game window");
    factory->MakeWindowAssociation(static_cast<HWND>(hwnd), DXGI_MWA_NO_ALT_ENTER);  // GLFW owns fullscreen
    CHECK(sc.As(&g->swap), "IDXGISwapChain3");
    for (auto& a : g->presentAlloc)
        CHECK(g->device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&a)), "present allocator");
    CHECK(g->device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT, g->presentAlloc[0].Get(), nullptr, IID_PPV_ARGS(&g->presentList)), "present list");
    g->presentList->Close();
    logf("[fwbridge] presenting through D3D12, %ux%u, tearing %s", width, height, g->tearing ? "yes" : "no");
    return makePresentTexture(width, height, texHandle, texSize);
}

FW_API int fw_present_resize(uint32_t width, uint32_t height, void** texHandle, uint64_t* texSize) {
    if (!g || !g->swap) return fail("fw_present_resize before fw_present_init");
    waitFor(g->lastSignal);  // no copy may still read the old texture or back buffers
    CHECK(g->swap->ResizeBuffers(0, width, height, DXGI_FORMAT_UNKNOWN, g->tearing ? DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING : 0), "resize swap chain");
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
    g->presentList->ResourceBarrier(2, b);
    g->presentList->CopyResource(back.Get(), g->presentTex.Get());
    for (auto& x : b) std::swap(x.Transition.StateBefore, x.Transition.StateAfter);
    g->presentList->ResourceBarrier(2, b);
    CHECK(g->presentList->Close(), "present list close");

    g->queue->Wait(g->fence.Get(), waitValue);  // GL finished the frame
    ID3D12CommandList* lists[] = {g->presentList.Get()};
    g->queue->ExecuteCommandLists(1, lists);
    g->queue->Signal(g->fence.Get(), signalValue);  // GL may write the present texture again
    g->presentSlotValue[slot] = g->lastSignal = signalValue;
    const HRESULT hr = g->swap->Present(syncInterval, syncInterval == 0 && g->tearing ? DXGI_PRESENT_ALLOW_TEARING : 0);
    return FAILED(hr) ? fail("Present", hr) : 0;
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
    g->swap.Reset();
    if (g->presentHandle) CloseHandle(g->presentHandle);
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
