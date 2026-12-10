# 3D stereo (XR fork)

This fork adds side-by-side (SBS) stereo and the Viture 3DoF virtual screen on top of upstream. The keys sit under
`mcopt.shade.stereo.*` in `ShadeStereo.java`. `mcviture.m` reads the glasses' IMU over IOKit and exports `mc_xr_start`,
`mc_xr_stop` and `mc_xr_poll`. This note holds what a session needs before it touches stereo, and what the rebase onto
upstream 2.0.2 (2026-12-10, `upstream/main` at `619ae93`) settled.

## How stereo renders one frame

`ShadeStereoGameRendererMixin` runs the world pass twice per submitted frame, once per eye. So every part that keeps a
history across frames needs one copy per eye. Otherwise the two eyes read each other's history. The fork gave each of
these an eye index:

| Subsystem | What became per eye |
|---|---|
| `ShadePost` | `hdr[4]` (two targets per eye), `eyeFrame[]`, `prevWritten[]`, `currentHdr()` / `prevHdr()` |
| `ShadeTaa` | `taa[2]` (its own history), `reset[]`, `prevViewProj[]`, `prevPosition[]`, `lastResolve[]`, `still[]`, `stillFrames[]`. Eye 1 reuses eye 0's jitter phase and DRS scale. |
| `ShadeVl` | `states[2]` plus the whole per-eye bookkeeping. Only eye 0 advances the frame time (`dt`), so the history ages once per frame. |
| `ShadeClouds` / `mcclouds.m` | `mc_clouds_set_eye` switches the march history |
| `ShadeWater` / `mcwater.m` | the reflection history pair per eye. `mc_water_reset_capture` switches eye and forces a fresh scene and depth copy, and it keeps eye 0's baked waves. |
| `ShadeBindings` | `RING` doubled. `reapplyShadowTint()` re-applies eye 0's tint rectangle to eye 1's `ShadeLook` slot. |
| `OwnTerrain` | `FRAMES` doubled: the CPU-written section tables that the shadow pass reads one frame late |
| `ShadeFrameUpdater` | the second eye takes a short path. It reuses eye 0's clocks, atmosphere, shadows, sky LUT, dynamic lights and wave bakes. |
| Exposure, `EntityCasters` | once per frame: eye 0 skips the exposure run and the caster commit, so both eyes share one exposure |

## What the rebase settled

- **`ShadeLook` grew upstream.** `ShadeBindings.SLOT_SIZE` is 2560 upstream (ShadeFrame 1024 + ShadeLook 1248, or 1280
  with PTGI), where the fork's base had 2304. The fork doubled `RING`, not `SLOT_SIZE`, so the two changes sit side by
  side. `tools/shade/lightingcheck/run.sh` packs these buffers and says nothing about the sizes: the Java class holds them.
- **`mc_clouds_warm_lean` took a `looks` argument upstream.** `CloudNative.WARM_LEAN` keeps upstream's signature, and the
  fork's `SET_EYE` handle sits next to it.
- **Upstream turned `ShadeFrame.rain` into `skyRain()` and `fogRain()`.** `ShadeVl.pack` reads both, and keeps the fork's
  `eyeIdx == 0 ? dt : 0f` in the humidity call.
- **Upstream's water depth pre-pass (`mcopt.shade.water.prepass`) lives in `mcown.m` and `terrain_own.metal`.** The fork's
  per-eye reflection history lives in `mcwater.m`. Both use `WaterParams.state[0]`, the "copies valid" flag. The fork's
  `mc_water_reset_capture` clears it for eye 1, so eye 1 re-captures scene and depth and the pre-pass runs for both eyes.
  Checked offline only: `tools/shade/own/check.sh` and `tools/shade/gipixelcheck/slots.sh` pass.
- **`ShadeOptions` no longer takes `ShadeStereo::anchoredViewport` as a method reference.** An invokedynamic method
  reference resolves `ShadeStereo` while `ShadeOptions.<clinit>` runs, and `ShadeStereo` imports blaze3d and Minecraft
  classes. So every offline tool that packed uniforms through `ShadeOptions` died with `NoClassDefFoundError`. A lambda
  defers that load to the menu. `CLAUDE.md`, "Traps", holds the same rule.

## What no offline check covers

PTGI (`-Dmcopt.shade.experimental=true`) and Depth of Field (`mcopt.shade.dof`) are newer than the stereo code, and
neither knows about eyes:

1. `ShadePixelGi.begin` runs inside `ShadePost.beginWorld`, so stereo runs it twice per submitted frame. The trace cost
   roughly doubles, and both eyes fold their radiance into one shared history. Look for ghosting between the eyes before
   you trust a stereo shot with PTGI on.
2. `ShadeDof` retires textures by the `frame` counter, which also advances twice per submitted frame. Its auto-focus
   smoothing therefore settles at twice the pace.
3. `ShadeGiQuality` and the Hold frame rate controller count those same doubled frames, so their fps estimate reads twice
   the display rate.

To test 1 and 2 in one run, use `-Dmcbench.variantShots` and switch `mcopt.shade.stereo` off, then on, at the same place.
Two game runs never give the same pixels, so compare inside one run.
