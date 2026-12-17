# Minecraft Frame Warp bridge: technical design

Status: milestones 0-2 done; milestone 3 working with Complementary Unbound, non-blocking warp at no measurable fps cost (2026-12-17). Results in 2.3c-2.3e.
Target: Minecraft Java 26.1.x on Fabric, Sodium 0.9.1 + Iris 1.11.2 (their 26.1.2 builds), Complementary Unbound (+ Better Voxels), RTX 4070 Ti, Windows.
26.1 renders with OpenGL only (Vulkan arrived experimental in 26.2, default in 26.4), so this design hooks OpenGL. Moving past 26.1 later means re-doing the sharing in section 2.1 for Vulkan, which is simpler (Vulkan has direct external-memory import of D3D12 resources).
26.1 runs on Java 25, so the FFM API below is available.
Single player only. NVIDIA's `nvngx_latewarp.dll` is never shipped: the mod loads it from a path the user sets (their own THE FINALS install).

## 1. Shape of the thing

Two parts:

| Part | Language | Job |
|---|---|---|
| `framewarp` Fabric mod | Java + Mixin | Hooks the frame, owns the GL textures, calls the native lib, re-samples the mouse late |
| `fwbridge.dll` | C++ (D3D12) | Creates a D3D12 device, shares textures with GL, wraps NGX Latewarp using `latewarp.h/.cpp` (MIT; take the newer copy from reflex2-framewarp-reshade, see section 6) |

Java calls the DLL through the FFM API (`java.lang.foreign`, final since Java 22; 26.1 runs on Java 25). That needs only a plain C ABI from the DLL, with no JNI glue.

C API: built, see `bridge/src/fwbridge.h` (`fw_init`, `fw_resize`, `fw_warp`, `fw_shutdown`, `fw_status`). One shared D3D12 fence carries both directions: GL signals value N after writing, the bridge waits N, warps, signals N+1, GL waits N+1.

Conventions the bridge handles, so the Java side passes Minecraft's values untouched:
- Matrices are JOML's `Matrix4f.get(float[])` layout (column-major, GL clip space). The bytes already equal the wrapper's row-major row-vector form; the bridge only remaps clip space (y flipped because GL rows are bottom-up, z from [-1,1] to [0,1]).
- Depth is GL window depth (0 near, 1 far), not reversed.

## 2. Per-frame data flow

```
GL (Minecraft)                          D3D12 (fwbridge.dll)
--------------                          --------------------
render world (Iris pipeline)
copy color+depth -> shared textures
glSignalSemaphoreEXT(gl_done) --------> queue->Wait(gl_done fence)
late mouse sample (2.3)                 record Latewarp(color, depth, rendered cam)
fw_warp(..., newest_view) ------------> write MatrixBuffer = newest cam
                                        ExecuteCommandLists, Signal(warp_done)
glWaitSemaphoreEXT(warp_done) <--------
blit warped output -> back buffer
draw HUD (unwarped)
SwapBuffers
```

### 2.1 Texture sharing (GL <-> D3D12)

- D3D12 creates color, depth-as-R32F, and UAV output textures with `D3D12_HEAP_FLAG_SHARED`, exports NT handles.
- GL imports them with `GL_EXT_memory_object_win32` (`glImportMemoryWin32HandleEXT` + `glTexStorageMem2DEXT`). NVIDIA drivers support this.
- Sync with a shared `ID3D12Fence` imported into GL via `GL_EXT_semaphore_win32` (`glImportSemaphoreWin32HandleEXT`, D3D12 fence handle type).
- Pick the D3D12 adapter whose LUID matches `GL_DEVICE_LUID_EXT`. Wrong adapter = import fails.
- Depth: GL depth formats can't be shared cleanly. Copy depth into an R32F color texture with a tiny GL shader pass (one fullscreen triangle). Cheap.
- After the NGX call, rebind descriptor heaps (NGX replaces them). We own the command list, so this is one line in the wrapper.

### 2.2 Where to hook in Minecraft (Mixins)

| Hook | Target | What |
|---|---|---|
| A | `GameRenderer.render`, after `renderLevel`, before GUI | Copy color+depth, signal, late mouse sample, `fw_warp`, wait, blit |
| B | `GameRenderer.renderLevel` start | Store the view and projection matrices the frame is rendered with |
| C | `Mouse`/`MouseHandler.turnPlayer` | Reuse for the late sample (2.3) |

Exact class and method names depend on the MC version and mappings. Confirm them against the target version before writing Mixins.

### 2.3b Result of the first pass, and what to change

The late sample is taken on the CPU right after the world's GL commands are issued, so it only gains the CPU time the world takes to submit (a few ms). That is why the correction is small:
- Uncapped (CPU-bound, ~500 fps): frames are 2 ms long, nothing to gain.
- FPS cap: Minecraft sleeps after present and samples input at the start of the next frame, so input is already fresh. Gain is still only the submit time.
- GPU-bound (shaders): this is where latency piles up, because the GPU executes the world long after the CPU recorded it. The current code samples on the CPU before the GPU has even started, so it gains almost nothing there either.

Fix (2.3b): after recording the world, put a GL fence sync, and right before the warp have the CPU wait (`glClientWaitSync`) until the GPU has nearly finished the world, then sample the mouse and submit the warp. That moves the sample to the moment the GPU is about to warp, which is what NVIDIA's Streamline plugin does by holding the queue. Cost: the CPU stops running ahead, so FPS can drop when GPU-bound. Measure both. Note the mouse callbacks run immediately on the game thread (`Minecraft.execute` does not queue there), so the late movement is read from `MouseHandler.accumulatedDX/DY`.

### 2.3c Results with GPU wait + Iris + Complementary Unbound r5.10.1 (2026-12-17)

- Built: GPU wait (`glFenceSync` + `glClientWaitSync`, 100 ms cap) before the late sample; hand mask as a 4th shared texture (R8, `Latewarp.NoWarpMask`). Bridge round trip passes a 5th case (everything masked, turn, nothing moves).
- Sodium 0.9.4 declares `breaks iris <=1.11.4`, so the dev setup pins Sodium 0.9.2 with Iris 1.11.4+26.1.
- Iris finishes the frame (composite + final, hand included) inside `LevelRenderer.renderLevel`, so the existing hook already sees the final image. Main depth is the pack's depthtex0.
- Log at ~85-135 fps: late correction 1.0-1.7 deg per frame (up from 0.05 without the GPU wait), GPU wait ~4 ms. So the warp now covers the last ~4 ms of mouse movement: a latency cut of a few ms at this frame rate.
- User: no tighter feel; edge strip visible only when looking for it; water looked delayed.
- Water bug: Iris order is copy no-hand depth (depthtex2), draw solid hand, copy no-translucent depth (depthtex1), draw water/glass. The first mask compared depthtex0 with depthtex2, which marks water and glass too, so they did not warp. Fixed to depthtex1 vs depthtex2 (solid hand only). Translucent held items are not masked.
- FPS cost of the GPU wait (second run, same spot): warp off 219-226 fps, warp on 151-189 fps, about 20-30% fewer frames, while about half the frames were not even warped (next point). The wait removes the CPU/GPU overlap.
- Skipped frames: Iris moves view bobbing out of the projection into `cameraState.viewRotationMatrix`, so rebuilding the camera from yaw/pitch did not match it while walking and the warp skipped ~50% of frames. Fixed: target = rendered * R(old yaw/pitch) * R(new yaw/pitch)^-1, which keeps the bobbing. Only third person is skipped now.
- Expectation, stated plainly: the saving is roughly the GPU time of one frame. At 100+ fps that is a few ms and hard to feel. Frame Warp earns its keep at low base frame rates (30-60 fps), where a frame is 15-30 ms.

### 2.3d Heavy-settings result and the next design (2026-12-17)

- Heavy settings: warp off ~60-78 fps, on ~45-71 fps. Late correction 1.7-3.4 deg per frame, GPU wait 11-14 ms. User: "feels a ton tighter", but 60 -> 45 fps.
- Cost cause: the render thread blocks until the GPU finishes the world, then has to do the rest of the frame and start the next one while the GPU sits idle. That bubble is the lost fps.
- Next design (what NVIDIA's plugin does, warp-lab README): warp frame N with the camera of frame N+1, latched without blocking.
  - Bridge records the warp reading `Latewarp.MatrixBuffer` (upload heap, ring of 3) and makes the D3D12 queue wait on a second, CPU-signalled fence before it.
  - Java, at the start of frame N+1 right after `MouseHandler.handleAccumulatedMovement` (Minecraft's own input step), takes the player's new yaw/pitch, has the bridge write frame N's matrix buffer and signal that fence. No extra `glfwPollEvents`, no sensitivity maths, no CPU wait.
  - Safety: a bridge watchdog latches "no warp" if the CPU signal does not come within ~50 ms, so a stalled game can never hang the GPU (TDR).
  - Risk to verify: `SwapBuffers` for frame N must not block until frame N's GPU work is done, or the latch at N+1 never comes (the watchdog then shows up as frozen-camera warps in the log).

### 2.3e Non-blocking version, built (2026-12-17)

- Bridge API is now `fw_warp_begin` (queue the warp, return at once) + `fw_warp_latch` (target camera, lets it run) + `fw_latch_timeouts`. The old blocking `fw_warp` is gone.
- Camera goes through `Latewarp.MatrixBuffer` (upload heap, ring of 3, persistently mapped). The D3D12 queue waits on the GL fence and on a CPU-signalled `cpuFence`; `fw_warp_latch` writes the buffer, then signals.
- Watchdog thread releases an un-latched warp unwarped after 50 ms. An un-latched warp is also released by the next `fw_warp_begin`, `fw_resize` and `fw_shutdown`, so nothing can wait forever.
- Round-trip test (6 cases) passes, including "turn, never latched" (watchdog fires once, image unmoved). This also covers the matrix-buffer route end to end.
- Mod: `GameRendererMixin` queues at world end (no CPU wait, `glFlush` instead); `MinecraftMixin` latches right after `MouseHandler.handleAccumulatedMovement` in `runTick`, using the player's yaw/pitch. The extra `glfwPollEvents`, the sensitivity maths and `MouseHandlerAccessor` are gone. Passengers and third person are released unwarped.
- Log line: fps, frames not warped, latched, released by the watchdog, avg late turn. The watchdog count is the check for the SwapBuffers risk in 2.3d.

Result, same heavy settings: warp on 54-60 fps, warp off 55-61 fps, so the cost is gone (was 60 -> 45). Watchdog released 0 frames while on (1 at a toggle), so SwapBuffers does not wait for the frame and the 2.3d risk did not happen. Late correction 1.0-2.5 deg per frame, about the same as the blocking version. User: same tighter feel as before.

### 2.3f Measured input latency (2026-12-17)

- LatencyMeter: input poll (runTick HEAD) to GPU completion of the displayed frame (GL timestamp query at GlDevice.presentFrame HEAD, GPU clock mapped to System.nanoTime once a second). Warp on uses the poll of the next frame, whose camera the warp latched. Excludes mouse/USB, the wait for the next poll and the display, which are the same either way.
- Overlay top-right (F9 hides): fps, avg and worst latency per mode, saving. Also in the 5 s log line.
- First run, Complementary Unbound, heavy settings, ~60-75 fps: warp off 36-48 ms, warp on 23-34 ms, about 12-14 ms saved (~30%), roughly one frame interval, which is what latching the next frame's camera should give.
- Better Voxels (path traced) reported by the user to work well; not measured yet.

### 2.3 Late mouse sampling (the whole point)

Done wrong, there is no latency win. Plan:

1. Right before `fw_warp`, call `glfwPollEvents()` and Minecraft's own `turnPlayer()` once more. This applies the newest mouse delta to the player's yaw/pitch through the game's normal path (sensitivity, smoothing, raw input all respected).
2. Build `newest_view` from the updated yaw/pitch with the same camera code that built `rendered_view`.
3. The next frame then renders from that same rotation, so the warp and the game never disagree and the mouse is never applied twice.

Risk: an extra `glfwPollEvents` mid-frame may run key and window callbacks early. If it does, switch to a native raw-input thread (`WM_INPUT`) in the DLL that only accumulates mouse deltas, with Java reading and zeroing the counter at that point.

Measure it: log the time from late sample to `SwapBuffers`. If it is not clearly shorter than a full frame, the design is not paying off.

### 2.4 Hand and HUD

- HUD: always drawn after the warp, so it never moves. Free with hook A.
- First-person hand:
  - Vanilla/Sodium (no shaders): the hand renders after the world with its own depth clear. Capture before the hand pass, warp, then let the hand draw on top. No mask needed.
  - Iris + Complementary: the pack composites the hand into its final image, so it is inside the color we warp. Try first: exclude everything closer than a depth threshold, as the Cyberpunk mod does for its gun (0.75 m default there), passed via `Latewarp.NoWarpMask`. No Iris internals needed. If that cuts into nearby blocks or misses the hand: Iris exposes `depthtex0` (with hand) and `depthtex2` (without hand). Where they differ = hand. Feed that as Latewarp's exclusion mask. This needs a Mixin into Iris internals (its render targets), which can break on Iris updates. Isolate it in one class.

### 2.5 Matrices and TAA jitter

Complementary uses TAA with per-frame projection jitter. Latewarp needs the unjittered projection, or the warp shimmers. Read the projection before Iris applies jitter, or remove the known jitter offset. Check this in milestone 3.

## 3. Milestones

Each has an exit check. Stop at any one that fails.

| # | Goal | Exit check |
|---|---|---|
| 0 | Build and run reflex2-warp-lab with your THE FINALS DLL | Warp visibly tracks the mouse. You find the effect worth the work |
| 1 | `fwbridge.dll` + a test: share textures GL to D3D12 and back, with fences | **Done 2026-12-17.** `bridge/bin/fwbridge_roundtrip.exe` (C++ GL test, Java comes in milestone 2) passes: no turn, 5° turn right, 5° look up and 0.5 m sidestep all land within 0 px of the expected spot on the RTX 4070 Ti |
| 2 | Vanilla Fabric + Sodium, no shaders. Hooks A-C, hand drawn after warp | **First pass done 2026-12-17** (`mod/`). Runs at 400-650 fps uncapped, 0 failures, resize works, no visible smearing. Late correction is small: about 0.05 deg per frame uncapped, 0.15-0.4 deg at ~23 fps. Felt "slightly tighter". See 2.3b for why it is small |
| 3 | Iris + Complementary Unbound. Hand mask, unjittered projection | No hand smearing, no TAA shimmer from the warp |
| 4 | Add DLSS (RenderFlow or own DLSS SR in the same D3D12 device) | Both work in one frame without two bridges fighting |
| - | Frame Generation | Out of scope. NVIDIA treats it as incompatible with Frame Warp |

## 4. Known limits (from the runtime, not fixable here)

- Revealed screen edges keep old pixels with a dither on fast turns.
- Mobs and moving blocks warp as if static (motion vectors are ignored).
- Mouse clicks are not faster; only camera rotation is.
- D3D12 only, so every frame pays a GL to D3D12 handoff (two fence waits, one copy). Should be well under 1 ms on a 4070 Ti, but measure it in milestone 1.

## 5. Open questions before coding

- Version settled: 26.1.x, OpenGL, Java 25. Still to confirm: exact hook class/method names in 26.1 and which mappings the Fabric toolchain uses for it.
- Pin Sodium and Iris to exact versions: section 2.4 mixes into Iris internals, and an Iris/Sodium update can break it.
- RenderFlow Enhanced is NeoForge-only. On Fabric, DLSS in milestone 4 likely means calling DLSS SR from `fwbridge.dll` ourselves, since we already have a D3D12 device and shared textures.
- Does Better Voxels change the depth or hand buffers Complementary writes? Check in milestone 3.

## 6. What to take from the Cyberpunk mod (chasmlol/reflex2-framewarp-reshade, v0.6.0, MIT)

Most of that mod is Cyberpunk-specific (memory pattern hooks, HUD shader patching, raw-input hijacking, a version check pinned to game 2.51). Minecraft doesn't need any of that, because a mod can read the camera and draw the HUD directly. What carries over:

- **The wrapper, `src/latewarp.h/.cpp`.** Newer than the warp-lab copy. It already takes `Latewarp.Backbuffer`, `Latewarp.UIColorAlpha`, `Latewarp.NoWarpMask`, `Latewarp.MatrixBuffer`, `Latewarp.DepthInverted` and `Latewarp.FrameID`. Motion vectors are passed as null. It re-creates the feature on resize. Init: `NVSDK_NGX_D3D12_Init` with NVIDIA's public sample app id `231313132`. In our case we are the only NGX user, so we also call shutdown, unlike the Cyberpunk copy.
- **Matrix buffer layout:** 32 floats, `M = inverse(VP_newest) * VP_rendered`, then `inverse(M)`. Its `buildMatrixBuffer` is pure math and lifts as-is. So `fw_warp` should hand over the view and projection matrices and let C++ build the buffer.
- **Minecraft's depth is not reversed-Z.** Set `Latewarp.DepthInverted` to false.
- **DLL source and version:** `Engine\Plugins\Runtime\Nvidia\StreamlineCore\Binaries\ThirdParty\Win64\nvngx_latewarp.dll` in THE FINALS (Steam app 2073850). Tested: 310.7.0. Check the file's SHA-256 against the value in their `docs/manual-install.md` and refuse unknown versions with a clear message.
- **Build deps:** NGX headers and `nvsdk_ngx_d.lib` come from NVIDIA Streamline v2.12.0 `external/ngx-sdk` (Git LFS). Their `scripts/fetch-deps.bat` shows the clone.
- **`ngx_compat.cpp`:** pins loaded NGX DLLs until exit to avoid a DLSS startup crash. Keep for milestone 4, when DLSS shares the process.
- **Pacing rule:** never sleep inside the warp or before present. Do any FPS capping before the frame's input is read.

Their documented lessons that apply here:

- Edge smear on fast turns. Mitigation: higher base FPS; they also offer an edge blur option.
- "Draw ahead" (predicting further than the newest input) overshoots when you stop turning. Don't predict at first: warp only to the last real mouse input.
- Their replay test found the warp covered about a third of a turn at draw-ahead 1.0, and called that prediction error, not latency reduction. Our milestone 2 latency log must separate the two: measure late-sample-to-present time, not how much the image moved.
- Their `GetRawInputData` relay exists because they can't change the game. We can call Minecraft's own mouse code (section 2.3), and we know the exact sensitivity, so their learned radians-per-count is not needed.
- RTSS and OBS can conflict with extra presents. Only relevant if we ever add generated frames.

## 7. Native DLSS Frame Generation (plan, 2026-12-17)

Goal: DLSS-G 2x the way games integrate it (Streamline, D3D12), with Frame Warp applied to every presented frame, generated ones included, so camera turns update at the output rate.

What THE FINALS ships next to the warp DLL (StreamlineCore/.../Win64): `sl.interposer.dll`, `sl.common.dll`, `sl.dlss_g.dll` + `nvngx_dlssg.dll`, `sl.reflex.dll`, `sl.pcl.dll`, `sl.latewarp.dll`. Same rule as before: load from the user's install, never ship. Headers: public Streamline SDK (MIT).

Milestones, each with a pass/fail check:
- FG0 standalone: a test app (like `roundtrip`) owns a D3D12 swap chain, loads Streamline from THE FINALS' folder, turns on Reflex + DLSS-G, presents a moving test scene. Pass: Streamline reports DLSS-G active and the present rate doubles. Risk to settle here: whether `slInit` accepts us without an NVIDIA-issued application id, and whether the plugins load from another folder.
- FG1 present path: the bridge creates a D3D12 swap chain on Minecraft's window; GL no longer calls SwapBuffers, it hands the finished frame over as a shared texture. Pass: game looks and paces the same, FG off.
- FG2 inputs: camera-only motion vectors from depth + matrices (same maths as the warp), depth, HUD-less colour (already captured), HUD drawn into its own texture with alpha, Reflex/PCL markers around sim, render and present. Pass: FG on, HUD does not ghost.
- FG3 warp on generated frames: run the warp on each output frame with the newest camera (sl.latewarp or our wrapper). Pass: overlay latency for camera turns no worse than FG off.

FG0 result (2026-12-17): PASS. `bridge/test/fg0.cpp` loads `sl.interposer.dll` from THE FINALS' folder at run time (headers only from the SDK), `EngineType::eCustom` + a project GUID, no NVIDIA application id. Streamline verified NVIDIA's signatures on the plugins, loaded the PRODUCTION Reflex, PCL and DLSS-G plugins, status 0x0. Trivial scene: FG off 1246 fps, FG on 605 rendered / 1181 presented = 1.95x. Not checked: how the generated frames look (only counted).

FG1 result (2026-12-17): PASS. With `-Dframewarp.d3dPresent=true` (on in runClient) the bridge creates a flip-model swap chain on Minecraft's GLFW window at the first world frame; GL blits the finished frame (HUD included) upside down into a shared texture, the bridge copies it to the back buffer and presents; `GlDevice.presentFrame` is cancelled. User: looks and runs the same. Log: 55-84 fps, latency in the same range as GL present. The title screen before the first world still presents through GL. Not separately confirmed: resize, F11, vsync toggle.

FG2 result (2026-12-17): PASS. In game, Complementary Unbound: about 50-68 real fps, the overlay's shown fps doubled, user: "feels awesome". Streamline (manual hooking: native device, proxy queue and swap chain; frame-based tagging) gets depth, camera-only motion vectors from depth and last frame's camera (zero on the Iris hand mask), and the HUD-less image each frame, tagged eOnlyValidNow on the present list; Reflex low latency with PCL markers at runTick, after input, and around present. F7 toggles, off in menus. First run failed silently because `eUseFrameBasedResourceTagging` was missing (Streamline rejected every tag). Not done yet: HUD on its own layer, warping generated frames (FG3).

Known limits: no per-object motion vectors (mobs, water, particles, leaves rely on optical flow and may smear); clicks and movement still get FG's delay; NVIDIA does not support FG + warp officially.

### FG3 (shelved 2026-12-17, branch `experiment/fg3-warp-generated`)
Tried warping every presented image, generated ones included: the bridge reads raw mouse input on its own thread and feeds Minecraft from it, and a hook on the native swap chain's Present warps each image to the newest input. What we learned:
- DLSS-G presents from its own queue on its own thread. Work on the back buffer must go on that queue (caught from the native factory's CreateSwapChain call); on the game's queue it raced DLSS-G and reset the driver.
- Windows keeps one raw-mouse target per process; GLFW takes it back on every cursor grab, so an own input thread must re-register.
- Cameras matched to images by order were right (camera ~24-32 ms old, ~2 queued at real images), but the warp overshot on stops and juddered on slow turns; generated images were warped ~25% more than real ones. The camera assumed for a generated image (halfway between real frames) is unverified.
- The HUD can only be masked on generated images (no HUD-free version exists), and Frame Warp leaves a dithered edge around masked areas: visible on the crosshair and hotbar.
Verdict: worse than FG2 (frame generation plus the warp on real frames only), which stays the default. Revisit only with the HUD on its own layer and a frame-capture test that measures the generated images' camera.
