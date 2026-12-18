# Afterimage

Low-latency, high frame rate Minecraft with full shader packs. Afterimage is a Fabric mod for Windows that brings two
NVIDIA technologies to Minecraft Java Edition:

- **Frame Warp** (the NVIDIA Reflex 2 Frame Warp runtime): right before each frame is shown, it is turned to your newest
  mouse position. Turning feels tighter because the camera on screen is milliseconds newer than the frame that was
  rendered.
- **DLSS Frame Generation**: generates extra frames between rendered ones, roughly doubling the frames shown.

Both work with Iris shader packs, including heavy ray-traced packs such as Rethinking Voxels and Complementary.

Afterimage is an unofficial community mod. It is not made by, affiliated with or endorsed by NVIDIA or Mojang.

## Requirements

| What | Version |
|---|---|
| Minecraft Java Edition | 26.3 |
| Fabric Loader | 0.20.1 or newer |
| Java | 25 or newer |
| OS | Windows 10 or 11 |
| GPU | NVIDIA GeForce RTX. Frame Warp: RTX 20 series and newer. Frame Generation 2x: RTX 40 series and newer. 3x and 4x: RTX 50 series (tested on an RTX 5070). |
| THE FINALS | Installed through Steam (free to play). See below. |

### Why THE FINALS?

NVIDIA has not released Frame Warp for general use. The runtime (`nvngx_latewarp.dll`) and the Streamline frame
generation files ship with THE FINALS. **Afterimage never contains or distributes any NVIDIA file.** It loads them at run
time from your own Steam install of THE FINALS. You only need the game installed; you do not need to play it.

Afterimage finds THE FINALS in any of your Steam libraries, as long as Steam itself is installed in its default folder
(`C:\Program Files (x86)\Steam`). Otherwise, set `latewarpDir` in
`config/framewarp.properties` to the folder that contains `nvngx_latewarp.dll`, for example:

```
latewarpDir=D:/SteamLibrary/steamapps/common/THE FINALS/Engine/Plugins/Runtime/Nvidia/StreamlineCore/Binaries/ThirdParty/Win64
```

## Mods

Required:

- [Fabric Loader](https://fabricmc.net/use/) 0.20.1+

Recommended:

- [Sodium](https://modrinth.com/mod/sodium) `0.9.4+mc26.3`
- [Iris](https://modrinth.com/mod/iris) `1.12.3+mc26.3` (for shader packs)
- [Mod Menu](https://modrinth.com/mod/modmenu) `21.0.3`, [Fabric API](https://modrinth.com/mod/fabric-api) `0.169.4+26.3` and
  [Placeholder API](https://modrinth.com/mod/placeholder-api) `3.2.0+26.3` for the in-game settings screen

Older Sodium and Iris builds do not load together on 26.3. Use the versions above.

## Install

1. Install THE FINALS from Steam.
2. Create a Fabric 26.3 profile in your launcher (Modrinth App, Prism, the official launcher with Fabric, ...).
3. Put `afterimage-<version>.jar` and the mods above into the profile's `mods` folder.
4. Start the game. In the log you should see `Frame Warp ready` once you are in a world.

Download the jar from the [Releases](../../releases) page, or build it yourself (below).

## Usage

| Key | Action |
|---|---|
| F8 | Frame Warp on/off |
| F7 | Frame Generation on/off |
| F9 | Frame rate and input latency overlay |

All settings are also in **Mods → Afterimage → Configure** (needs Mod Menu):

- **Frame Warp**: on/off.
- **Frame Generation**: Off, 2x, and 3x/4x on RTX 50 series (tested on an RTX 5070). The menu only offers what your GPU supports.
- **Latency Overlay**: frame rate and measured input latency with the warp on and off.
- **Item Cursor**: the item you carry in an inventory becomes the mouse cursor, so it follows the mouse with no lag at
  any frame rate.
- **Max Edge Overscan**: renders a slightly wider view during fast turns, so the warp has real pixels at the screen
  edges. Cleaner edges on fast flicks, a softer image while turning. Off is sharpest.

## Limits

- **No Vulkan support.** Minecraft must use its OpenGL renderer (the default). Frame Warp and Frame Generation do not
  work if Minecraft is switched to Vulkan in Video Settings.
- Single player only. Do not use it on servers with anti-cheat.
- Frame Warp corrects camera turns only. Clicks, movement and moving mobs are not warped.
- On very fast turns the screen edges show older pixels with a dithered seam. Max Edge Overscan reduces this.
- Voxy for 26.3 does not load alongside Iris 1.12 yet (a Voxy/Iris limit, not Afterimage's).
- Screen recorders must use display capture (for example OBS Display Capture). Game capture only sees the loading
  screen, because frames are shown through Direct3D 12, not OpenGL.

## Building from source

Needs Windows, JDK 25+, Visual Studio 2022 with the C++ desktop workload, CMake 3.20+ and Ninja.

The native bridge (`bridge/`) builds against the Frame Warp wrapper and the NVIDIA NGX/Streamline SDK headers from
[chasmlol/reflex2-warp-lab](https://github.com/chasmlol/reflex2-warp-lab) (MIT). Check it out next to `bridge/` as
`warp-lab` and run its build script once to fetch the SDK:

```
git clone https://github.com/chasmlol/reflex2-warp-lab warp-lab
warp-lab\build.bat
bridge\build.bat
cd mod
gradlew build
```

The jar is written to `mod/build/libs/`. It contains `fwbridge.dll` (built from `bridge/`), which is unpacked at run
time.

`framewarp-bridge-design.md` has the design notes: how the OpenGL frame is shared with Direct3D 12, late camera latching,
frame generation inputs and what was tried and dropped.

## Credits

- [chasmlol/reflex2-warp-lab](https://github.com/chasmlol/reflex2-warp-lab) for reverse-engineering the Frame Warp
  runtime and the Latewarp wrapper (MIT).
- NVIDIA for Reflex, Frame Warp and DLSS. All NVIDIA files remain NVIDIA's and are loaded from your own install.

## License

MIT, see [LICENSE](LICENSE). This covers Afterimage's own code only, not any NVIDIA software it loads.
