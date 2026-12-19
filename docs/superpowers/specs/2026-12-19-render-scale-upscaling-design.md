# Render Scale (spatial upscaling) design

Date: 2026-12-19. Status: approved approach (A now, C later), design for review.

## Intent

Heavy shader packs (Rethinking Voxels, Complementary, ray-traced packs generally) cost roughly in proportion to the
number of pixels rendered. The user maxes these out at about 60 fps at 1440p. Rendering the world at a lower
resolution and upscaling the finished image gives a large fps gain on any pack, at the cost of some softness. This
works alongside Frame Warp and frame generation; it does not replace either.

Measured in the Task 1 spike (Rethinking Voxels, RTX 4070 Ti, 2560x1440, frame generation off): Iris targets follow
the scaled main target as expected, but 50% scale gave 67-74 -> 85-96 fps (+27%), far below the pixel-count estimate:
much of this pack's cost (voxel volume, voxel ray tracing, shadow maps, CPU) does not scale with screen resolution.
The user chose to continue anyway; gains will vary by pack.

## Goals

- Works with **any** shader pack, and with no pack (vanilla rendering), without per-pack code.
- Works on any GPU (no vendor requirement).
- HUD, chat, inventory and the item cursor stay at native resolution.
- Frame Warp, DLSS frame generation and FSR frame generation keep working with no visible change other than the
  world being upscaled.
- Live setting change: no restart.

## Non-goals

- Temporal upscaling (DLSS Super Resolution, FSR 2/3 upscaling). That is approach C, a later project (see below).
- A native-resolution hand under shader packs. Packs draw the hand inside their own pipeline; it gets upscaled with
  the world. Without a pack it is upscaled too (it is drawn into the main target before the GUI).
- Dynamic resolution (scale that follows frame time).

## Anti-goals (a failure even if it technically works)

- Breaking any pack that works today, at Render Scale Off. Off must be byte-for-byte today's path.
- HUD or text rendered at the low resolution.
- Frame generation or Frame Warp smearing or misaligning because their inputs are at the wrong size.

## Approaches considered

- **A. Spatial upscale of the finished frame (chosen).** Render the world, pack included, at a fraction of the window
  size; upscale with FSR 1 (EASU + RCAS) to full size before the GUI. Pack-independent, any GPU, simple. Softer than
  native; fine at 85-77%, visibly soft at 67% and below.
- **B. DLSS/FSR temporal upscaling of the finished frame.** Rejected: the pack's TAA has already jittered and blended
  the image and cannot be disabled generically, so the temporal upscaler gets input it cannot reconstruct from.
  Spatial-level sharpness plus ghosting, at much higher complexity.
- **C. Per-pack native integration (later).** Replace a pack's TAA with DLSS SR / FSR upscaling for near-native
  sharpness, for packs worth it (Complementary and Rethinking Voxels share code). A stays the fallback. A must not
  paint C into a corner: the scaled main target and full-res display target below are exactly what C needs too.

## What the user sees

Settings (Mod Menu screen and Sodium's Afterimage page):

```
Render Scale:       Off | 85% | 77% | 67% | 59% | 50%
Upscale Sharpness:  slider 0-100%, default 50%   (greyed out when Render Scale is Off)
```

Tooltip states the trade-off and that the hand is upscaled with the world. Overlay gets a line when on:
`Render 1971x1108 -> 2560x1440 (77%)`. Changing the scale rebuilds render targets like a window resize (one hitch).

## How it works

### Two targets

- **World target**: Minecraft's `GameRenderer.mainRenderTarget`, resized to `round(window * scale)`. Everything that
  runs during `renderLevel` (Iris and the pack, the hand, Frame Warp's `onWorldDone`) sees only this size. Iris
  allocates its own targets from this size, so packs render at the low resolution with no pack-specific code.
  Checked statically in Iris 1.12.3: `IrisRenderingPipeline` and `FinalPassRenderer` size from
  `GameRenderer.mainRenderTarget().width/height` and never read the window size. **First build step is a spike that
  confirms it at runtime** (scale 50%, Rethinking Voxels, log Iris target sizes and fps); if it fails, an Iris mixin
  feeding the scaled size is needed and this section gets revised before anything else is built.
- **Display target**: a full-window-size `RenderTarget` owned by the mod. Holds the upscaled world, then the GUI is
  drawn into it, then it is presented.

### Frame order (scale < 100%)

1. Frame start: `mainRenderTarget` field points at the world target.
2. `renderLevel` at low resolution. Frame Warp warps the low-res image (cheaper; the upscale also hides the warp edge).
   Overscan crop happens here as today, at low resolution.
3. At the existing before-GUI hook (`GameRendererMixin` -> `FrameGen.onBeforeGui`), before the HUD-less copy:
   - EASU pass: world target color -> display target color.
   - RCAS pass with the sharpness setting (in place via a temp texture, or EASU into temp then RCAS into display).
   - Swap the `GameRenderer.mainRenderTarget` field to the display target (accessor mixin).
   - HUD-less copy for frame generation is then taken from the display target (full res).
4. GUI renders into the display target at native resolution (`guiRenderer.render()` uses `mainRenderTarget`).
5. Present (`Present.onPresentFrame`, or GL blit when the D3D path is off) reads `mainRenderTarget()`, now the display
   target: full resolution, unchanged code.
6. End of frame / start of next: swap the field back to the world target.

The depth clear before the GUI (`clearDepthTexture(this.mainRenderTarget.getDepthTexture())`) runs before the GUI; the
swap must happen before that line so the GUI gets a cleared full-size depth buffer. Verify the exact injection point.

### Resizing

Mixin on `GameRenderer.resize(width, height)`: the main target, `hud3DTarget` and `levelRenderer` get the scaled size;
the display target gets the full size. A setting change calls the same resize with the current window size.

### Frame generation inputs

`FrameGen.setup` must be keyed to the **display** size, not `main.width/height` in `onWorldDone`: today
`onBeforeGui` bails out when the main size differs from its textures, which would silently switch frame generation
off once the main target is scaled. The motion vector and depth pass (`FrameGen`) writes full-resolution textures and samples the low-res depth texture
with normalized coordinates (nearest). Constants (projection, camera) are resolution-independent. HUD-less color comes
from the display target after the upscale. So DLSS-G and FSR frame generation see a normal full-res frame; the bridge
is unchanged.

### Frame Warp inputs

Frame Warp's shared textures are sized from the world target (it already resizes on `main.width/height` change), so it
runs at low resolution unchanged. Its latency/turn logic is resolution-independent.

### Upscaler

FSR 1 (AMD, MIT): EASU + RCAS ported to GLSL from `ffx_fsr1.h` (A_GLSL path), two fullscreen passes. Shipped as source
in the mod jar with AMD's license notice (already in `META-INF/AMD-FidelityFX-LICENSE.md`; FSR 1 is in the FidelityFX
SDK already cloned to `bridge/deps/ffx`). Constants computed on the CPU each resize (`FsrEasuCon`, `FsrRcasCon`).

## Constraints

- Minecraft 26.3, Fabric, Iris 1.12.x, Sodium; OpenGL only (no Vulkan).
- 16 call sites outside `GameRenderer` read `mainRenderTarget()`. Those during world rendering must see the world
  target; those during GUI/present the display target. The field swap gives that by timing; screenshots
  (`tryTakeScreenshotIfNeeded`, called right after `renderLevel`) will capture the low-res world. Builder decides:
  capture from the display target after the GUI instead, or accept low-res screenshots for v1 (and say so).
- Off (100%) must not create the display target or swap anything.
- "Any GPU" means it must also work with the D3D12 bridge unavailable (GL present path, `-Dframewarp.d3dPresent=false`
  or a failed bridge): the upscale and swap touch no bridge state, and present reads `mainRenderTarget()` either way.
- Ships in both the public and the personal builds (no NVIDIA files involved).
- `hud3DTarget` is scaled with the world: it only holds the hand's depth (`GameRenderer.render3dHud`), not GUI items.

## Left to the builder

- Exact mixin injection points (verify against 26.3 sources in the scratchpad decompile).
- Whether EASU+RCAS run as two passes into a temp texture or EASU writes the display target and RCAS runs in place
  through a temp copy.
- Handling the menu-background blur path and screens rendered without a world (no swap when `shouldRenderLevel` is
  false: render the menu at full size directly into the display target, or skip scaling entirely in menus).
- Test plan: a run with the GL present path (bridge off) at 77%; Off is unchanged (pixel compare of a screenshot at Off before/after the change), each scale with
  Rethinking Voxels and no pack, fps at each scale logged, window resize at each scale, toggling live, Frame Warp and
  both frame generation modes on at 77%.
