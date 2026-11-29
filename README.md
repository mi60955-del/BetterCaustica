<br><br>

<h1 align = "center">BetterCaustica</h1>

<p align = "center">Ray-traced renderer</p>

English | [简体中文](README.zh_cn.md)

BetterCaustica is a fork of [Caustica](https://github.com/ComfyFluffy/Caustica) by
ComfyFluffy, an experimental ray-traced renderer for Minecraft 26.2's Vulkan
backend. Caustica replaces the vanilla world view with hardware ray tracing and
NVIDIA DLSS features while keeping Minecraft's familiar UI and gameplay intact.

Both are early software. Expect bugs, missing visual cases, and frequent
changes while the renderer is being built.

![Caustica ray-traced Minecraft scene](docs/gallery/2026-11-28_13.48.18.jpg)

## What this fork adds

Maintained by island_i. On top of upstream Caustica:

- An ITRP-style cloud deck ported from Caustica Horizon: a cumulus layer marched
  through a height profile, viewpoint-indexed edge erosion, Beer transmittance
  toward the sun, rain-driven closure and one analytic ground shadow shared by
  every direct-light site
- Rain streaks drawn into the traced frame, with weather darkening, a surface
  that soaks while it rains and dries afterwards, and puddles on level ground
- A water-body medium that absorbs per channel and scatters its own light
- Distant Horizons LOD: DH's far terrain meshed into the traced scene, so the
  horizon follows DH's render distance instead of the vanilla one
- A patchy fog band ("sea of clouds") and a uniform height fog with a single
  stochastic scatter point per segment, both lit by the live sky
- Sharpening and lens flare post effects
- Parallax styles (sharp/smooth) and parallax self-shadow for LabPBR height maps
- DLSS-RR transparency and guide fixes, entity texture fixes and the
  hurt/spawn-flash overlay
- AMD FidelityFX (FSR) frame generation as a backend that runs on any
  Vulkan 1.3 device, next to the NVIDIA-only DLSS frame generation
- Fog and cloud debug views, with the matching Video Settings options
- Simplified and Traditional Chinese option translations
- Mod Menu and Sodium Config API entry points for the settings screen
- An in-game ray-tracing toggle (F9 by default)
- An accumulated still render (F10 by default): the frames you are looking at
  are averaged into one PNG while the game keeps running; recommended with DLSS
  denoising turned off
- An indirect radiance cache and indirect light subsampling for the indirect
  lighting, both off by default
- Xaero's Minimap waypoint markers handed the world matrix of the traced pass

The ray-tracing core, DLSS support and the ACES HDR pipeline are upstream's.

## Links

- [BetterCaustica Releases](https://github.com/mi60955-del/BetterCaustica/releases) — download the jar here
- [BetterCaustica source](https://github.com/mi60955-del/BetterCaustica)
- [Gallery](docs/gallery.md)

Upstream Caustica (this fork's builds are not published there):

- [Upstream repository](https://github.com/ComfyFluffy/Caustica)
- [Discord](https://discord.gg/SeWCjyKu2)
- [Modrinth](https://modrinth.com/mod/caustica)
- [CurseForge](https://www.curseforge.com/minecraft/mc-mods/caustica/preview)

## Features

- Vulkan hardware path-traced world rendering
- Cloud deck (marched volumetric), fog band and height fog, and a water-body medium
- Rain streaks, weather darkening, surface wetness that soaks and dries, and puddles
- Distant Horizons far terrain meshed into the traced scene as LOD geometry
- Post effects: sharpening, lens flare, bloom strength and AgX tone controls
- DLSS Ray Reconstruction support, including transparent-layer and guide fixes
- Frame Generation through DLSS (NVIDIA, experimental) or FSR (any Vulkan 1.3 device)
- HDR output
- Dynamic entity rendering with hurt/spawn overlays, enchantment glint and
  recycled texture slots
- Parallax height mapping with sharp/smooth styles and self-shadowing
- LabPBR-style material support
- SER (Shader Execution Reordering) for coherent secondary rays
- In-game ray-tracing toggle and Mod Menu / Sodium Config screens

## Requirements

- **Vulkan graphics backend enabled**
- A GPU and driver with Vulkan ray tracing support
- NVIDIA RTX GPU and supported driver for DLSS features
- HDR-capable display and OS HDR mode for HDR output
- On Linux, an HDR-capable Wayland compositor and a native Wayland session for HDR output
- Install LabPBR resource pack like [SPBR](https://modrinth.com/resourcepack/spbr) for better visuals
- Optional: install [Distant Horizons](https://modrinth.com/mod/distanthorizons) for the LOD of the far terrain

## Installation

1. Install Fabric Loader for Minecraft `26.2`.
2. Install Fabric API.
3. Download `bettercaustica-<version>.jar` from [Releases](https://github.com/mi60955-del/BetterCaustica/releases) and put it in your Minecraft `mods` folder.
4. **FSR frame generation needs no extra download** — release jars from 0.1.1
   onward bundle AMD's
   `amd_fidelityfx_vk.dll` and the project's own `ffxshim.dll`, and the mod
   extracts both into `<game directory>/bettercaustica-ffx/natives/windows-x64/`
   when the FSR backend first loads. A jar you build yourself without `FFX_SDK`
   carries neither file, so copy them there by hand, or point
   `-Dcaustica.ffx.path` at a folder holding both DLLs. DLSS frame generation is
   unaffected either way.
5. Launch the game with the Vulkan graphics backend.
6. Open Video Settings to adjust the renderer options, or press F9 to toggle ray
   tracing in-game (rebindable under Controls → Caustica). Press F10 to average
   the configured number of frames into one screenshot in `screenshots/`; hold
   the camera still while it runs, and press the key again to drop the run (with
   Endless Still Render on, that press finishes and saves it instead).

BetterCaustica installs in place of upstream Caustica: the two jars share the
`caustica` system-property namespace, so remove Caustica first.

## Usage Notes

- Caustica is client-side only.
- DLSS Ray Reconstruction and Frame Generation require supported NVIDIA
  hardware and drivers.
- On Linux if Minecraft crashes on startup with stack overflow errors, try adding `-Xss2M` to the Java args to increase the stack size.
- Use Java args to improve performance. Minecraft Launcher default:
  `-XX:+UseCompactObjectHeaders -XX:+AlwaysPreTouch -XX:+UseStringDeduplication -XX:+UseZGC`
- Frame Generation is experimental and needs to be enabled by modifying the configuration file.
- HDR output requires an HDR swapchain and a correctly configured HDR display.
- When HDR is enabled on Linux, Caustica selects GLFW's native Wayland backend automatically. X11/XWayland surfaces generally do not expose the required HDR10/PQ format.
- If Minecraft falls back to OpenGL after a crash, re-enable the Vulkan backend
  before using Caustica again.

## Compatibility

Caustica takes over the world renderer, so other mods that heavily modify world
rendering, shader pipelines, post-processing, or the Vulkan backend may conflict.
UI-only mods are more likely to work.

Sodium is not supported and support is not planned. Caustica bypasses the vanilla
render path, so Sodium brings no performance gain while both mods claim the same
`LevelRenderer` entry point, the Vulkan device, and the Video Settings screen.
Neither mod declares a conflict, so the loader will happily start a broken
combination. Use separate profiles, or keep Sodium with Caustica's renderer
switched off (`-Dcaustica.rt=false`, or F9 in-game), which leaves Caustica inert.

## Status

Caustica is not a finished renderer yet. Current work focuses on visual
correctness, world coverage, stability, and making the SDR/HDR presentation
paths behave consistently.

## License

Caustica's project-owned source code and documentation are licensed under the
GNU Lesser General Public License v3.0 or later. BetterCaustica's changes are
licensed under the same terms. See [LICENSE.md](LICENSE.md),
[COPYING](COPYING), and [COPYING.LESSER](COPYING.LESSER).

Release artifacts may bundle NVIDIA DLSS/NGX SDK components under NVIDIA's own
license terms. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

## TODO List

- [x] Nether/End sky and weather
- [x] Fog and clouds (this fork, ported from Caustica Horizon)
- [ ] NRD denoising for non-NVIDIA GPUs
- [x] FSR frame generation for non-NVIDIA GPUs (this fork)
- [x] LOD (this fork)
- [x] ReSTIR emitter resampling
- [ ] ReSTIR temporal reservoir reuse (built and toggleable; so far it measures
      noisier than resampling from scratch, so its value is unproven)
- [x] RTXDI direct lighting for the primary surface (this fork; opt-in via
      `rtxdi.enabled`, initial + temporal + spatial ReSTIR DI from NVIDIA's
      vendored RTXDI shader library; `rtxdi.samples` sets its emitter candidates
      per pixel, drawn from the same light grid the built-in sampler uses)
