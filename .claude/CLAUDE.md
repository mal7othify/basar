# Basar - Spatial-KMP Library

## Project Overview

A Kotlin Multiplatform library that provides a unified, Compose-like API for building AR/Spatial applications.
Developers write spatial logic once in shared Kotlin; one Filament renderer draws it, fed by thin per-platform
tracking adapters (ARCore today, ARKit next). Web is parked; VR is not implemented.

## Core Principles

1. **Compose-like DSL** - API should feel familiar to Compose developers
2. **Shared logic, one renderer** - Shared Kotlin scene/DSL/interaction; platforms contribute tracking only
3. **Progressive complexity** - Simple things easy, complex things possible
4. **Type safety** - Leverage Kotlin's type system for compile-time checks

## Architecture Principle

CONTRACT FIRST. `TrackingProvider` (spatial-tracking) and `SceneRenderer` (spatial-render) define the contracts;
scene graph and DSL are shaped by what they actually need. v1's merged `SpatialEngine` is a compatibility layer
until the iOS adapter lands (then it is deleted).

## Tech Stack

- Kotlin 2.0+
- Compose Multiplatform 1.6+
- Kotlin Multiplatform (KMP) with expect/actual
- Gradle with version catalogs

## Module Structure

- `spatial-core` - Pure Kotlin math primitives (Vec3, Quaternion, Transform, Matrix4)
- `spatial-tracking` - v2 tracking contract (TrackingProvider, TrackingFrame) — THE IMPORTANT PART, with spatial-render
- `spatial-tracking-arcore` - ARCore tracking-only provider (Android)
- `spatial-render` - v2 renderer contract (SceneRenderer) + SceneData payload types
- `spatial-render-filament` - Filament renderer (Android JNI; iOS via native/filament-bridge cinterop)
- `spatial-scene` - Scene graph, SpatialSession2/SpatialRuntime2, InteractionManager, GltfLoader
- `spatial-dsl` - Kotlin DSL for building scenes (zero-overhead syntax sugar)
- `spatial-compose` - Compose Multiplatform integration (SpatialView2; v1 SpatialView kept for the transition)
- `spatial-engine`, `spatial-engine-arcore`, `spatial-engine-arkit` - v1 merged engines (compat layer, to be deleted)
- `spatial-engine-webxr`, `spatial-engine-preview` - v1 web tier, OFF the build (parked until post-R8)

## Code Style

- FOLLOW BEST PRACTICE
- Keep performance on your mind and do the best in performance wise
- Use Kotlin idioms (data classes, extension functions, DSL builders)
- Follow Compose naming conventions (@Composable, Modifier pattern)
- Comprehensive KDoc for public APIs
- Unit tests for core logic

## Current Phase

🚧 **v2 realism-first rewrite on branch `v2-realism`** (design: docs/V2_REALISM_REWRITE.md, R0–R8). v1 (M0–M12,
see PRODUCTION_PLAN.md) stays on `main`.

Done and device-validated on Android (Galaxy S25 Ultra):
- **R0** Filament renderer spike (Android + iOS simulator via `FilamentBridge` cinterop).
- **R1** `spatial-tracking` contract + ARCore tracking-only provider; AR camera background through Filament
  (shared EGL context, 6 OES texture names, per-frame rebind — the SceneView pattern; `UpdateMode.LATEST_CAMERA_IMAGE`
  so `Session.update()` never blocks the vsync thread).
- **R3** scene payload moved to `spatial-render`; retained-mode `SceneGraphSync`; `SpatialSession2` / `SpatialView2`;
  all demos migrated. (`spatial-engine` typealiases keep v1 compiling; v1 is deleted when R2 lands.)
- **R4 (Android half)** HDR IBL (SH → IndirectLight, ~1 Hz cubemap reflections) + `AnimatedModelNode` / `gltfModel {}`.
- **R5** depth-writing camera background (per-pixel occlusion, `TrackingConfig.depth`) + shadow maps + plane shadow
  catchers.

Open:
- **R2** ARKit tracking adapter (needs an iPhone). Until then `SpatialView2` reports `EngineError.NotSupported` on
  iOS and the iOS Filament renderer honestly reports no IBL/shadows/occlusion.
- R4/R5 iOS halves, **R6** interaction parity review, **R7** geospatial anchors, **R8** sample + perf pass, then
  delete `spatial-engine*` v1, re-enable the binary-compatibility validator, first Maven Central release.

### Platform Status

- **Android**: Filament + ARCore (v2) ✅ device-validated. v1 `spatial-engine-arcore` (GLES) still compiles.
- **iOS**: v2 renders glTF models only (R0); no tracking adapter. v1 ARKit + SceneKit `SpatialView` compiles but is
  not used by the demo app. Fresh clones must run `scripts/build-filament-bridge.sh` before Xcode links.
- **Web**: parked. `spatial-engine-webxr` / `spatial-engine-preview` are kept in the tree but excluded from
  `settings.gradle.kts`. The library modules' `src/jsMain` actuals were deleted with the js targets (restore them
  from `main`); revival also needs a `SceneNode.Model` branch in the Three.js renderers.
- **VR**: not implemented.

### Known gaps worth remembering

- `Transform.inverse()` / `combine()` are exact only for uniform scale (documented); use `toMatrix()` otherwise.
- Two glTF paths exist: CPU `GltfLoader` → `ModelNode` (meshes, no animation) and renderer-side `AnimatedModelNode`
  → gltfio. They render the same GLB differently; prefer `gltfModel {}` on v2.
- `RenderCapabilities.supportsOcclusion` is renderer-level; `SpatialSession2.occlusionActive` is the effective
  answer (renderer + provider `supportsDepth` + `TrackingConfig.depth`).
- ARCore availability: the provider polls `UNKNOWN_CHECKING`, launches the Play Store install flow on the host
  Activity and throws typed `TrackingUnavailableException`s; `SpatialView2` retries the start on resume. Needs a
  device without ARCore to validate end to end.
- v1 ARKit samples the ARFrame every 250 ms (was 1 s) to avoid starving ARKit's camera buffer pool through
  Kotlin/Native wrapper retention; unvalidated on an iPhone — raise `FRAME_SAMPLE_INTERVAL_MS` if frame drops recur.

### Update model (important for docs and examples)

The `SpatialView` content block builds the scene **once**; afterwards nodes are
mutated **imperatively from `onFrame`** (the render thread). Docs and examples
must not show reactive recomposition of scene content. Node-level state is
mutated only from the frame callback; structural scene ops are synchronized.



