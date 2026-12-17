// FG0: can we run DLSS Frame Generation through Streamline loaded from the user's THE FINALS install, with no
// NVIDIA application id? A window shows a box moving across the screen with matching motion vectors, presented
// through D3D12. Runs FG off, then FG on, and checks that the present rate doubles.
//
// Usage: fwbridge_fg0.exe "<THE FINALS>\Engine\Plugins\Runtime\Nvidia\StreamlineCore\Binaries\ThirdParty\Win64"
#include <windows.h>
#include <d3d12.h>
#include <dxgi1_6.h>
#include <wrl/client.h>
#include <chrono>
#include <cstdio>
#include <string>

#include <sl.h>
#include <sl_consts.h>
#include <sl_dlss_g.h>
#include <sl_pcl.h>
#include <sl_reflex.h>

using Microsoft::WRL::ComPtr;

// sl.interposer.dll is loaded at run time from the given folder; these definitions satisfy the headers' helpers.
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
sl::Result slIsFeatureLoaded(sl::Feature f, bool& l) { return slFn<decltype(slIsFeatureLoaded)>("slIsFeatureLoaded")(f, l); }
}

constexpr UINT W = 1280, H = 720, kBuffers = 3;
static bool g_quit;

static LRESULT CALLBACK wndProc(HWND h, UINT m, WPARAM w, LPARAM l) {
    if (m == WM_DESTROY) g_quit = true;
    return DefWindowProcW(h, m, w, l);
}

#define CHECK(x) do { HRESULT hr__ = (x); if (FAILED(hr__)) { printf("%s failed 0x%08X\n", #x, (unsigned)hr__); return 1; } } while (0)
#define SLCHECK(x) do { sl::Result r__ = (x); if (r__ != sl::Result::eOk) { printf("%s failed: %d\n", #x, (int)r__); return 1; } } while (0)

static sl::float4x4 identity() {
    sl::float4x4 m;
    for (uint32_t i = 0; i < 4; ++i) m.setRow(i, sl::float4(i == 0, i == 1, i == 2, i == 3));
    return m;
}

int wmain(int argc, wchar_t** argv) {
    if (argc < 2) { printf("usage: fwbridge_fg0 <folder with sl.interposer.dll>\n"); return 2; }
    const std::wstring dir = argv[1];
    // shortcut: no signature check of sl.interposer.dll; a test that loads the user's own game install. Verify with
    // WinVerifyTrust before this goes into the mod.
    g_sl = LoadLibraryW((dir + L"\\sl.interposer.dll").c_str());
    if (!g_sl) { printf("cannot load sl.interposer.dll from %ls\n", dir.c_str()); return 1; }

    sl::Feature features[] = {sl::kFeatureReflex, sl::kFeaturePCL, sl::kFeatureDLSS_G};
    const wchar_t* paths[] = {dir.c_str()};
    wchar_t logDir[MAX_PATH];
    GetCurrentDirectoryW(MAX_PATH, logDir);
    sl::Preferences pref{};
    pref.pathsToPlugins = paths;
    pref.numPathsToPlugins = 1;
    pref.pathToLogsAndData = logDir;
    pref.logLevel = sl::LogLevel::eDefault;
    pref.featuresToLoad = features;
    pref.numFeaturesToLoad = _countof(features);
    pref.flags = sl::PreferenceFlags::eDisableCLStateTracking | sl::PreferenceFlags::eUseFrameBasedResourceTagging;  // no OTA downloads
    pref.engine = sl::EngineType::eCustom;  // no NVIDIA application id: this is the question FG0 answers
    pref.engineVersion = "1.0";
    pref.projectId = "6b1d2c3e-7f0a-4c55-9a1e-2f3b4c5d6e7f";
    pref.renderAPI = sl::RenderAPI::eD3D12;
    SLCHECK(slInit(pref, sl::kSDKVersion));

    // Device and factory from the interposer, so swap chain and queues are Streamline proxies.
    auto createFactory = slFn<decltype(CreateDXGIFactory2)>("CreateDXGIFactory2");
    auto createDevice = slFn<decltype(D3D12CreateDevice)>("D3D12CreateDevice");
    ComPtr<IDXGIFactory6> factory;
    CHECK(createFactory(0, IID_PPV_ARGS(&factory)));
    ComPtr<IDXGIAdapter1> adapter;
    CHECK(factory->EnumAdapterByGpuPreference(0, DXGI_GPU_PREFERENCE_HIGH_PERFORMANCE, IID_PPV_ARGS(&adapter)));
    ComPtr<ID3D12Device> device;
    CHECK(createDevice(adapter.Get(), D3D_FEATURE_LEVEL_12_0, IID_PPV_ARGS(&device)));
    SLCHECK(slSetD3DDevice(device.Get()));
    for (auto f : features) {
        bool loaded = false;
        slIsFeatureLoaded(f, loaded);
        printf("feature %u loaded: %s\n", f, loaded ? "yes" : "NO");
    }

    D3D12_COMMAND_QUEUE_DESC qd{D3D12_COMMAND_LIST_TYPE_DIRECT};
    ComPtr<ID3D12CommandQueue> queue;
    CHECK(device->CreateCommandQueue(&qd, IID_PPV_ARGS(&queue)));
    ComPtr<ID3D12CommandAllocator> alloc;
    CHECK(device->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&alloc)));
    ComPtr<ID3D12GraphicsCommandList> list;
    CHECK(device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT, alloc.Get(), nullptr, IID_PPV_ARGS(&list)));
    list->Close();
    ComPtr<ID3D12Fence> fence;
    CHECK(device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&fence)));
    HANDLE fenceEvent = CreateEventW(nullptr, FALSE, FALSE, nullptr);

    WNDCLASSW wc{0, wndProc, 0, 0, GetModuleHandleW(nullptr), nullptr, LoadCursor(nullptr, IDC_ARROW), nullptr, nullptr, L"fg0"};
    RegisterClassW(&wc);
    RECT rc{0, 0, (LONG)W, (LONG)H};
    AdjustWindowRect(&rc, WS_OVERLAPPEDWINDOW, FALSE);
    HWND hwnd = CreateWindowW(L"fg0", L"FG0", WS_OVERLAPPEDWINDOW | WS_VISIBLE, 100, 100, rc.right - rc.left, rc.bottom - rc.top, nullptr, nullptr, wc.hInstance, nullptr);

    DXGI_SWAP_CHAIN_DESC1 sd{};
    sd.Width = W;
    sd.Height = H;
    sd.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    sd.SampleDesc.Count = 1;
    sd.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    sd.BufferCount = kBuffers;
    sd.SwapEffect = DXGI_SWAP_EFFECT_FLIP_DISCARD;
    sd.Flags = DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING;
    ComPtr<IDXGISwapChain1> sc1;
    CHECK(factory->CreateSwapChainForHwnd(queue.Get(), hwnd, &sd, nullptr, nullptr, &sc1));
    ComPtr<IDXGISwapChain3> swap;
    CHECK(sc1.As(&swap));
    ComPtr<ID3D12Resource> back[kBuffers];
    for (UINT i = 0; i < kBuffers; ++i) CHECK(swap->GetBuffer(i, IID_PPV_ARGS(&back[i])));

    // Scene targets: HUD-less colour, motion vectors (pixels), depth (all far).
    D3D12_DESCRIPTOR_HEAP_DESC hd{D3D12_DESCRIPTOR_HEAP_TYPE_RTV, 3};
    ComPtr<ID3D12DescriptorHeap> rtvHeap;
    CHECK(device->CreateDescriptorHeap(&hd, IID_PPV_ARGS(&rtvHeap)));
    const UINT rtvStep = device->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_RTV);
    ComPtr<ID3D12Resource> color, mvec, depth;
    D3D12_CPU_DESCRIPTOR_HANDLE rtv[3];
    const DXGI_FORMAT formats[3] = {DXGI_FORMAT_R8G8B8A8_UNORM, DXGI_FORMAT_R16G16_FLOAT, DXGI_FORMAT_R32_FLOAT};
    ComPtr<ID3D12Resource>* targets[3] = {&color, &mvec, &depth};
    for (int i = 0; i < 3; ++i) {
        D3D12_HEAP_PROPERTIES heap{D3D12_HEAP_TYPE_DEFAULT};
        D3D12_RESOURCE_DESC rd{D3D12_RESOURCE_DIMENSION_TEXTURE2D, 0, W, H, 1, 1, formats[i], {1, 0}, D3D12_TEXTURE_LAYOUT_UNKNOWN, D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET};
        CHECK(device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_NONE, &rd, D3D12_RESOURCE_STATE_RENDER_TARGET, nullptr, IID_PPV_ARGS(&*targets[i])));
        rtv[i] = rtvHeap->GetCPUDescriptorHandleForHeapStart();
        rtv[i].ptr += i * rtvStep;
        device->CreateRenderTargetView(targets[i]->Get(), nullptr, rtv[i]);
    }

    sl::ViewportHandle viewport(0u);
    sl::ReflexOptions reflex{};
    reflex.mode = sl::ReflexMode::eLowLatency;
    SLCHECK(slReflexSetOptions(reflex));

    const float speed = 600.f;  // box speed, pixels per second
    uint32_t frame = 0;
    uint64_t fenceValue = 0;
    int phase = -1;  // -1 warm-up, 0 FG off, 1 FG on
    uint32_t appFrames = 0, shownFrames = 0;
    double rates[2][2] = {};
    auto t0 = std::chrono::steady_clock::now(), phaseStart = t0;
    float lastX = 0;
    sl::DLSSGState state{};

    while (!g_quit) {
        MSG msg;
        while (PeekMessageW(&msg, nullptr, 0, 0, PM_REMOVE)) { TranslateMessage(&msg); DispatchMessageW(&msg); }
        auto now = std::chrono::steady_clock::now();
        const double inPhase = std::chrono::duration<double>(now - phaseStart).count();
        if (inPhase > 3.0) {
            if (phase >= 0) {
                rates[phase][0] = appFrames / inPhase;
                rates[phase][1] = shownFrames / inPhase;
                printf("FG %-3s: %.0f rendered fps, %.0f presented fps, status 0x%X\n", phase ? "on" : "off", rates[phase][0], rates[phase][1], (unsigned)state.status);
            }
            if (++phase == 2) break;
            sl::DLSSGOptions o{};
            o.mode = phase == 1 ? sl::DLSSGMode::eOn : sl::DLSSGMode::eOff;
            o.numFramesToGenerate = 1;
            SLCHECK(slDLSSGSetOptions(viewport, o));
            appFrames = shownFrames = 0;
            phaseStart = now;
        }

        sl::FrameToken* token{};
        SLCHECK(slGetNewFrameToken(token, &frame));
        slReflexSleep(*token);
        slPCLSetMarker(sl::PCLMarker::eSimulationStart, *token);
        const float x = std::fmod(float(std::chrono::duration<double>(now - t0).count()) * speed, float(W - 200));
        const float dx = x - lastX;
        lastX = x;
        slPCLSetMarker(sl::PCLMarker::eSimulationEnd, *token);
        slPCLSetMarker(sl::PCLMarker::eRenderSubmitStart, *token);

        sl::Constants c{};
        c.cameraViewToClip = c.clipToCameraView = c.clipToLensClip = c.clipToPrevClip = c.prevClipToClip = identity();
        c.jitterOffset = {0, 0};
        c.mvecScale = {1.f / W, 1.f / H};  // motion vectors are in pixels
        c.cameraPinholeOffset = {0, 0};
        c.cameraPos = {0, 0, 0};
        c.cameraUp = {0, 1, 0};
        c.cameraRight = {1, 0, 0};
        c.cameraFwd = {0, 0, 1};
        c.cameraNear = 0.1f;
        c.cameraFar = 1000.f;
        c.cameraFOV = 1.0f;
        c.cameraAspectRatio = float(W) / H;
        c.motionVectorsInvalidValue = 0;
        c.depthInverted = sl::Boolean::eFalse;
        c.cameraMotionIncluded = sl::Boolean::eTrue;
        c.motionVectors3D = sl::Boolean::eFalse;
        c.reset = frame == 0 || dx < 0 ? sl::Boolean::eTrue : sl::Boolean::eFalse;  // the box wraps around: no motion to track
        SLCHECK(slSetConstants(c, *token, viewport));

        const UINT bb = swap->GetCurrentBackBufferIndex();  // DLSS-G requires this every frame
        alloc->Reset();
        list->Reset(alloc.Get(), nullptr);
        const FLOAT bg[4] = {0.1f, 0.12f, 0.15f, 1}, box[4] = {0.9f, 0.6f, 0.2f, 1}, zero[4] = {}, far1[4] = {1, 0, 0, 0};
        const FLOAT motion[4] = {-dx, 0, 0, 0};  // current pixel to where it was last frame
        D3D12_RECT r{LONG(x) + 100, 260, LONG(x) + 300, 460};
        list->ClearRenderTargetView(rtv[0], bg, 0, nullptr);
        list->ClearRenderTargetView(rtv[0], box, 1, &r);
        list->ClearRenderTargetView(rtv[1], zero, 0, nullptr);
        list->ClearRenderTargetView(rtv[1], motion, 1, &r);
        list->ClearRenderTargetView(rtv[2], far1, 0, nullptr);

        sl::Extent ext{0, 0, W, H};
        sl::Resource rColor(sl::ResourceType::eTex2d, color.Get(), D3D12_RESOURCE_STATE_RENDER_TARGET);
        sl::Resource rMvec(sl::ResourceType::eTex2d, mvec.Get(), D3D12_RESOURCE_STATE_RENDER_TARGET);
        sl::Resource rDepth(sl::ResourceType::eTex2d, depth.Get(), D3D12_RESOURCE_STATE_RENDER_TARGET);
        sl::ResourceTag tags[] = {
            {&rDepth, sl::kBufferTypeDepth, sl::ResourceLifecycle::eOnlyValidNow, &ext},
            {&rMvec, sl::kBufferTypeMotionVectors, sl::ResourceLifecycle::eOnlyValidNow, &ext},
            {&rColor, sl::kBufferTypeHUDLessColor, sl::ResourceLifecycle::eOnlyValidNow, &ext},
        };
        SLCHECK(slSetTagForFrame(*token, viewport, tags, _countof(tags), list.Get()));

        D3D12_RESOURCE_BARRIER b[2]{};
        b[0].Transition = {color.Get(), D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES, D3D12_RESOURCE_STATE_RENDER_TARGET, D3D12_RESOURCE_STATE_COPY_SOURCE};
        b[1].Transition = {back[bb].Get(), D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES, D3D12_RESOURCE_STATE_PRESENT, D3D12_RESOURCE_STATE_COPY_DEST};
        list->ResourceBarrier(2, b);
        list->CopyResource(back[bb].Get(), color.Get());
        for (auto& x2 : b) std::swap(x2.Transition.StateBefore, x2.Transition.StateAfter);
        list->ResourceBarrier(2, b);
        list->Close();
        ID3D12CommandList* lists[] = {list.Get()};
        queue->ExecuteCommandLists(1, lists);
        slPCLSetMarker(sl::PCLMarker::eRenderSubmitEnd, *token);

        slPCLSetMarker(sl::PCLMarker::ePresentStart, *token);
        CHECK(swap->Present(0, DXGI_PRESENT_ALLOW_TEARING));
        slPCLSetMarker(sl::PCLMarker::ePresentEnd, *token);

        // shortcut: wait for the GPU every frame; fine for a pass/fail test, not for pacing.
        queue->Signal(fence.Get(), ++fenceValue);
        fence->SetEventOnCompletion(fenceValue, fenceEvent);
        WaitForSingleObject(fenceEvent, INFINITE);

        slDLSSGGetState(viewport, state, nullptr);
        shownFrames += phase == 1 ? state.numFramesActuallyPresented : 1;
        ++appFrames;
        ++frame;
    }

    sl::DLSSGOptions off{};
    slDLSSGSetOptions(viewport, off);
    slShutdown();
    const double ratio = rates[1][0] > 0 ? rates[1][1] / rates[1][0] : 0;
    printf("FG on presents %.2f frames per rendered frame\n", ratio);
    const bool pass = ratio > 1.8 && state.status == sl::DLSSGStatus::eOk;
    printf("FG0 RESULT: %s\n", pass ? "PASS" : "FAIL");
    return pass ? 0 : 1;
}
