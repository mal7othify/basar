# Spatial-KMP (Basar)

A **Kotlin Multiplatform** library for building AR/Spatial applications with a **Compose-like API**.

Write spatial logic once in shared Kotlin; render it with **one physically
based renderer (Filament)** fed by the platform's AR tracking (ARCore today,
ARKit next).

```kotlin
@Composable
fun App() {
    SpatialView2 {
        cube(size = 10.cm, color = Color.Red) {
            position = vec3(0f, 1.5.meters, -1.meters)
        }
    }
}
```

## Status

**`0.1.0-SNAPSHOT` (alpha), branch `v2-realism`** — the API is still
stabilizing; expect breaking changes until `0.3.0`. Not yet published to
Maven Central (Maven Local only, see [Installation](#installation)).

This branch is the **v2 "realism-first" rewrite**
([docs/V2_REALISM_REWRITE.md](docs/V2_REALISM_REWRITE.md)): the v1
per-platform renderers are being replaced by a single Filament renderer with
thin tracking-only platform adapters. Where things stand:

- ✅ Shared layers (math, scene graph, DSL, interaction, Compose integration) — stable, unit-tested
- ✅ **Android**: Filament renderer + ARCore tracking — PBR, HDR image-based lighting, shadow maps, depth occlusion, animated glTF; device-validated (R0–R5)
- 🚧 **iOS**: Filament bridge renders glTF models (R0); the ARKit tracking adapter (R2) is not started, so `SpatialView2` reports `EngineError.NotSupported` there. The v1 ARKit + SceneKit `SpatialView` path still compiles but is no longer exercised by the demo app
- ⏸ **Web**: parked. The v1 WebXR/Three.js and browser-preview engines are kept in the tree (`spatial-engine-webxr`, `spatial-engine-preview`) but are off the Gradle build until after R8
- ❌ **VR**: not implemented

Milestones for v2 are R0–R8 in the design doc; the v1 plan lives in
[PRODUCTION_PLAN.md](PRODUCTION_PLAN.md) for history.

### Repository layout: library vs. playground

The **library** is the `spatial-*` modules — that's what gets published.
`composeApp` (+ `iosApp`) is a development playground / demo app and is not
part of the published artifacts.

The demo app opens on a home screen with one demo per business use case —
**Furniture Preview** (retail tap-to-place + arrange gestures), **Tape
Measure** (construction: hit-test two points, measured segments), **Solar
System** (education: animated content driven from `onFrame`) — plus the
**API Showcase** playground and two v2 bring-up screens (Filament spike, AR
cube). Navigation uses multiplatform navigation-compose, so the system back
gesture/button works. Run it on an ARCore phone for real AR; deep-link into a
demo with `adb shell am start ... -e demo furniture|measure|solar|showcase`.

## Architecture

```
Compose DSL (@Composable: SpatialView2)
        ↓
   Kotlin DSL (spatialScene)
        ↓
  Scene Graph (SpatialScene)  →  SceneData snapshot per frame
        ↓                               ↓
TrackingProvider (per platform)   SceneRenderer (one: Filament)
  ARCore / ARKit: pose, planes,     PBR + IBL, shadow maps, depth
  depth, light estimate, anchors    occlusion, gltfio animation
        └──── SpatialRuntime2 composes the two per vsync ────┘
```

**Contract-first design** — the tracking and renderer contracts drive the
architecture. v1's merged `SpatialEngine` (tracking + rendering per
platform) survives as a compatibility layer until the iOS adapter lands.

## Quick Start

### Installation

Artifacts are published under the `com.spatialkit` group, currently to Maven Local
(`./gradlew publishToMavenLocal`); Maven Central publication is planned.

```kotlin
// build.gradle.kts
kotlin {
    sourceSets {
        commonMain.dependencies {
            // Pulls in spatial-dsl, spatial-scene, spatial-render, spatial-tracking,
            // spatial-engine and spatial-core transitively. On Android it also
            // brings the Filament renderer and the ARCore tracking provider —
            // SpatialView2 is deliberately opinionated about its runtime.
            implementation("com.spatialkit:spatial-compose:0.1.0-SNAPSHOT")
        }
    }
}
```

Your app still owns the **camera permission** request and the ARCore
availability / install flow (see `composeApp`'s `MainActivity` for the
minimal version). `SpatialView2` pauses and resumes the AR session with the
hosting lifecycle automatically.

**v1 engines.** The previous `SpatialView` (+ `spatial-engine-arcore` /
`spatial-engine-arkit`) remains in the artifact for the iOS transition; new
code should target `SpatialView2`.

### Basic Usage

```kotlin
import androidx.compose.runtime.Composable
import com.spatialkit.compose.SpatialView
import com.spatialkit.core.math.meters
import com.spatialkit.core.math.cm
import com.spatialkit.core.types.Color
import com.spatialkit.engine.SessionMode
import com.spatialkit.dsl.*

@Composable
fun MyARApp() {
    SpatialView(mode = SessionMode.AR) {
        // Red cube floating in front
        cube(size = 10.cm, color = rgb(0xFF0000)) {
            position = vec3(0f, 1.5.meters, -1.meters)
        }

        // Green sphere to the right
        sphere(radius = 5.cm, color = rgb(0x00FF00)) {
            position = vec3(0.5f, 1.5.meters, -1.meters)
        }

        // Group objects together
        group {
            position = vec3(-0.5f, 1.meters, -1.meters)
            rotation = eulerDegrees(0, 45, 0)

            cylinder(radius = 3.cm, height = 15.cm, color = rgb(0x0000FF))
        }
    }
}
```

### The update model: build once, mutate imperatively

The `SpatialView` content block is **not** recomposed when state it reads
changes — the scene is built once per content lambda instance, then updated
imperatively. Keep a reference to nodes you want to change and mutate them,
preferably from `onFrame` (the render thread):

```kotlin
@Composable
fun SpinningCube() {
    var cube: CubeNode? = null
    var angle = 0f

    SpatialView(
        onFrame = { frame ->
            angle += frame.deltaTime * 45f  // 45°/second
            cube?.rotation = eulerDegrees(0f, angle, 0f)
        },
    ) {
        cube = cube(size = 10.cm, color = Color.Blue) {
            position = vec3(0f, 1.5f, -1f)
        }
    }
}
```

See the `SpatialView` KDoc for the full contract.

### Textured 3D models (glTF / GLB)

Load an asset once with the suspend `loadGltf`, then place it with the
`model(...)` builder. Base-color textures and PBR factors render consistently
on all three platforms:

```kotlin
@Composable
fun DuckViewer() {
    var duck by remember { mutableStateOf<GltfModel?>(null) }
    LaunchedEffect(Unit) {
        duck = loadGltf(Res.readBytes("files/duck.glb"))
    }

    duck?.let { model ->
        SpatialView(
            onError = { error -> /* AssetError surfaces malformed models */ },
        ) {
            model(model) {
                position = vec3(0f, 0f, -1f)
            }
        }
    }
}
```

`loadGltf` parses off the main thread and caches by content, so placing N
copies of one asset parses it once; instances share geometry and textures.
Malformed assets throw `GltfParseException` (or arrive as
`EngineError.AssetError` via `onError` when parsed inside the content block).

## Examples

### Animated Values

`animatedSpatialVec3` / `animatedSpatialRotation` animate spatial types with
Compose's animation system (springs, tweens); apply the value in `onFrame`:

```kotlin
@Composable
fun LiftOnTap() {
    var lifted by remember { mutableStateOf(false) }
    val position by animatedSpatialVec3(
        targetValue = if (lifted) vec3(0f, 2f, -1f) else vec3(0f, 1.5f, -1f),
        animationSpec = tween(1000),
    )
    var cube: CubeNode? = null

    SpatialView(
        onFrame = { cube?.position = position },
    ) {
        cube = cube(size = 10.cm, color = Color.Red)
    }
}
```

### Plane Anchoring

```kotlin
@Composable
fun PlaneAnchored() {
    SpatialView(
        onSessionReady = { session ->
            // React to detected planes via the session's scene + frame data
        },
        onFrame = { frame ->
            val floor = frame.detectedPlanes.firstOrNull {
                it.type == PlaneType.HORIZONTAL_UP
            }
            // anchor content to floor?.id — see USAGE_EXAMPLES.md
        },
    ) {
        // Anchor to a plane id known up front:
        anchorToPlane(planeId = "floor") {
            cube(size = 20.cm, color = rgb(0x8B4513))
        }
    }
}
```

### User Interaction

```kotlin
@Composable
fun Interactive() {
    var color by remember { mutableStateOf(Color.Red) }
    var cube: CubeNode? = null

    Column {
        Button(onClick = { color = Color.Blue }) {
            Text("Blue")
        }

        SpatialView(
            // Node state is applied on the render thread (see SpatialView KDoc)
            onFrame = { cube?.color = color },
        ) {
            cube = cube(size = 15.cm, color = Color.Red) {
                position = vec3(0f, 1.5f, -1f)
            }
        }
    }
}
```

**See [docs/USAGE_EXAMPLES.md](docs/USAGE_EXAMPLES.md) for more examples.**

### AR Realism (light, shadows, occlusion)

Light estimation is on by default: each renderer matches virtual lighting to
the real environment every frame (and surfaces the estimate as
`FrameData.lightEstimate`, normalized so `1.0` ≈ a nominally lit room).
Ground placed content with a soft shadow by flagging the node, and opt in to
depth occlusion where the device supports it:

```kotlin
SpatialView(
    // Depth occlusion is opt-in (costs GPU time); it only takes effect on
    // engines/devices where capabilities.supportsDepthOcclusion is true —
    // currently ARCore phones with the Depth API.
    config = EngineConfig(enableDepthOcclusion = true),
) {
    model(chair) {
        position = vec3(0f, 0f, -1f)
        castsShadow = true // soft blob shadow under the whole model
    }
}
```

On the v2 runtime depth occlusion is a tracking option — `SpatialView2(config
= TrackingConfig(depth = true))` — and only takes effect on devices where the
provider reports `supportsDepth` (ARCore Depth API phones). The examples
above use the v1 `SpatialView`; the DSL inside the block is identical.

### Image tracking

Where `capabilities.supportsImageTracking` is true (ARCore and ARKit),
supply reference images and react to detections each frame:

```kotlin
SpatialView(
    config = EngineConfig(
        referenceImages = listOf(
            ReferenceImage(
                id = "poster",
                imageBytes = posterPngBytes,
                // Real-world width of the printed image — required
                physicalWidthMeters = 0.3f,
            ),
        ),
    ),
    onFrame = { frame ->
        frame.trackedImages.forEach { image ->
            if (image.status == TrackedImageStatus.TRACKING) {
                // image.pose: center of the image, +y = its normal
            }
        }
    },
) { /* scene */ }
```

## Platform Support

| Platform | Shared layers | Tracking                       | Rendering (v2)                                   | Status |
|----------|---------------|--------------------------------|--------------------------------------------------|--------|
| Android  | ✅            | ✅ ARCore (`spatial-tracking-arcore`) | ✅ Filament: PBR, IBL, shadows, occlusion, animation | device-validated |
| iOS      | ✅            | ❌ ARKit adapter not started (R2) | 🚧 Filament bridge renders glTF only (R0)       | `SpatialView2` reports `NotSupported`; v1 SceneKit path compiles |
| Web      | ✅            | ⏸ parked (v1 WebXR engine kept, off the build) | ⏸ parked (Three.js preview kept, off the build) | revisit post-R8 |

## Modules

| Module                      | Description                                                        |
|-----------------------------|--------------------------------------------------------------------|
| `spatial-core`              | Math primitives (Vec3, Quaternion, Transform, Matrix4), units, colors |
| `spatial-tracking`          | **v2** tracking contract: `TrackingProvider`, `TrackingFrame`       |
| `spatial-tracking-arcore`   | **v2** ARCore tracking-only provider (Android)                      |
| `spatial-render`            | **v2** renderer contract: `SceneRenderer`, `SceneData` payload types |
| `spatial-render-filament`   | **v2** Filament renderer (Android JNI; iOS via `FilamentBridge`)    |
| `spatial-scene`             | Scene graph, `SpatialSession2` / `SpatialRuntime2`, interaction, glTF |
| `spatial-dsl`               | Kotlin DSL builders and extensions                                 |
| `spatial-compose`           | Compose Multiplatform integration (`SpatialView2`, v1 `SpatialView`) |
| `spatial-engine`            | v1 merged engine contract (compatibility layer during the rewrite)  |
| `spatial-engine-arcore`     | v1 ARCore + GLES renderer (Android)                                 |
| `spatial-engine-arkit`      | v1 ARKit + SceneKit renderer (iOS)                                  |
| `spatial-engine-webxr`      | v1 WebXR + Three.js renderer — **off the build** (parked)           |
| `spatial-engine-preview`    | v1 browser orbit-camera preview — **off the build** (parked)        |

## Requirements

- **Kotlin**: 2.3 (see `gradle/libs.versions.toml`)
- **Compose Multiplatform**: 1.9
- **Android**: API 24+, an ARCore-supported device; Filament needs OpenGL ES 3.0+
- **iOS**: iOS 16.6+, physical device for AR (ARKit does not run in the Simulator)
- **Filament**: pinned to one version (currently 1.74.0) across the Android
  Maven artifacts, the iOS release archive and the `matc` host tool —
  compiled `.filamat` materials are tied to the `matc` version

### iOS prerequisites

The Xcode project links `native/filament-bridge/dist/FilamentBridge.xcframework`,
a **build output that is not in git**. On a fresh clone run

```bash
scripts/build-filament-bridge.sh   # downloads the pinned Filament iOS release and builds the bridge
```

once before opening `iosApp` in Xcode (`scripts/run-ios.sh` does this
automatically). The Kotlin framework is header-only against the bridge, so a
green Gradle iOS build does **not** prove the app links.

## Building

```bash
# Compile and check every module on the build (unit tests + ktlint)
./gradlew build

# Publish the library to Maven Local
./gradlew publishToMavenLocal

# Unit tests only (JVM host)
./gradlew :spatial-core:jvmTest :spatial-engine:jvmTest :spatial-scene:jvmTest \
          :spatial-dsl:jvmTest :spatial-compose:jvmTest :spatial-tracking:jvmTest \
          :spatial-render:jvmTest :spatial-render-filament:testDebugUnitTest

# Rebuild the Filament materials after editing a .mat (needs the matc host tool)
scripts/compile-materials.sh
```

## Design Principles

1. **Compose-like DSL** — Familiar to Compose developers
2. **Shared logic, one renderer** — Scene, DSL and interaction are shared Kotlin; platforms contribute tracking only
3. **Progressive complexity** — Simple things easy, complex things possible
4. **Type safety** — Leverage Kotlin's type system
5. **Contract-first** — The tracking and renderer contracts drive design
6. **Honest capabilities** — `supportsX = false` beats a broken fake

## Roadmap

The v2 plan is **[docs/V2_REALISM_REWRITE.md](docs/V2_REALISM_REWRITE.md)**
(R0–R8). Done and device-validated on Android: R0 renderer spike, R1 ARCore
tracking + camera background, R3 scene graph/DSL port (`SpatialSession2`,
`SpatialView2`), R4 HDR image-based lighting + animated glTF, R5 depth
occlusion + shadow maps. Open: **R2 ARKit adapter** (needs an iPhone), R6
interaction parity review, R7 geospatial anchors, R8 "creatures in the park"
sample + performance pass. The v1 milestone history is in
[PRODUCTION_PLAN.md](PRODUCTION_PLAN.md). The binary-compatibility validator
is suspended until R8; the first Maven Central release follows it.

## Documentation

| Document                                                 | Description                               |
|----------------------------------------------------------|-------------------------------------------|
| **[PRODUCTION_PLAN.md](PRODUCTION_PLAN.md)**             | Milestone plan and current progress       |
| **[docs/USAGE_EXAMPLES.md](docs/USAGE_EXAMPLES.md)**     | Comprehensive examples (basic → advanced) |
| **[spatial-dsl/DSL_GUIDE.md](spatial-dsl/DSL_GUIDE.md)** | Complete DSL reference                    |
| **[.claude/CLAUDE.md](.claude/CLAUDE.md)**               | Project principles and philosophy         |

## Contributing

Contributions welcome! Please:

1. Read [.claude/CLAUDE.md](.claude/CLAUDE.md) for project principles
2. Check [PRODUCTION_PLAN.md](PRODUCTION_PLAN.md) for what's in flight
3. Run tests before submitting: `./gradlew test`
4. Follow Kotlin coding conventions

## License

[Apache-2.0](LICENSE)

## Credits

Built with:

- [Kotlin Multiplatform](https://kotlinlang.org/docs/multiplatform.html)
- [Compose Multiplatform](https://www.jetbrains.com/lp/compose-multiplatform/)
- [ARCore](https://developers.google.com/ar) (Android)
- [WebXR](https://www.w3.org/TR/webxr/) + [Three.js](https://threejs.org/) (Web)
- [ARKit](https://developer.apple.com/arkit/) + SceneKit (iOS)
