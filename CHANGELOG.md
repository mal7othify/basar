# Changelog

All notable changes to the `com.spatialkit` (Basar) library modules are documented here.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the
project adheres to [Semantic Versioning](https://semver.org/) once `1.0.0` ships.
Before that, minor versions may contain breaking API changes. (The
binary-compatibility validator and its `api/` dumps are suspended on the v2
branch, where every milestone intentionally breaks the unreleased API; they
return at R8.)

## [Unreleased] — v2 realism rewrite (branch `v2-realism`)

### Changed (architecture)
- The merged v1 `SpatialEngine` (tracking + rendering per platform) is split
  into `TrackingProvider` (`spatial-tracking`, per-platform, thin) and
  `SceneRenderer` (`spatial-render`, one Filament implementation in
  `spatial-render-filament`). `SpatialRuntime2` composes them per vsync;
  `SpatialSession2` / `SpatialView2` run the v1 programming model on top.
  The `SceneData` payload family moved to `spatial-render`; `spatial-engine`
  re-exports it as typealiases so v1 code still compiles.
- **Web tier parked**: `spatial-engine-webxr` and `spatial-engine-preview`
  are off the Gradle build (kept in the tree); js targets removed from the
  library modules and the demo app. The KMP template `shared` / `server`
  modules, `server.js` and the npm lockfiles/pins are gone.
- `spatial-compose` on Android now depends on `spatial-render-filament` and
  `spatial-tracking-arcore` (SpatialView2 is opinionated about its runtime).
- Filament pinned to 1.74.0 across Maven, the iOS release archive and `matc`;
  compiled `.filamat` materials are checked in once (Android asset dir).

### Added (v2, Android device-validated)
- R1: AR camera background through Filament; ARCore uses
  `UpdateMode.LATEST_CAMERA_IMAGE` so the vsync thread never blocks on the
  30 fps camera.
- R4: HDR image-based lighting from ARCore's ENVIRONMENTAL_HDR estimate
  (spherical harmonics → IndirectLight, ~1 Hz reflections cubemap, main
  light → sun) and renderer-side animated glTF (`AnimatedModelNode`,
  `gltfModel {}` DSL, `AnimationState`).
- R5: per-pixel depth occlusion via a depth-writing camera background
  (`TrackingConfig.depth`) and real shadow maps with plane shadow catchers.
- `SpatialSession2.resume()`; `SpatialView2` pauses/resumes the AR session
  with the hosting lifecycle and reports `EngineError.NotSupported` on
  platforms without a v2 runtime (iOS until R2, desktop).
- `TrackingUnavailableException` (spatial-tracking): typed initialization
  failures (device unsupported, install requested/required/declined,
  permission denied). The ARCore provider resolves `UNKNOWN_CHECKING`,
  launches the Play Store install flow on the host Activity (hello_ar
  pattern) and `SpatialView2` retries the start when the app resumes,
  mapping the other reasons to `EngineError.NotSupported` /
  `PermissionDenied` / `InitializationFailed`.
- `SpatialSession2.occlusionActive`: the effective occlusion answer
  (renderer capability + provider depth + `TrackingConfig.depth`).
- `LightEstimate.NOMINAL_MAIN_LIGHT_LUX` (spatial-tracking) and
  `Matrix4.trs(…, destination)` / `Matrix4.copyInto` (allocation-free).

### Fixed
- `SpatialAnimator` no longer writes node transforms from the calling thread
  when an animation starts; the first write happens in `update()` on the
  frame thread (the documented update model). `update()` allocates nothing
  in the steady state.
- ARCore depth copies reuse two alternating direct buffers instead of
  allocating one per frame.
- Demo: camera permission denial is handled (rationale, Settings deep link
  after "Don't ask again", re-check on resume).
- Orphan `src/jsMain` actuals in `spatial-compose`, `spatial-engine` and
  `spatial-scene` (no js target since the web tier was parked) are deleted.
- v1 ARKit engine samples the ARFrame on a wall-clock interval (250 ms)
  instead of every 60 render ticks (1 s at 60 fps, 0.5 s at 120 Hz).
- `SpatialView` / `SpatialView2` callbacks (`onFrame`, `onError`,
  `onSessionReady`) now always invoke the latest lambdas instead of the ones
  captured at first start.
- Scene lookups (`findNodeById`, `getAllNodes`) take the scene lock; they
  raced structural mutations from another thread.
- Anchored DSL content (`anchorToPlane { … }`) is hidden until the anchor
  tracks and while it is lost, instead of rendering at its raw offset.
- v2 → v1 light bridge reported the main light in lux where v1 promises a
  normalized value (1.0 ≈ nominal).
- Filament sync: hiding a group no longer destroys and re-uploads its
  subtree; `castsShadow` on a group now applies to the subtree; no
  per-frame matrix allocations; debug logging removed.
- Filament renderer: idempotent `dispose()`, all calls are no-ops after
  disposal, and surface callbacks ignore a disposed renderer (native
  use-after-free window). Native resources created in `remember {}` are
  released if the composition is abandoned.
- iOS Filament renderer reports `supportsIbl = false`, `supportsShadows =
  false` (R0 truth) instead of advertising unimplemented features.
- v1 ARCore engine: hit tests filtered to trustworthy geometry (the fix v2
  already had), anchors detached when their requests leave the scene, 32-bit
  indices honored, unit sphere radius 0.5 like every other renderer.
- v1 iOS surface no longer re-enables SceneKit automatic lighting after the
  engine installs its explicit light rig.
- Release workflow derives the version from the tag and runs the test gate;
  the four new modules have POM metadata; CI builds the v2 modules and runs
  on `v2-realism`.
- Solar System demo rebuilt its scene on every status change (unstable
  `Vec3` capture) and lost the moon.

## [Unreleased — v1 line, as of M12]

### Added (M12.3 — anchor persistence; WebXR-only, device validation pending)
- Anchor persistence across sessions behind new
  `EngineCapabilities.supportsAnchorPersistence`:
  `SpatialEngine.persistAnchor(anchorId)` returns an opaque handle to store
  app-side, `AnchorType.Persistent(handle)` recreates the anchor in a later
  session, and `deletePersistedAnchor(handle)` frees the platform storage.
  Implemented on WebXR via persistent-anchor handles (feature-detected;
  Chrome's anchors module). ARKit (world maps) and ARCore (Cloud Anchors
  require a Google Cloud project) report `false` for now.
- `AnchorType.Persistent.cloudId` renamed to `handle` — it now carries the
  engine-issued persistence handle rather than a cloud anchor id.

### Fixed (on-device iOS validation)
- iOS gestures now reach the scene: the ARSCNView interop view was
  interactive and swallowed all touches before Compose's pointer input, so
  no M8 gesture worked on iOS — no tap-to-place, no drag/pinch/twist
  (rendering was unaffected, which made the scene look fine). The view is
  now a non-interactive interop view (`UIKitInteropProperties(interactionMode
  = null)`); it only renders, and input flows through the shared
  `spatialGestures` modifier like on Android.

### Fixed (M12.3)
- The ARKit engine now honors `SceneData.anchors`: anchor requests create
  real ARAnchors (world/hit-test/plane, with plane requests resolving
  against detected planes and retrying until the plane appears), anchors
  dropped from the scene are removed from the session, and
  `FrameData.anchors` reports request-keyed `AnchorState`s. Previously iOS
  silently ignored anchor requests while reporting raw plane/generic
  ARAnchors under their UUIDs — noise that matched no request id.

### Added (M12.2 — image tracking; device validation pending)
- Image tracking behind `EngineCapabilities.supportsImageTracking`: supply
  `EngineConfig.referenceImages` (`ReferenceImage`: id, encoded PNG/JPEG
  bytes, and the image's physical width in meters — required, since ARKit
  refuses reference images without a physical size and ARCore detects much
  faster with one). Detections surface each frame as
  `FrameData.trackedImages`: center pose, measured extents, and a
  `TRACKING` / `LAST_KNOWN_POSE` / `NOT_TRACKING` status.
- ARCore builds an Augmented Images database from the configured references
  at initialize; ARKit sets `detectionImages` and
  `maximumNumberOfTrackedImages` so image poses stay live while visible.
  Undecodable or feature-poor images are skipped with a warning instead of
  failing session start. The WebXR and preview engines honestly report
  `supportsImageTracking = false`.

### Added (M12.1 — WebXR anchors + plane detection; device validation pending)
- WebXR anchors are now backed by real `XRAnchor`s: the engine requests the
  `anchors` optional feature, resolves `SceneData.anchors` requests on the XR
  frame (plane anchors are created in the plane's own `planeSpace` so they
  follow plane refinements), reports per-frame `AnchorState`s from
  `trackedAnchors` (PENDING → TRACKING/PAUSED/LOST, ERROR on rejection), and
  `delete()`s anchors dropped from the scene. Browsers without the anchors
  module fall back to fixed-pose software anchors so `AnchorType.World` /
  `HitTest` / `Plane` keep working.
- WebXR plane detection (`plane-detection` optional feature, gated on
  `EngineConfig.enablePlaneDetection`): `XRFrame.detectedPlanes` is surfaced
  as `FrameData.detectedPlanes` with stable ids, boundary polygons, extents,
  and HORIZONTAL_UP/DOWN/VERTICAL classification.
- New `PlaneRaycaster` in `spatial-engine` (commonMain): analytic ray vs
  detected-plane intersection (boundary polygon or extent rectangle) for
  engines without native arbitrary-ray real-world hit testing. The WebXR
  engine's `performHitTest` now tests detected planes with it alongside scene
  content — tap-to-place lands on real surfaces on web, matching ARCore/ARKit.

### Added (M10 — non-XR preview renderer)
- New `spatial-engine-preview` module (M10.1): `PreviewEngine` renders scenes
  with Three.js in a plain browser window — no WebXR, no AR hardware — so the
  scene DSL can be iterated on in any desktop browser. It shares the WebXR
  engine's scene synchronization (new public `ThreeSceneRenderer` in
  `spatial-engine-webxr`), so preview output matches the AR path: geometry,
  textured GLB models, blob shadows, content raycasts. Includes an orbit
  camera (`OrbitCameraModel`, pure Kotlin: drag orbits, right/shift-drag
  pans, wheel/pinch zooms), a ground grid at y = 0 that is also reported as a
  synthetic `DetectedPlane` and hit by `performHitTest`
  (`planeId = "preview-floor"`), and tap forwarding via `PreviewEngine.onTap`.
- `WebAutoEngine` (M10.2): resolves to immersive WebXR or the preview at
  `initialize()` time (the capability probe is async). `SpatialSurface` on
  web now defaults to it, replacing the render-nothing path on desktop
  browsers: the "Start AR" overlay only appears when an immersive session is
  actually supported, and preview-canvas taps feed the M8 gesture pipeline
  (`onTapMissed`/tap-to-place work in preview).

### Fixed (M10)
- WebXR custom meshes (GLB models) no longer crash the render loop with
  `RangeError: offset is out of bounds`: vertex/normal/uv buffers were copied
  through the external `Float32Array` `set` operator, which compiles to a
  `TypedArray.prototype.set(value, offset)` call and throws for negative
  coordinates. Kotlin `FloatArray`/`IntArray` are `Float32Array`/`Int32Array`
  at runtime and now pass to Three.js directly (latent since M7 — the web
  model path had not been exercised yet).

### Added (M9 — AR realism; on-device validation pending)
- Light estimation feeds renderer lighting (M9.1). `LightEstimate` is now
  normalized cross-platform: `ambientIntensity` 1.0 ≈ a nominally lit indoor
  scene (ARCore pixel intensity ÷ its 0.466 middle-grey reference, ARKit
  lumens ÷ 1000). Each engine drives its own lights from the estimate when
  `EngineConfig.enableLightEstimation` is on — **now the default**:
  - ARCore: the scene shader scales lit color by the ambient estimate and
    color-correction RGB.
  - ARKit: an explicit ambient + directional SceneKit light rig (replacing
    `autoenablesDefaultLighting`) follows the estimate's intensity and color
    temperature.
  - WebXR: the engine requests the `light-estimation` feature and an
    `XRLightProbe`; the Three.js ambient/directional lights follow the
    spherical-harmonics ambient term and primary light, and
    `FrameData.lightEstimate` is populated on web for the first time.
- Soft blob shadows (M9.2): `castsShadow` on `SpatialNode` (scene graph) and
  `SceneNode` (engine contract). Renderers ground flagged subtrees with a
  radially faded dark disc at the base of the subtree's world AABB, sized to
  its footprint — one shadow per flagged root (nested flags are ignored).
  Implemented natively per renderer (GLES shader quad, SceneKit gradient
  plane, Three.js canvas-texture plane) with matching visuals; shadows never
  occlude content and are excluded from raycasts/picking. New shared
  `SceneBounds` (`spatial-engine`) computes local/world AABBs and shadow
  casters over `SceneData` for renderers without a native bounds API.
- Depth occlusion on Android (M9.3): opt-in
  `EngineConfig.enableDepthOcclusion` enables the ARCore Depth API; the
  renderer uploads each frame's `DEPTH16` image and the scene shader fades
  virtual fragments hidden behind real-world geometry (soft 8 cm edge). Check
  `capabilities.supportsDepthOcclusion` before relying on it — it requires a
  Depth-supported Android device.

### Fixed (M9)
- The ARKit engine reported `supportsDepthOcclusion = true` (based on a
  person-segmentation check) while implementing no occlusion; the SceneKit
  backend cannot composite scene depth, so it now honestly reports `false`.

### Added (M8 — interaction/gestures; on-device validation pending)
- Node picking (M8.1): `screenPointToRay(screenX, screenY)` on `FrameData`
  unprojects a normalized screen point through the frame's actual projection
  matrix (including off-center terms from cropped AR viewports) into a world
  ray; `SpatialSession.raycastNodeAt(screenX, screenY)` picks the scene node
  under a screen point. `SceneRaycaster` in `spatial-engine` gives CPU
  raycasting over `SceneData` for every geometry type — analytic tests for the
  unit primitives (including cylinder end caps, previously missed) and
  Möller–Trumbore triangle tests for custom meshes — with group transforms
  accumulated; the ARCore renderer's raycast (previously cube/sphere/cylinder
  only, no hierarchy) now delegates to it, so tapping glTF models works on
  Android.
- Gesture recognition in `spatial-compose` (M8.2): `SpatialView` recognizes
  tap, one-finger drag, pinch and two-finger twist on the rendering surface
  (`gesturesEnabled = true` by default; disable to run your own pointer
  handling). Recognition happens on the UI thread; events are queued and
  applied to the scene on the render thread before the frame callback, per
  the scene threading contract.
- Node-level interaction API (M8.3): `onTap` handler plus modifier-style
  `draggable(mode)`, `scalable(minFactor, maxFactor)` and `rotatable(axis)`
  on `SpatialNode`, usable directly inside DSL builder blocks. Gestures on a
  mesh resolve to the nearest self-or-ancestor node with the matching
  behavior, so a group or model root covers all its meshes. Dragging follows
  detected real-world surfaces (`DragMode.DetectedSurfaces`, with a
  horizontal-plane fallback) or a pure horizontal plane
  (`DragMode.HorizontalPlane`); pinch scaling clamps relative to the node's
  base scale so repeated gestures cannot drift; twist rotates about a
  configurable axis (default up). Taps that hit no interactive node fire
  `session.interactions.onTapMissed` (e.g. tap-to-place). Custom input
  sources can submit `GestureEvent`s to `InteractionManager` directly.
- `GroupScope.node` (DSL): access the group node being built to set its
  transform or interaction behavior.
- `SpatialNode.worldPosition` is now writable: setting it converts the
  world-space point into parent-local space at any hierarchy depth.
- Sample app (M8.4): place-and-arrange flow — tap content to bounce it (via
  `onTap`), tap a surface to place a crate (via `onTapMissed`), then drag /
  pinch / twist placed crates to arrange them.

### Fixed
- ARCore renderer ignored group transforms: meshes rendered with only their
  local transform, so `GroupNode`/`ModelNode` position, rotation and scale
  were dropped on Android (glTF models rendered at the origin). Parent
  matrices now compose down the hierarchy, matching SceneKit/Three.js
  parenting on the other platforms.

### Added (M7 — textured 3D models; on-device validation pending)
- `TextureData` in the engine contract: encoded PNG/JPEG bytes plus
  `TextureSampler` (wrap and filter modes). `MaterialData.textureId` replaced
  by `baseColorTexture: TextureData?`; `MeshNode.baseColorTexture` flows into
  submitted scenes.
- `GltfLoader` rewritten on `kotlinx.serialization` (M7.1–M7.3): GLB container
  and glTF JSON with embedded buffers, correct accessor `byteOffset` /
  bufferView `byteStride` (interleaved layouts), TEXCOORD_0 UVs, PBR
  metallic-roughness materials with base-color textures and sampler modes,
  node hierarchies (TRS and matrix transforms). New API:
  `GltfLoader.load(bytes|json): GltfModel` → `GltfModel.toNode()`; malformed
  assets throw `GltfParseException` with actionable messages. No longer
  experimental.
- Texture rendering in all three engines (M7.4–M7.6): WebXR decodes via
  `createImageBitmap` into refcount-cached Three.js textures (`flipY=false`,
  sRGB color space, sampler wrap/filter mapped, disposed with the last
  user); ARCore decodes via `BitmapFactory` and uploads with `GLUtils`, with
  UV attributes and base-color sampling added to the scene shader, textures
  cached by id and freed on node removal and `destroy()`; ARKit decodes to
  `UIImage` on `SCNMaterial.diffuse` with the `multiply` slot carrying the
  base-color factor and a `Texcoord` geometry source for UVs.
- Rendering conventions documented in the engine contract (M7.7): Y-up
  right-handed meters, CCW front faces, top-left UV origin, sRGB base-color
  textures multiplied with linear factors — all matching glTF 2.0.
- `ModelNode` + `model(...)` DSL builder in scene, group, and anchor scopes
  (M7.8); `GltfModel.toNode()` now returns `ModelNode`.
- Suspend `loadGltf(bytes)` (M7.9): parses off the caller's thread and caches
  parsed models by content, so N placements of one asset parse once.
- `EngineError.AssetError` (M7.10): a model that fails to parse inside a
  `SpatialView` content block is reported through `onError` instead of
  crashing the composition or rendering a silent blank scene.
- Sample app (M7.11): textured crate demo — a GLB-style glTF with an embedded
  checkerboard texture rendered on all three platforms; tapping a detected
  surface places anchored copies (tap → hit test → anchor → model).

### Documentation
- Full documentation audit against the current API: guides now use the real
  symbol names (`Color.Red`, `detectedPlanes`, `PlaneType.HORIZONTAL_UP`,
  `EngineError` subtypes, normalized 0–1 hit-test coordinates, radians-based
  `Quaternion.fromEuler`), reflect ARKit custom-mesh support, and follow the
  documented build-once/imperative-update model. Historical phase reports and
  the superseded 2026-03 production-readiness assessment moved to `docs/archive/`.
- Roadmap extended in PRODUCTION_PLAN.md: M7 (textured 3D models — current
  focus) and future milestones M8–M13 (gestures, AR realism, preview renderer,
  2D UI in space, tracking & persistence, VR).

### Added
- Maven publishing for all `spatial-*` modules under the `com.spatialkit` group
  (Apache-2.0, sources + javadoc jars, Central Portal ready).
- `explicitApi()` across all library modules; committed binary-compatibility API dumps.
- `SpatialLog` logging facade with pluggable sink; no logging on the per-frame path.
- `EngineError.RuntimeError(message, cause)` for frame-callback failures (wrapped once).
- Observable engine state: `SpatialEngine.state: StateFlow<EngineState>` and
  `suspend fun startSession(mode)` that completes on Running/Error.
- `LocalSpatialEngine` composition local and `SpatialView(engine = …)` so apps choose
  their platform engine; Android no longer hard-bundles ARCore via `spatial-compose`.
- Animated spatial values: `Vec3.VectorConverter`, `Quaternion.VectorConverter` (nlerp
  with renormalization), short-arc `animatedSpatialVec3` / `animatedSpatialRotation`.
- Unified hit-test contract: normalized 0–1 coordinates on all platforms; WebXR
  hit-testing implemented (XRHitTestSource with Three.js raycast fallback).
- CI (build + checks), release-on-tag publishing, and Dokka docs workflows.

### Changed
- Dependency scopes corrected (`implementation` → `api`) so consumers of a single
  published artifact can reference the transitive public types.
- Hierarchy math: `worldPosition` composes parent scale correctly; `addChild` rejects
  cycles; mesh nodes with children emit group scene nodes.
- Anchor re-tracking recomputes node offsets absolutely (no drift) and anchor
  callbacks are multicast with unsubscribe handles.
- `Quaternion.lookRotation` honors its `up` parameter; forward convention documented.
- WebXR: GPU resources disposed on node removal/dispose, material/geometry diffs
  applied to cached meshes, 32-bit index buffers for large meshes, no host-page
  restyling (replaced by `onEnterXR`/`onExitXR` hooks).
- ARCore: anchors created on the GL thread inside the frame loop; near/far planes
  configurable via `EngineConfig`; deprecated display APIs replaced.

### Removed
- Committed TLS key material, ghost `spatial-renderer-canvas` module, root-level
  fix-log docs, and duplicate unit-conversion DSL in `spatial-dsl`.

## [0.1.0] — not yet released

First publishable snapshot of the library line (`0.1.0-SNAPSHOT`). See the
[production plan](PRODUCTION_PLAN.md) for the milestone history and the
[README](README.md) for current platform support.
