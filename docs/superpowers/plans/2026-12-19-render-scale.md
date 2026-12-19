# Render Scale Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A Render Scale setting that renders the world (any shader pack, or none) at 85-50% and upscales it to the window with FSR 1 before the GUI, so heavy packs run faster.

**Architecture:** `GameRenderer.mainRenderTarget` is resized to the scaled size (Iris follows it). A mod-owned full-size display target receives the FSR 1 (EASU then RCAS) upscale at the before-GUI hook; the `mainRenderTarget` field is swapped to it for the GUI and present, and swapped back at frame start.

**Tech Stack:** Java 25 / Fabric / Mixin, Minecraft 26.3 (`com.mojang.renderpearl`, GL45 via LWJGL), Iris 1.12.3, GLSL port of AMD FSR 1.

**Spec:** `docs/superpowers/specs/2026-12-19-render-scale-upscaling-design.md`

## Global Constraints

- Render Scale values: Off | 85% | 77% | 67% | 59% | 50%. Sharpness 0-100%, default 50%. Default Render Scale: Off.
- Off (100%) is today's path exactly: no display target, no field swap, no resize change.
- Must work with the D3D12 bridge unavailable (GL present path) and in both public and personal jars.
- HUD/GUI/item cursor at native resolution; the hand is upscaled with the world.
- FSR 1 shader is AMD MIT source: keep AMD's copyright header in the GLSL file; license notice already ships in `META-INF/AMD-FidelityFX-LICENSE.md`.
- No unit-test framework exists in `mod/` and none is added: verification is the dev client (`./gradlew.bat runClient`) with log lines, plus the `RenderScale.selfCheck()` asserts below. Unattended runs use `--args=--quickPlaySingleplayer=fwtest` on a copy of `run/saves/New World`.

## Review Focus

- Window resize (and fullscreen toggle) while scaled: world target, display target, Iris targets and FrameGen textures all follow; no stretched or stale frame. (Task 3 and Task 7 test.)
- Opening a menu with the world blurred behind it, and screens with no world (title screen): no black frame, no crash. (Task 3 test.)
- Changing Render Scale live several times in a row, including back to Off: no leaked targets, Off afterwards renders identically to before. (Task 6 test.)
- Odd window sizes (e.g. 1366x768 at 59%): scaled size never 0 and rounding consistent between Java and the shader constants. (Task 2 self-check.)
- Screenshots (F2) while scaled: either full-res with GUI-free world, or documented as low-res. (Task 7.)

---

### Task 1: Spike: prove Iris renders at the scaled main target size (gate)

**Files:**
- Create (throwaway, deleted at end of task): `mod/src/main/java/dev/framewarp/mixin/SpikeResizeMixin.java`

- [ ] **Step 1:** Mixin on `GameRenderer.resize(int,int)` `@ModifyArgs` scaling width/height by `Float.parseFloat(System.getProperty("framewarp.spikeScale","1"))` for the `mainRenderTarget.resize`, `hud3DTarget.resize`, `levelRenderer.resize` calls; also trigger one resize after world load. Register in `framewarp.mixins.json`.
- [ ] **Step 2:** Run unattended twice with Rethinking Voxels: `-Dframewarp.spikeScale=1` and `0.5` (add as `property` in `build.gradle` runs.client temporarily). Log `main.width x height` and Iris colortex0 size (via `IrisHook`'s targets) once, and the 5 s fps line.
- [ ] **Step 3: Gate.** Pass = at 0.5 Iris targets are half size and fps rises clearly (expect >1.5x). Fail = stop, report to the user, revise the spec (Iris mixin feeding scaled size). The image at 0.5 may be wrong/cropped in the spike; ignore.
- [ ] **Step 4:** Delete the spike mixin and property; note the measured fps in the spec's Intent section. Commit the spec note only.

### Task 2: Config and scale math

**Files:**
- Modify: `mod/src/main/java/dev/framewarp/Config.java`
- Create: `mod/src/main/java/dev/framewarp/RenderScale.java`

**Interfaces:**
- Produces: `Config.renderScale` (int percent, one of 100,85,77,67,59,50; property `renderScale`, default 100), `Config.upscaleSharpness` (int 0-100, property `upscaleSharpness`, default 50). `RenderScale.PERCENTS = {100,85,77,67,59,50}`; `static int scaled(int full)` = `max(1, round(full * Config.renderScale / 100f))`; `static boolean on()` = `Config.renderScale < 100`; `static void selfCheck()`.

- [ ] **Step 1:** Write `selfCheck()` asserting: `scaled` at 100% returns input; 1366 at 59% -> 806, 768 at 59% -> 453; 1 at 50% -> 1; out-of-list config values load as 100. Throws `IllegalStateException` with the failing case.
- [ ] **Step 2:** Implement the fields (load/save beside `itemCursor`, clamp unknown percents to 100) and `RenderScale`. Call `selfCheck()` from the mod initializer only when `FabricLoader.getInstance().isDevelopmentEnvironment()`.
- [ ] **Step 3:** `./gradlew.bat build`, then a dev-client start: no exception from `selfCheck`.
- [ ] **Step 4:** Commit.

### Task 3: Display target, field swap, resize (plain bilinear upscale)

**Files:**
- Modify: `RenderScale.java`
- Create: `mod/src/main/java/dev/framewarp/mixin/GameRendererAccessor.java` (`@Accessor @Mutable` setter for `mainRenderTarget`)
- Modify: `mod/src/main/java/dev/framewarp/mixin/GameRendererMixin.java`, `framewarp.mixins.json`

**Interfaces:**
- Consumes: Task 2.
- Produces: `RenderScale.worldTarget()` / `displayTarget()` (`RenderTarget`, display null when off); `RenderScale.beforeGui()` (upscale + swap to display; no-op when off or `!shouldRenderLevel`); `RenderScale.frameStart()` (swap back to world); `RenderScale.onResize(int fullW, int fullH)`; `RenderScale.apply()` (re-runs resize with current window size, used by settings).

- [ ] **Step 1:** Resize mixin on `GameRenderer.resize`: when `on()`, main/hud3D/levelRenderer get `scaled(w/h)`; display target (a `MainTarget`-style color+depth target) created/resized to full size; when off, destroy the display target.
- [ ] **Step 2:** Inject `RenderScale.beforeGui()` in `GameRenderer.render` **before** the `clearDepthTexture(mainRenderTarget.getDepthTexture())` call (so the GUI clears the display depth), and before `FrameGen.onBeforeGui()`. For now: `glBlitNamedFramebuffer` world color -> display color with `GL_LINEAR`, then swap the field. `frameStart()` at the head of `GameRenderer.render`.
- [ ] **Step 3:** Run at 77% without a pack and with Rethinking Voxels, bridge on and with `-Dframewarp.d3dPresent=false`: world fills the window (soft), HUD crisp, no error lines. Then: resize window, toggle fullscreen, open inventory/pause menu over the world, return to title screen. Expected: no black/stretched frames, no crash.
- [ ] **Step 4:** Commit.

### Task 4: FSR 1 upscale (EASU + RCAS)

**Files:**
- Create: `mod/src/main/resources/assets/framewarp/shaders/fsr1_easu.frag`, `fsr1_rcas.frag` (GLSL 4.5 ports from `bridge/deps/ffx/Kits/FidelityFX/upscalers/fsr3/include/gpu/fsr1/ffx_fsr1.h`, FP32 path, AMD header kept)
- Create: `mod/src/main/java/dev/framewarp/Fsr1.java`
- Modify: `RenderScale.java`

**Interfaces:**
- Consumes: `FrameWarp.fullscreenPass`-style fullscreen triangle (reuse its VAO/approach).
- Produces: `Fsr1.upscale(int srcTex, int srcW, int srcH, int dstFbo, int dstW, int dstH, float sharpness01)`; RCAS `sharpness` in stops = `(1 - sharpness01) * 2` (0 = sharpest, per FsrRcasCon).

- [ ] **Step 1:** Port EASU (`FsrEasuF`, constants from `FsrEasuCon(con0..3, inputViewport, inputSize, outputSize)` computed in Java on resize) and RCAS (`FsrRcasF`, `FsrRcasCon`). EASU writes an intermediate full-size RGBA8 texture; RCAS reads it into the display target.
- [ ] **Step 2:** Replace Task 3's linear blit with `Fsr1.upscale(...)`, sharpness from `Config.upscaleSharpness / 100f`.
- [ ] **Step 3:** Screenshot-compare in game at 67%: FSR image visibly sharper on block edges than the Task 3 linear blit (toggle via a temporary `-Dframewarp.linearUpscale=true`, removed after). Sharpness 0 vs 100 visibly different. No GL errors (`GL_DEBUG_OUTPUT` already logged? if not, check `glGetError` once after the passes in dev).
- [ ] **Step 4:** Commit.

### Task 5: Frame generation and Frame Warp at scale

**Files:**
- Modify: `mod/src/main/java/dev/framewarp/FrameGen.java`, `Overlay.java`

**Interfaces:**
- Consumes: `RenderScale.displayTarget()`, `RenderScale.on()`.

- [ ] **Step 1:** `FrameGen` sizes depth/mvec/hudless from the display size (window size) instead of `main.width/height`; the mvec/depth pass renders at display size sampling the low-res depth with normalized UVs (nearest); `onBeforeGui` size check compares against the display target. Frame Warp untouched (sizes from the world target).
- [ ] **Step 2:** Overlay line when on: `Render %dx%d -> %dx%d (%d%%)`.
- [ ] **Step 3:** At 77%: DLSS FG on, FSR FG on (restart between), Frame Warp on, Max Edge Overscan 10%. Log shows `Frame Generation 2x` and `frame generation inputs <window size>`; overlay fps doubles; no smear beyond what Off shows.
- [ ] **Step 4:** Commit.

### Task 6: Settings UI and live change

**Files:**
- Modify: `ConfigScreen.java`, `SodiumPage.java`

- [ ] **Step 1:** Mod Menu screen: `CycleButton<Integer>` "Render Scale" over `RenderScale.PERCENTS` (100 shown as "Off"), and an `AbstractSliderButton` "Upscale Sharpness" 0-100 greyed out when off (same pattern as `MultiplierSlider`, `rebuildWidgets()` on change). Sodium page: integer option for scale (values formatter "Off"/"N%"), integer 0-100 sharpness with `setEnabledProvider` on the scale option. Tooltip: "Renders the world at a lower resolution and upscales it with AMD FSR 1. More fps, softer image; the hand is upscaled too. HUD stays sharp."
- [ ] **Step 2:** On scale change call `RenderScale.apply()` on the render thread (`Minecraft.getInstance().execute`).
- [ ] **Step 3:** Cycle Off -> 85 -> 50 -> Off five times in game: no crash, no growing GPU memory (Task Manager dedicated GPU memory stable within ~100 MB), Off image identical to before (screenshot diff).
- [ ] **Step 4:** Commit.

### Task 7: Screenshots, fps measurement, build

**Files:**
- Modify: `RenderScale.java` (screenshot handling) or README note
- Modify: `README.md`

- [ ] **Step 1:** F2 at 77%: if the screenshot is low-res, redirect `tryTakeScreenshotIfNeeded` to capture after the upscale (inject after `beforeGui`, before the GUI) if a one-mixin fix; otherwise document "screenshots at render resolution" in README.
- [ ] **Step 2:** Unattended fps runs with Rethinking Voxels at Off/85/77/67/50 (frame gen off, same spawn), record numbers in the README.
- [ ] **Step 3:** README: Render Scale section, the measured table, hand-upscaled limitation.
- [ ] **Step 4:** `./gradlew.bat build bundledJar`; both jars contain `assets/framewarp/shaders/fsr1_*.frag`. Commit.
