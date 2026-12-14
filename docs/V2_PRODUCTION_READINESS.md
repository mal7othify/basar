# Basar v2 — Production-Readiness Review and Plan

Reviewed 2026-12-15 on branch `v2-realism` (working tree, including uncommitted changes).
Scope: all v2 modules (`spatial-core`, `-tracking`, `-tracking-arcore`, `-render`, `-render-filament`,
`-scene`, `-dsl`, `-compose`), `native/filament-bridge`, build, CI, publishing and docs. v1
`spatial-engine*` was reviewed only as a dependency to remove.

Findings come from reading the code. Items marked **(device)** need confirmation on a phone.

---

## 1. Verdict

The architecture is right and should be kept: the tracking/render split, the pull-based runtime
(tick → gestures → `onFrame` → snapshot → render), retained-mode `SceneGraphSync`, honest capability
reporting, typed `TrackingUnavailableException`, and Filament version pinning are all sound.

The branch is **not release-ready**. Four things stand between it and a first public artifact:

1. **Lifecycle and error recovery are fragile.** A denied permission, a cancelled start or a lost
   camera leaves the ARCore provider permanently dead, and some failures are never reported.
2. **The public API is still a v1/v2 hybrid.** v2 signatures are built from v1 types
   (`EngineError`, `FrameData`, `HitTestResult`), public names carry a `2` suffix, and most payload
   types are data classes that cannot grow without breaking binary compatibility.
3. **iOS runs on the v1 path.** iOS works today through the v1 `SpatialView` (ARKit + SceneKit). The
   v2 iOS path (`SpatialView2` / Filament bridge) is a stub until R2, so v1 must stay until then.
4. **Release plumbing is unproven.** Nothing has been published, the binary-compatibility validator is
   off, no consumer smoke test exists, and 72 files of work are uncommitted.

Recommended route (revised 2026-12-15 after review: iOS and web are confirmed working): fix
correctness, take v1 *types* out of the v2 API without deleting the v1 iOS path, freeze the API, then ship
`0.1.0-alpha01` with Android on v2 and iOS on v1. v1 is deleted when R2 lands; `1.0.0` waits for R8.

---

## 2. Findings

### 2.1 Blockers

| # | Area | Finding | Where |
|---|------|---------|-------|
| B1 | Tracking | `Failed` is a terminal state. `initialize()` accepts only `Uninitialized`/`Disposed`, `start()` only `Ready`. After a denied permission, a `CameraNotAvailableException` on resume, or a cancelled start, every retry throws `IllegalStateException`. The half-built ARCore `Session` also stays open. | `ARCoreTrackingProvider.kt:166-169, 241-253, 356` |
| B2 | Tracking | `catch (e: Exception)` in the provider and in `SpatialView2` swallows `CancellationException`. Leaving the screen mid-start bricks the provider (B1) and calls `onError` on a disposed view. | `ARCoreTrackingProvider.kt:241`, `SpatialView2.kt:132, 167` |
| B3 | Tracking | Camera loss mid-session is silent: `update()` sets `Failed` and returns null forever. Nothing observes `provider.state`, so the app shows a frozen view with no `onError`. | `ARCoreTrackingProvider.kt:433-439` |
| B4 | Compose/DSL | DSL anchors never reach the session. `SpatialView2` builds a temporary scene and copies only `nodes`; `anchorToPlane {}` / `anchorAtPosition {}` content stays invisible forever. No demo uses DSL anchors, so nothing caught it. | `SpatialView2.kt:81-95` |
| B5 | API | v2 public signatures use v1 types (`EngineError`, `FrameData`, `HitTestResult`, `RaycastResult`). `FrameData` drops depth, HDR light and the cubemap. Publishing this, then deleting v1, breaks every `onFrame`/`onError` lambda. | `SpatialSession2.kt:5-10, 146-165` |
| B6 | iOS packaging (v2 only; downgraded to major) | The published iOS klib of `spatial-render-filament` is header-only against `FilamentBridge`; the xcframework lives in a gitignored `dist/` and is not distributed. A Maven consumer cannot link. | `spatial-render-filament/build.gradle.kts:22-32` |
| B7 | iOS (v2 only; downgraded to major — iOS ships via v1) | `submitScene` and `render` are silent no-ops on iOS; every DSL primitive vanishes and no capability flag says so. | `iosMain/.../FilamentRenderer.kt:64-77` |
| B8 | Release | 43 modified + 29 deleted + 8 untracked files are uncommitted (about 1,200 added lines). The branch head does not contain the code that was reviewed. | `git status` |

### 2.2 Major — correctness and lifecycle

| # | Finding | Where |
|---|---------|-------|
| M1 | Start, resume and pause are not serialised. A pause during a suspended `start()` is a no-op, and the session then resumes in the background; a resume during start calls `initialize` twice. | `SpatialRuntime2.kt:43-55`, `SpatialView2.kt:145-176` |
| M2 | A `config` change re-runs the start effect, but the running runtime ignores it while `lastConfig` is overwritten — `occlusionActive` can report true with depth off. `onSessionReady` fires again (FurnitureDemo adds a second chair). | `SpatialView2.kt:106-113` |
| M3 | The scene is keyed on `content` lambda identity and a rebuild calls `scene.clear()`, wiping imperatively added nodes and all node state. | `SpatialView2.kt:81, 93` |
| M4 | Planes, anchors, images and light are emptied whenever the camera is not `TRACKING`. Anchors lose their pose on any transient drop, `onLost` never fires, and all shadow catchers are destroyed and rebuilt. | `ARCoreTrackingProvider.kt:485-493` |
| M5 | Display rotation is pushed only from `onResized`. A 180° flip does not resize, so the camera image and hit tests stay upside down **(device)**. | `SpatialView2.android.kt:82` |
| M6 | The whole Filament + ARCore stack lives in a keyless `remember`. Without `configChanges` in the host manifest, every rotation destroys the session and anchors. Undocumented. | `SpatialView2.android.kt:30` |
| M7 | Bad content crashes the frame thread and re-throws every frame: undecodable texture, bad GLB, invalid custom mesh. The texture case also leaks the entity and buffers. Custom-mesh indices are never range-checked. `SceneRenderer` has no error channel. | `SceneGraphSync.kt:338, 375, 445`, `PrimitiveMeshes.kt:44-70` |
| M8 | Capsules render as ellipsoids (unit sphere scaled non-uniformly), with an off-by-one ring index in the lower hemisphere. | `PrimitiveMeshes.kt:38, 238` |
| M9 | Any `AnimationState` change restarts the clip: changing `speed` jumps, pause → play restarts. | `SceneGraphSync.kt:465-468` |
| M10 | Materials use matc's default `flipUV = true` while `SceneData` promises top-left UVs; the camera quad appears compensated by an NDC x-mirror that only holds in portrait **(device — check textured primitives and landscape)**. | `materials/*.mat`, `ARCoreTrackingProvider.kt:155-161` |
| M11 | `Session.createAnchor` throws until tracking is established and the session retries every tick, logging a stack trace per tick. Plane-attached anchors are unreachable through the contract, so `AnchorType.Plane` becomes a free-space anchor. | `ARCoreTrackingProvider.kt:556-582` |
| M12 | `Factory.kt` exposes `ArCoreApk.InstallStatus` although ARCore is an `implementation` dependency, and returns `TrackingProvider`, hiding the texture/geometry wiring the provider needs to produce frames. | `tracking-arcore/.../Factory.kt:32-47` |
| M13 | Renderer entry points other than `render` lack the `disposed` guard; `UbershaderProvider` is never destroyed. | `FilamentRenderer.kt:76, 157-269` |

### 2.3 Major — API to settle before the freeze

- **`2` suffixes:** `SpatialView2`, `SpatialSession2`, `SpatialRuntime2`, `SpatialSurface2`,
  `rememberSpatialStack2`.
- **Accidentally public:** `SpatialSession2.runtime` (its `onFrame` var can be clobbered), `FrameTicker`,
  `SpatialAnchor` constructor and `update()`, scope constructors, `SpatialNode.children` (returns the
  backing `MutableList`), `ModelHandle.create`, `Context.findActivity()`.
- **Data classes that cannot grow:** `TrackingConfig`, `TrackingCapabilities`, `DetectedPlane`,
  `HitTestResult`, `RenderCapabilities`, `SceneNode.Mesh`/`Group`, `MaterialData`, `AnimationState`,
  `TextureSampler`, and the `EngineError` variants.
- **Accepted but ignored:** `AnimationState.crossfadeSeconds`, base-colour and PNG alpha (materials are
  opaque), `TextureData.mimeType`, `LIT` vs `PBR`, `TrackingConfig.geospatial`.
- **Unimplemented surface:** `persistAnchor` / `resolveAnchor` / `deletePersistedAnchor`,
  `supportsGeospatial`, `maxAnchors`.
- **R0 leftovers:** the `loadModel` / `ModelHandle` API duplicates `SceneNode.Model`;
  `FilamentRenderer(context: Context?, sharedEglContext: Any?)` is untyped.
- **Not ARKit-ready:** iOS `CameraImage`/`DepthImage` need a manual release but `TrackingFrame` has no
  `release()`; the UV transform lives on the Android image type only.
- **Error model:** install-required, install-declined and unknown failures collapse into
  `InitializationFailed(reason: String)` with no cause. ARCore exceptions leak out of `start()`.
- **DSL marker:** `@SpatialDsl` is on scopes but not node receivers, so `sphere {}` inside `cube {}`
  compiles and silently adds a root node.
- **Threading wording:** KDoc says "render thread"; the v2 frame thread is the main thread and demos rely
  on that. State it as contract.

### 2.4 Performance (per-frame path)

- The provider redoes everything at display rate (60–120 Hz) against a 30 fps camera: trackable
  enumeration, plane mapping, light arrays, depth copy and Filament re-upload. `lastTimestamp` is declared
  and unused. `ARCoreTrackingProvider.kt:469-496, 590-623`
- The scene graph is fully re-snapshotted every vsync, allocating a `SceneNode`, `Transform`, material and
  geometry per node, even when static. `SpatialScene.kt:219-225`
- GLB parsing, texture decode and mip generation run synchronously on the frame thread; each `Model` node
  builds its own `FilamentAsset` although the contract promises caching by `contentKey`.
  `SceneGraphSync.kt:372-449`
- Each primitive node builds its own vertex/index buffers; `PlaneShadowCatchers` and `IblManager`
  allocate or rebuild per frame.
- `SpatialNode.worldScale` is 3^depth.

### 2.5 Build, publishing, CI, docs

- **Maven coordinates.** `GROUP=com.spatialkit` requires proving ownership of `spatialkit.com` to Sonatype.
  Not verified in this review — see decision D2.
- **Binary-compatibility validator** is off and there are no `api/` dumps.
- **No consumer test.** Nothing proves a project can depend on the published artifacts.
- **Filament version lock is not enforced.** `.filamat` files are tied to 1.74.0 but Filament is a plain
  `api` dependency; a consumer resolving a newer Filament fails at first material load. Assets sit at the
  generic `assets/materials/`, which an app can shadow.
- **No library manifest.** v2 modules declare no camera permission or `com.google.ar.core` meta-data;
  the README leaves both to the app without saying so precisely.
- **Stray publications.** `spatial-tracking` publishes a `jvm` target with empty placeholder image
  classes; `spatial-core` still builds `js(IR)` with Karma while every other module dropped web.
- **CI** cannot detect `.filamat` drift from `.mat` sources, and does not prove the Xcode app links.
  The Claude review workflow prompt still describes the v1 layering.
- **Release workflow** publishes every module with `mavenPublish`, including v1 engines.
- **Docs.** Public KDoc speaks in R0–R5 milestone terms; `rememberSpatialNode` KDoc shows mutation from a
  `LaunchedEffect`, contradicting the update model. No `CONTRIBUTING.md` or `SECURITY.md` (README links
  "Contributing"). `docs/archive` holds 24 v1 status files.
- **Local gate fails.** `./gradlew allTests ktlintCheck`, the release workflow's gate, is red — see §6.

### 2.6 Test gaps

- `spatial-tracking-arcore`, `spatial-render`: no tests. `spatial-compose`: one test file.
- No test covers `SpatialView2` (cancellation, config change, pause during start, install retry, rebuild).
- No DSL-anchor-through-session test (would have caught B4).
- `SceneGraphSync`'s diff is untestable because it is fused to the Filament `Engine`.
- No shared contract suite that both the ARCore and the future ARKit provider must pass.

---

## 3. Decisions needed

| # | Decision | Recommendation |
|---|----------|----------------|
| D1 | First release scope: Android-only alpha now, or wait for iOS? | **Android-only `0.1.0-alpha01`.** iOS needs an iPhone and the bridge packaging; do not hold Android for it. |
| D2 | Maven group: keep `com.spatialkit` or use `io.github.mal7othify`? | Keep `com.spatialkit` only if you control the domain; otherwise switch the *group* now and keep the Kotlin package. Changing coordinates after a release is painful. |
| D3 | Delete v1 before the first publish, or after R2 as currently planned? | **Resolved: after R2.** iOS relies on v1 `SpatialView`. Instead, move the shared types (`EngineError`, hit/raycast results, `SceneRaycaster`) out of `spatial-engine` into v2 modules, with typealiases left in `spatial-engine` so v1 compiles unchanged. |
| D4 | iOS targets in the alpha? | **Resolved: iOS ships on v1 `SpatialView`.** Do not advertise `SpatialView2` or `spatial-render-filament` on iOS until R2 and D5. |
| D5 | How to ship `FilamentBridge.xcframework`: SwiftPM binary target, CocoaPods, or bundled in the klib? | SwiftPM binary target attached to GitHub Releases, with a checksum; document the one-line Xcode step. Decide at Phase 5. |
| D6 | Is a `config` change on a live `SpatialView` supported? | No for the alpha: document config as fixed for the view's lifetime and remove it from the effect key. Revisit with demand. |

---

## 4. Plan

Phases are ordered by dependency. Each ends with a gate; nothing in a later phase starts a release.

### Phase 0 — Make the branch a trustworthy baseline (0.5 day)

1. Commit the working tree in logical commits: web-tier removal, ARCore availability flow, animator fix,
   occlusion-active, docs. (B8)
2. Get `./gradlew allTests ktlintCheck` green locally and on CI for the branch head. It fails today (§6):
   inject the frame ticker into `SpatialRuntime2` so Android unit tests don't touch `Choreographer`, and
   drop or fix `spatial-core`'s `js` target.
3. Update the CI review prompt to the v2 layering.

**Gate:** clean `git status`; CI green on `v2-realism`.

### Phase 1 — Correctness and lifecycle on Android (about 1.5 weeks)

Session lifecycle
1. Provider state machine: failures close the session and return to `Uninitialized` (init) or `Ready`
   (start); `initialize()` rejects `Disposed`; `dispose()` resets all cached state. (B1)
2. Rethrow `CancellationException` everywhere a generic catch wraps a suspend call. (B2)
3. Report mid-session failure: `update()` throws a typed common exception, or the runtime collects
   `provider.state`; surface it through `onError`. (B3)
4. Serialise start/stop/resume in `SpatialRuntime2` with a `Mutex` and a desired-running flag re-checked
   after each suspension; resume only sessions that started; retry start on resume after a permission
   denial. (M1)
5. Decide D6 and implement it; make `onSessionReady` fire once per session. (M2)
6. Rotation: the provider listens to `DisplayManager.DisplayListener`. Document the `configChanges`
   requirement or hoist the stack above configuration changes. (M5, M6)
7. Reset `lastFrameTimeNanos` on stop so animations do not jump after resume.

Scene and anchors
8. Build `content` against the session scene, or transfer anchors with nodes; a rebuild removes only the
   nodes the previous build created. (B4, M3)
9. Keep reporting anchors (with `PAUSED` and last pose), planes and images while tracking is degraded.
   (M4)
10. Add `planeId` to `TrackingProvider.createAnchor`; return null quietly when not tracking. Filter
    subsumed planes; stable plane ids. (M11)
11. `InteractionManager.beginTransform` clears `activeNode`; gestures emit `TransformEnd` in `finally`.
12. Replace the session error latch with rate limiting; catch `Exception`, not `Throwable`.
13. Validate `SpatialAnimator` duration.

Renderer
14. Add an error callback to `SceneRenderer`; validate textures, GLBs and custom meshes up front, skip the
    bad node, report once, leak nothing. (M7)
15. Real capsule geometry with radius and height in `GeometryData`; fix the ring index; add a test. (M8)
16. Per-model accumulated clip time; reset only when `clip` changes. (M9)
17. Guard every renderer entry point after dispose; destroy the `UbershaderProvider`; destroy old state
    when a node id changes kind. (M13)
18. Device check of UV orientation for textured primitives and the landscape camera background; set
    `flipUV: false` and drop the mirror if confirmed. (M10)

**Gate:** device pass on the Galaxy S25 Ultra covering: deny then grant permission; background during
start; camera taken by another app; 90° and 180° rotation; cover the lens for 5 s with anchors placed;
DSL-anchored content; a corrupt GLB and texture.

### Phase 2 — Decouple v2 from v1 and freeze the API (about 1.5 weeks)

> Revised: v1 stays until R2 because iOS runs on it (D3). Items 1–2 *move* types into v2 modules and leave
> typealiases in `spatial-engine`; deleting the v1 modules and the `2` suffixes moves to Phase 6.

1. Move surviving v1 code to its v2 home: `SceneRaycaster`, `screenPointToRay`,
   `generateVertexNormals`, `HitTestResult`/`RaycastResult`, anchor state types, the error type.
2. `onFrame` receives `TrackingFrame` (or a session-level frame wrapping it). Delete `TrackingBridge`,
   `SpatialSession`, `SpatialView`, `LocalSpatialEngine`, v1 `SpatialSurface`, and the
   `spatial-engine*` modules. (B5, D3)
3. Drop the `2` suffix everywhere, including tests and KDoc samples.
4. Tighten visibility on everything in the "accidentally public" list of §2.3.
5. Convert growable payload types from data classes to plain classes with explicit
   `equals`/`hashCode`/`copy` where needed; make the error hierarchy carry `cause` and a typed reason and
   document it as non-exhaustive.
6. Mark unimplemented or unstable surface with `@RequiresOptIn` annotations
   (`ExperimentalSpatialApi` for persistence/geospatial, an internal-wiring annotation for
   provider texture/geometry setters). Implement or remove each "accepted but ignored" field — at minimum
   alpha blending, since `baseColor.a` is the most visible lie.
7. Remove the R0 `loadModel`/`ModelHandle` API; give `FilamentRenderer` a typed Android constructor.
8. ARKit-readiness of the contract, before it freezes: `TrackingFrame.release()` called by the runtime in
   `finally`; UV transform on the frame; documented retention rules for frame arrays; ARCore wording out
   of common KDoc; a common tracking exception for start/runtime failures.
9. `@SpatialDsl` on node receivers so nested shape calls fail to compile.
10. Rewrite `Factory.kt`: concrete return type, no ARCore types in signatures, drop v1 helpers. (M12)
11. KDoc pass: remove milestone vocabulary, state the main-thread frame contract, fix the
    `rememberSpatialNode` sample.
12. Re-enable the binary-compatibility validator and commit `api/` dumps; add `apiCheck` to CI.

**Gate:** no `com.spatialkit.engine` import anywhere; `apiCheck` green; demos unchanged in behaviour on
device.

### Phase 3 — Tests that hold the line (about 1 week, overlaps Phases 1–2)

1. A shared `TrackingProvider` contract suite on a fake provider: retry after failure, cancellation
   during init, stop/start cycles, anchors across tracking loss, `deltaTime` after resume, frame release
   on error.
2. Extract the ARCore lifecycle state machine and pure mappers (light estimate, hit filter, state
   mapping) so they run on the JVM.
3. Extract the `SceneGraphSync` diff into a pure common planner and test it (add, remove, reparent,
   kind change, duplicate ids, visibility).
4. `spatial-render` equality tests; capsule and custom-mesh validation tests.
5. `SpatialView` tests with Compose UI test on a fake stack: cancellation, pause during start, install
   retry, content rebuild, DSL anchors through the session.
6. Write the device checklist from Phase 1's gate into `docs/DEVICE_VALIDATION.md` and run it per
   release. Add a device without ARCore and one without depth when available.

**Gate:** every Phase 1 blocker has a regression test or a checklist line.

### Phase 4 — Performance (about 1 week; this is R8's perf half)

1. Skip tracking work when `frame.timestamp` is unchanged; cache planes and rebuild from
   `getUpdatedTrackables`; re-upload depth only on a new image.
2. Scene version / per-node dirty flags with cached `SceneNode`s; the renderer skips the tree walk when
   the version is unchanged; reuse scratch collections in anchor sync.
3. Asynchronous asset loading (`asyncBeginLoad`/`asyncUpdateLoad`, off-thread decode) and one
   `FilamentAsset` per `contentKey` with instances.
4. Shared vertex/index buffers per primitive type; allocation-free shadow-catcher updates; rebuild IBL
   only past a change threshold.
5. Measure before and after: frame time percentiles, allocations per frame, and a 10-minute thermal run.
   Record numbers in the repo.

**Gate:** steady-state frame path allocates nothing on a static scene; no frame over budget when a model
loads; numbers written down.

### Phase 5 — Packaging and release engineering (3–4 days)

1. Settle D2; verify the namespace on the Central Portal; publish a `-SNAPSHOT` first.
2. Publish only v2 modules. Drop the `spatial-tracking` JVM placeholder publication (keep the JVM target
   for tests only, or give it real stubs); decide whether `spatial-core` keeps `js`.
3. Filament: `strictly` version constraint and a namespaced asset path
   (`assets/com.spatialkit.render.filament/…`).
4. Library manifest in `spatial-tracking-arcore`: camera permission and `com.google.ar.core` set to
   `optional`, so apps opt into `required`. Document it.
5. A consumer smoke test in CI: `publishToMavenLocal`, then build a minimal sample project against the
   artifacts.
6. CI check that committed `.filamat` files match the `.mat` sources (fetch `matc` for the runner).
7. Release workflow: `apiCheck` in the gate; dry-run on a tag in a fork or with the staging-only task.
8. Docs: README install section with real coordinates and the manifest requirements; move v1 history
   out of the root; add `CONTRIBUTING.md` and `SECURITY.md`; collapse `docs/archive`; CHANGELOG entry for
   the alpha.

**Gate:** tag `v0.1.0-alpha01` → artifacts on Maven Central → the sample project resolves them from
Central and runs on device.

### Phase 6 — iOS (R2 and the iOS halves of R4/R5; needs an iPhone)

1. Implement `submitScene`/`render` in the bridge, or add the capability flag and fail loudly meanwhile.
   (B7)
2. `spatial-tracking-arkit` against the frozen contract; run the Phase 3 contract suite on it.
3. Ship the xcframework per D5; add an Xcode link step to CI. (B6)
4. Bridge parity: guard `fbr_make_view`, align near plane and auto-fit with Android.
5. Device validation with the same checklist. Release as `0.2.0-alpha01`.

### Phase 7 — Remaining roadmap to 1.0

R6 interaction parity review, R7 geospatial (stays behind `ExperimentalSpatialApi` and in its own module),
R8 sample. Promote to beta once both platforms pass the checklist; `1.0.0` when the API has survived one
beta cycle without a break.

---

## 5. Suggested order and effort

| Phase | Effort | Needs |
|-------|--------|-------|
| 0 Baseline | 0.5 day | — |
| 1 Correctness | ~1.5 weeks | Android device |
| 2 v1 removal + API freeze | ~1.5 weeks | D3, D6 |
| 3 Tests | ~1 week, overlapping | — |
| 4 Performance | ~1 week | Android device |
| 5 Packaging + alpha release | 3–4 days | D1, D2, Sonatype account |
| 6 iOS | 3–4 weeks | iPhone, D4, D5 |

Phases 0–3 and 5 are the minimum for the Android alpha (about four weeks). Phase 4 can trail the alpha if
the performance numbers on the current demos are acceptable, but item 3 (async loading) is user-visible
and should not slip far.

## 6. Progress log

### 2026-12-15 — Phase 0 and most of Phase 1

Committed the existing working tree as a baseline (`33c6d72`), then:

- **Gate:** Android unit tests no longer touch `Choreographer` (internal `FrameSource` injected into
  `SpatialRuntime2`/`SpatialSession2`; tests use `ManualFrameSource`). The `spatial-core` browser-test
  failure was a stale nested webpack in `build/js` (local build output), not a repo problem; the test
  itself needs Chrome, which the CI runner has. `kotlin.mpp.enableCInteropCommonization=true` fixes the
  `spatial-render-filament` `iosMain` metadata compile that `assemble`/publishing run.
- **B1/B2/B3:** ARCore provider failures close the session and are retryable; cancellation passes through
  (provider and `SpatialView2`); camera loss mid-session pauses the session, the runtime stops its loop and
  reports `TrackingFailedException` → `EngineError.SessionFailed`; `start()` retries it.
- **B4/M3:** `SpatialView2` transfers DSL anchors (new `SpatialScene.addAnchor`), and a rebuild removes only
  what the previous build added.
- **M1/M2:** start/stop serialized with a `Mutex` and a stop generation; a pause during start wins;
  starts that failed for a user-fixable reason (permission, install, camera busy) retry on resume. Config is
  fixed at first initialization (`SpatialRuntime2.activeConfig`); `occlusionActive` uses it.
- **M4:** anchors always reported (last pose + `PAUSED`); planes and tracked images persist through a
  tracking drop; subsumed planes filtered.
- **M5:** display rotation tracked through `DisplayManager.DisplayListener` (180° flips).
- **M7:** `SceneRenderer.setContentErrorListener` (default no-op) + `ContentError`; bad textures render
  untextured, bad GLBs/meshes are skipped, each reported once (→ `EngineError.AssetError`). Custom-mesh
  indices validated.
- **M8:** real capsules via `GeometryData.capsuleRadius` (renderer + exact raycast); ring off-by-one fixed.
  Also found and fixed: **v2 spheres rendered at twice their radius** (unit mesh radius 1 vs the shared
  diameter-1 contract used by v1 and `SceneRaycaster`).
- **M9:** animation time accumulates per model; speed/pause changes no longer restart the clip.
- **M11:** `TrackingProvider.createAnchor(pose, planeId)`; plane anchors attach to their plane, hit-test
  anchors are oriented to the surface normal, "not tracking yet" no longer logs a stack trace per tick.
- **M12:** ARCore `Factory.kt` returns the concrete provider, exposes no ARCore types, `findActivity` internal.
- **M13:** renderer entry points guarded after dispose; `UbershaderProvider` destroyed; id kind changes
  (mesh ↔ model) no longer leave a ghost.
- **Perf:** on display-rate ticks that repeat the camera frame, the provider reuses planes, tracked images
  and depth (renderer skips the re-upload) and repeats the light estimate without the cubemap.
- Smaller: frame-error reports rate-limited (1/s) instead of latched; `deltaTime` re-baselined after resume;
  `beginTransform` clears the stale drag target; gestures always emit `TransformEnd`; zero-duration
  animations no longer produce NaN transforms; `spatial-tracking` exposes coroutines as `api`.
- Tests added: runtime lifecycle (pause during start, concurrent starts, retry, mid-session failure, error
  rate limit, fixed config), plane/hit-test anchor creation, capsule geometry, sphere size.

**Still needs a device:** everything above that touches ARCore or Filament is compile- and unit-tested
only. Run the Phase 1 gate checklist on the S25 Ultra. M10 (`flipUV`) is unchanged pending that check.

## 7. Local gate result (initial review)

`./gradlew allTests ktlintCheck --continue` on the working tree: **failed** (15 min). ktlint is clean.
This is the exact gate `release.yml` runs, so a tag pushed today would not publish.

1. **`spatial-scene` Android unit tests: 3 of 81 fail** (`testDebugUnitTest` and `testReleaseUnitTest`):
   `SpatialRuntime2Test.stopStartCycleResumesWithoutReinitializingTheProvider`,
   `SpatialRuntime2Test.disposeIsIdempotentAndReleasesBoth`,
   `SpatialSession2Test.occlusionIsActiveOnlyWhenRendererProviderAndConfigAgree`.
   Cause: `SpatialRuntime2.start()` creates the Android `FrameTicker`, which calls
   `Choreographer.getInstance()` — not available in local JVM unit tests. The tests are new in the working
   tree; the JVM and iOS variants of the same tests pass.
   Fix: inject the ticker (an internal `tickerFactory` constructor parameter defaulting to `FrameTicker`)
   and pass a manual ticker in tests. Do not paper over it with `isReturnDefaultValues = true`.
2. **`spatial-core:jsBrowserTest` fails** in webpack/Karma (`The 'compilation' argument must be an
   instance of Compilation`). `spatial-core` is the only module still carrying a `js(IR)` target.
   Fix: drop `js` from `spatial-core` as was done for every other module (the web tier is parked), or fix
   the toolchain if `spatial-core` should stay web-capable.

Both are Phase 0 items.
