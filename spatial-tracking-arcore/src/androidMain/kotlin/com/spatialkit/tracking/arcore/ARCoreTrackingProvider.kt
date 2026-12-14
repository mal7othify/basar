package com.spatialkit.tracking.arcore

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Surface
import androidx.core.content.ContextCompat
import com.google.ar.core.Anchor
import com.google.ar.core.ArCoreApk
import com.google.ar.core.AugmentedImage
import com.google.ar.core.AugmentedImageDatabase
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.DepthPoint
import com.google.ar.core.Frame
import com.google.ar.core.HitResult
import com.google.ar.core.Plane
import com.google.ar.core.Point
import com.google.ar.core.Session
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.NotTrackingException
import com.google.ar.core.exceptions.SessionPausedException
import com.google.ar.core.exceptions.UnavailableApkTooOldException
import com.google.ar.core.exceptions.UnavailableArcoreNotInstalledException
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException
import com.google.ar.core.exceptions.UnavailableException
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException
import com.spatialkit.core.log.SpatialLog
import com.spatialkit.tracking.AnchorState
import com.spatialkit.tracking.AnchorStatus
import com.spatialkit.tracking.CameraImage
import com.spatialkit.tracking.DepthImage
import com.spatialkit.tracking.DetectedPlane
import com.spatialkit.tracking.EnvironmentCubemap
import com.spatialkit.tracking.HitTestResult
import com.spatialkit.tracking.LightEstimate
import com.spatialkit.tracking.PlaneType
import com.spatialkit.tracking.Pose
import com.spatialkit.tracking.Quaternion
import com.spatialkit.tracking.ReferenceImage
import com.spatialkit.tracking.TrackedImage
import com.spatialkit.tracking.TrackedImageStatus
import com.spatialkit.tracking.TrackingCapabilities
import com.spatialkit.tracking.TrackingConfig
import com.spatialkit.tracking.TrackingFailedException
import com.spatialkit.tracking.TrackingFrame
import com.spatialkit.tracking.TrackingProvider
import com.spatialkit.tracking.TrackingSessionState
import com.spatialkit.tracking.TrackingState
import com.spatialkit.tracking.TrackingUnavailableException
import com.spatialkit.tracking.Vec3
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.EnumSet
import com.google.ar.core.LightEstimate as ArLightEstimate
import com.google.ar.core.Pose as ArPose
import com.google.ar.core.TrackingState as ArTrackingState

/**
 * ARCore [TrackingProvider]: the v2 tracking-only adapter (ported from v1's
 * ARCoreEngine minus all rendering — `docs/V2_REALISM_REWRITE.md` §4).
 *
 * ## Wiring with the renderer (Android specifics)
 *
 * ARCore's camera image arrives through GL external-OES textures: the
 * runtime must create texture id(s) on an EGL context *shared with the
 * renderer* and pass them via [setCameraTextureIds] before frames are
 * produced, and that EGL context must be current on the thread calling
 * [update] (ARCore binds the camera image during `Session.update()`).
 * [TrackingFrame.cameraImage] then carries the texture id plus the display
 * UV transform.
 *
 * The surface host reports size/rotation through [setDisplayGeometry].
 *
 * ## Availability and installation
 *
 * [initialize] resolves ARCore availability (polling the transient
 * `UNKNOWN_CHECKING` state) and, when the APK is missing or outdated,
 * launches the Play Store install flow on [installActivity] — the hello_ar
 * pattern. It then throws [TrackingUnavailableException] with reason
 * `INSTALL_REQUESTED` and stays uninitialized; call [initialize] again when
 * the activity resumes. Other outcomes (unsupported device, declined
 * install, missing camera permission) are typed the same way.
 */
public class ARCoreTrackingProvider(
    private val context: Context,
    /**
     * Activity used to launch the ARCore install/update flow when needed.
     * Without one, a missing ARCore fails initialization with
     * [TrackingUnavailableException.Reason.INSTALL_REQUIRED].
     */
    private val installActivity: Activity? = context.findActivity(),
) : TrackingProvider {
    /** True once an install flow was launched (ARCore must not re-prompt). */
    private var installRequested = false

    // Scratch buffers for depth copies, alternated per frame: Filament reads
    // the previous frame's direct buffer asynchronously on its backend
    // thread (PixelBufferDescriptor), so a single buffer could be
    // overwritten mid-upload. Reallocated only when the depth size changes.
    private val depthScratch = arrayOfNulls<ByteBuffer>(2)
    private var depthScratchIndex = 0
    private var depthRowScratch: ByteArray? = null
    private var session: Session? = null
    private var arConfig: Config? = null
    private var trackingConfig: TrackingConfig? = null

    private val _state = MutableStateFlow<TrackingSessionState>(TrackingSessionState.Uninitialized)
    override val state: StateFlow<TrackingSessionState> = _state.asStateFlow()

    private var _capabilities: TrackingCapabilities? = null
    override val capabilities: TrackingCapabilities
        get() =
            _capabilities ?: TrackingCapabilities(
                supportsPlaneDetection = false,
                supportsImageTracking = false,
                supportsDepth = false,
                supportsHdrLightEstimation = false,
                supportsAnchors = false,
                supportsAnchorPersistence = false,
            )

    private var cameraTextureIds: IntArray? = null
    private var textureNamesApplied = false

    private val anchorMap = LinkedHashMap<String, Anchor>()
    private var nextAnchorId = 1L

    @Volatile
    private var lastFrame: Frame? = null

    @Volatile
    private var surfaceWidth = 0

    @Volatile
    private var surfaceHeight = 0

    @Volatile
    private var displayRotation = Surface.ROTATION_0

    @Volatile
    private var displayGeometryDirty = true

    // A 180° rotation (landscape ↔ reverse landscape) does not change the
    // surface size, so onResized never fires; listen to the display itself
    // (hello_ar's DisplayRotationHelper) to keep ARCore's rotation current.
    private val displayManager: DisplayManager? = context.getSystemService(DisplayManager::class.java)
    private var displayListenerRegistered = false
    private val displayListener =
        object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit

            override fun onDisplayRemoved(displayId: Int) = Unit

            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) refreshDisplayRotation()
            }
        }

    private var lastFrameTimeNanos = 0L
    private var lastCubemapTimestampNs = 0L

    // Last plane / tracked-image lists reported while the camera was
    // tracking; repeated during a transient tracking drop so dependent
    // content (shadow catchers, image-anchored nodes) is not torn down.
    private var lastPlanes: List<DetectedPlane> = emptyList()
    private var lastTrackedImages: List<TrackedImage> = emptyList()

    // update() runs at display rate (60–120 Hz) but the camera delivers
    // ~30 fps; on ticks that repeat the previous camera frame, the derived
    // world state is reused instead of rebuilt.
    private var lastCameraTimestamp = 0L
    private var lastDepth: DepthImage? = null

    /** The latest estimate without its cubemap, repeated on ticks with no new camera frame. */
    private var lastLight: LightEstimate? = null

    // Scratch buffers for the per-frame UV transform (NDC quad corners →
    // camera texture UVs); recomputed only when display geometry changes.
    // Corner order matches the renderer's fullscreen quad (BL, BR, TL, TR);
    // x is mirrored because the Filament device-domain quad rasterizes with
    // screen-x opposite to ARCore's GL NDC convention (validated on device —
    // without the mirror the camera pass-through is left/right flipped).
    private val ndcCorners =
        floatArrayOf(1f, -1f, -1f, -1f, 1f, 1f, -1f, 1f)
    private var uvTransform: FloatArray? = null

    override suspend fun initialize(config: TrackingConfig) {
        withContext(Dispatchers.Main) {
            val current = _state.value
            check(current !is TrackingSessionState.Disposed) { "Provider is disposed" }
            // Failed is retryable here only when initialization itself failed
            // (no session); a mid-session failure is retried through start().
            check(
                current is TrackingSessionState.Uninitialized ||
                    (current is TrackingSessionState.Failed && session == null),
            ) { "Provider already initialized (state=$current)" }

            _state.value = TrackingSessionState.Initializing
            trackingConfig = config

            try {
                ensureArCoreAvailable()
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    throw TrackingUnavailableException(
                        TrackingUnavailableException.Reason.PERMISSION_DENIED,
                        "Camera permission is required for ARCore tracking",
                    )
                }

                val arSession = createSession()
                session = arSession

                val supportsHdr = arSession.supportsLightMode(Config.LightEstimationMode.ENVIRONMENTAL_HDR)
                val supportsDepth = arSession.isDepthModeSupported(Config.DepthMode.AUTOMATIC)

                val sessionConfig =
                    Config(arSession).apply {
                        lightEstimationMode =
                            when {
                                !config.lightEstimation -> Config.LightEstimationMode.DISABLED
                                supportsHdr -> Config.LightEstimationMode.ENVIRONMENTAL_HDR
                                else -> Config.LightEstimationMode.AMBIENT_INTENSITY
                            }
                        planeFindingMode =
                            if (config.planeDetection) {
                                Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                            } else {
                                Config.PlaneFindingMode.DISABLED
                            }
                        // Depth is opt-in: ARCore computes depth every frame once
                        // enabled, which costs battery/GPU even if never sampled.
                        if (config.depth && supportsDepth) {
                            depthMode = Config.DepthMode.AUTOMATIC
                        }
                        buildImageDatabase(arSession, config.referenceImages)?.let {
                            augmentedImageDatabase = it
                        }
                        focusMode = Config.FocusMode.AUTO
                        // update() runs on the vsync (main) thread. ARCore's
                        // default BLOCKING mode would stall that thread waiting
                        // for the next 30 fps camera frame (up to ~66 ms), which
                        // starves Compose input and the HUD on 90/120 Hz
                        // displays. LATEST_CAMERA_IMAGE returns immediately
                        // with the newest frame; virtual content still renders
                        // at display rate and repeats the camera image in between.
                        updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                    }
                arSession.configure(sessionConfig)
                arConfig = sessionConfig

                _capabilities =
                    TrackingCapabilities(
                        supportsPlaneDetection = true,
                        supportsImageTracking = supportsAugmentedImages(arSession),
                        supportsDepth = supportsDepth,
                        supportsHdrLightEstimation = supportsHdr,
                        supportsAnchors = true,
                        // ARCore Cloud Anchors need a Google Cloud project;
                        // deferred (honest false) until the geospatial layer.
                        supportsAnchorPersistence = false,
                        supportsGeospatial = false,
                        maxAnchors = null,
                    )

                _state.value = TrackingSessionState.Ready
            } catch (e: CancellationException) {
                // The caller went away (e.g. the view left composition while
                // the availability check was polling): not a failure.
                releaseSession()
                _state.value = TrackingSessionState.Uninitialized
                throw e
            } catch (e: Exception) {
                // Never keep a half-configured session: initialize() is retried
                // from scratch (permission granted later, install finished).
                releaseSession()
                val installPending =
                    e is TrackingUnavailableException &&
                        e.reason == TrackingUnavailableException.Reason.INSTALL_REQUESTED
                // An install flow in progress is not a failure: stay
                // uninitialized so initialize() can be retried on resume.
                _state.value =
                    if (installPending) {
                        TrackingSessionState.Uninitialized
                    } else {
                        TrackingSessionState.Failed("ARCore initialization failed: ${e.message}", e)
                    }
                throw e
            }
        }
    }

    /**
     * Resolves ARCore availability, launching the install/update flow when
     * needed. `UNKNOWN_CHECKING` is transient and polled as ARCore documents
     * (200 ms, bounded).
     */
    private suspend fun ensureArCoreAvailable() {
        val apk = ArCoreApk.getInstance()
        var availability = apk.checkAvailability(context)
        var polls = 0
        while (availability == ArCoreApk.Availability.UNKNOWN_CHECKING && polls < AVAILABILITY_MAX_POLLS) {
            delay(AVAILABILITY_POLL_MS)
            availability = apk.checkAvailability(context)
            polls++
        }
        when (availability) {
            ArCoreApk.Availability.SUPPORTED_INSTALLED -> Unit

            ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED,
            ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD,
            -> requestInstall(apk)

            ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE ->
                throw TrackingUnavailableException(
                    TrackingUnavailableException.Reason.DEVICE_NOT_SUPPORTED,
                    "This device does not support ARCore",
                )

            else ->
                throw TrackingUnavailableException(
                    TrackingUnavailableException.Reason.UNKNOWN,
                    "ARCore availability could not be determined ($availability)",
                )
        }
    }

    private fun requestInstall(apk: ArCoreApk) {
        val activity =
            installActivity ?: throw TrackingUnavailableException(
                TrackingUnavailableException.Reason.INSTALL_REQUIRED,
                "ARCore must be installed or updated, but no Activity is available for the install flow",
            )
        val status =
            try {
                // userRequestedInstall is true only for the first request: on
                // the retry after the Play Store returns, ARCore must not
                // re-prompt (and throws if the user declined).
                apk.requestInstall(activity, !installRequested)
            } catch (e: UnavailableUserDeclinedInstallationException) {
                throw TrackingUnavailableException(
                    TrackingUnavailableException.Reason.INSTALL_DECLINED,
                    "ARCore installation was declined",
                    e,
                )
            } catch (e: UnavailableDeviceNotCompatibleException) {
                throw TrackingUnavailableException(
                    TrackingUnavailableException.Reason.DEVICE_NOT_SUPPORTED,
                    "This device does not support ARCore",
                    e,
                )
            }
        if (status == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
            installRequested = true
            throw TrackingUnavailableException(
                TrackingUnavailableException.Reason.INSTALL_REQUESTED,
                "ARCore installation requested; call initialize() again when the activity resumes",
            )
        }
    }

    private fun createSession(): Session =
        try {
            Session(context, EnumSet.noneOf(Session.Feature::class.java))
        } catch (e: UnavailableException) {
            val reason =
                when (e) {
                    is UnavailableDeviceNotCompatibleException ->
                        TrackingUnavailableException.Reason.DEVICE_NOT_SUPPORTED

                    is UnavailableUserDeclinedInstallationException ->
                        TrackingUnavailableException.Reason.INSTALL_DECLINED

                    is UnavailableArcoreNotInstalledException,
                    is UnavailableApkTooOldException,
                    -> TrackingUnavailableException.Reason.INSTALL_REQUIRED

                    else -> TrackingUnavailableException.Reason.UNKNOWN
                }
            throw TrackingUnavailableException(reason, "ARCore session could not be created: ${e.message}", e)
        } catch (e: SecurityException) {
            throw TrackingUnavailableException(
                TrackingUnavailableException.Reason.PERMISSION_DENIED,
                "Camera permission is required for ARCore tracking",
                e,
            )
        }

    override suspend fun start() {
        withContext(Dispatchers.Main) {
            val current = _state.value
            if (current is TrackingSessionState.Running) return@withContext
            val arSession = session
            // Ready, or Failed after a mid-session camera loss (the session
            // is kept): both resume the platform session.
            check(
                arSession != null &&
                    (current is TrackingSessionState.Ready || current is TrackingSessionState.Failed),
            ) { "Provider not ready (state=$current)" }
            try {
                arSession.resume()
                _state.value = TrackingSessionState.Running
                if (!displayListenerRegistered) {
                    // null handler: callbacks on this (main) thread's looper.
                    displayManager?.registerDisplayListener(displayListener, null)
                    displayListenerRegistered = true
                }
                refreshDisplayRotation()
            } catch (e: CameraNotAvailableException) {
                _state.value = TrackingSessionState.Failed("Camera not available: ${e.message}", e)
                throw TrackingFailedException("Camera not available: ${e.message}", e)
            }
        }
    }

    override fun stop() {
        lastFrame = null
        // Re-baseline frame timing: the first frame after a resume must not
        // report the whole background interval as its deltaTime.
        lastFrameTimeNanos = 0L
        if (displayListenerRegistered) {
            displayManager?.unregisterDisplayListener(displayListener)
            displayListenerRegistered = false
        }
        val arSession = session ?: return
        try {
            arSession.pause()
            _state.value = TrackingSessionState.Ready
        } catch (e: Exception) {
            SpatialLog.warn(TAG, e) { "error pausing ARCore session" }
        }
    }

    override fun dispose() {
        if (_state.value is TrackingSessionState.Disposed) return
        stop()
        anchorMap.values.forEach { it.detach() }
        anchorMap.clear()
        releaseSession()
        _capabilities = null
        _state.value = TrackingSessionState.Disposed
    }

    private fun refreshDisplayRotation() {
        val rotation = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: return
        if (rotation != displayRotation) {
            displayRotation = rotation
            displayGeometryDirty = true
        }
    }

    /** Closes the platform session and forgets everything bound to it. */
    private fun releaseSession() {
        lastFrame = null
        session?.close()
        session = null
        arConfig = null
        textureNamesApplied = false
        displayGeometryDirty = true
        uvTransform = null
        lastPlanes = emptyList()
        lastTrackedImages = emptyList()
        lastCameraTimestamp = 0L
        lastDepth = null
        lastLight = null
    }

    /**
     * Supplies the GL external-OES texture id(s) the camera image is bound
     * to. Must be created on an EGL context shared with the renderer, and
     * set before frames are produced. Runtime wiring, not app API.
     */
    public fun setCameraTextureIds(ids: IntArray) {
        require(ids.isNotEmpty()) { "At least one camera texture id is required" }
        cameraTextureIds = ids.copyOf()
        textureNamesApplied = false
    }

    /**
     * Reports the rendering surface's size and display rotation
     * ([Surface.ROTATION_0]..[Surface.ROTATION_270]); ARCore uses it to
     * rotate the camera pass-through and hit-test coordinates.
     */
    public fun setDisplayGeometry(
        rotation: Int,
        widthPx: Int,
        heightPx: Int,
    ) {
        displayRotation = rotation
        surfaceWidth = widthPx
        surfaceHeight = heightPx
        displayGeometryDirty = true
    }

    override fun update(frameTimeNanos: Long): TrackingFrame? {
        val arSession = session ?: return null
        if (_state.value !is TrackingSessionState.Running) return null
        val textureIds = cameraTextureIds ?: return null

        if (!textureNamesApplied) {
            arSession.setCameraTextureNames(textureIds)
            textureNamesApplied = true
        }
        if (displayGeometryDirty && surfaceWidth > 0 && surfaceHeight > 0) {
            arSession.setDisplayGeometry(displayRotation, surfaceWidth, surfaceHeight)
            displayGeometryDirty = false
        }

        val frame =
            try {
                arSession.update()
            } catch (e: CameraNotAvailableException) {
                // Another app took the camera (or it failed). Pause so the
                // session can be resumed by start(); the runtime observes
                // Failed, stops its loop and reports the error.
                try {
                    arSession.pause()
                } catch (pauseError: Exception) {
                    SpatialLog.warn(TAG, pauseError) { "error pausing ARCore session after camera loss" }
                }
                lastFrame = null
                _state.value = TrackingSessionState.Failed("Camera lost: ${e.message}", e)
                return null
            } catch (e: SessionPausedException) {
                return null
            }
        // No camera image yet (session warming up) — the external texture is
        // undefined, so there is nothing to composite.
        if (frame.timestamp == 0L) return null
        lastFrame = frame

        if (frame.hasDisplayGeometryChanged() || uvTransform == null) {
            val uvs = FloatArray(8)
            frame.transformCoordinates2d(
                Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
                ndcCorners,
                Coordinates2d.TEXTURE_NORMALIZED,
                uvs,
            )
            uvTransform = uvs
        }

        val deltaTime =
            if (lastFrameTimeNanos > 0) (frameTimeNanos - lastFrameTimeNanos) * 1e-9f else 0f
        lastFrameTimeNanos = frameTimeNanos

        val camera = frame.camera
        val isTracking = camera.trackingState == ArTrackingState.TRACKING
        // displayOrientedPose, not pose: consistent with the display-rotated
        // view/projection matrices and with what ARKit reports, so
        // screen-space math works (the v1 lesson).
        val pose = camera.displayOrientedPose

        val newCameraFrame = frame.timestamp != lastCameraTimestamp
        lastCameraTimestamp = frame.timestamp
        if (newCameraFrame) {
            if (isTracking) {
                lastPlanes = detectedPlanes(arSession)
                lastTrackedImages = trackedImages(arSession)
            }
            // Depth only while tracking; a stale depth map would occlude
            // virtual content at the wrong pixels once the camera moves.
            lastDepth = if (isTracking) acquireDepth(frame) else null
        }
        val light: LightEstimate? =
            when {
                !isTracking -> null
                newCameraFrame -> lightEstimate(frame).also { lastLight = it?.withoutCubemap() }
                // Repeat the last estimate minus its cubemap: a cubemap is a
                // one-shot upload, and the renderer skips the IBL rebuild when
                // the harmonics are unchanged.
                else -> lastLight
            }

        val nearPlane = trackingConfig?.nearPlane ?: 0.1f
        val farPlane = trackingConfig?.farPlane ?: 100f
        val projection = FloatArray(16)
        camera.getProjectionMatrix(projection, 0, nearPlane, farPlane)
        val view = FloatArray(16)
        camera.getViewMatrix(view, 0)

        return TrackingFrame(
            timestamp = frame.timestamp,
            deltaTime = deltaTime,
            cameraPose =
                Pose(
                    position = Vec3(pose.tx(), pose.ty(), pose.tz()),
                    rotation = Quaternion(pose.qx(), pose.qy(), pose.qz(), pose.qw()),
                ),
            viewMatrix = view,
            projectionMatrix = projection,
            trackingState = camera.trackingState.toTrackingState(),
            // Planes and images persist through a transient tracking drop;
            // trackingState carries the quality.
            planes = lastPlanes,
            lightEstimate = light,
            // The texture ARCore actually wrote this frame — with multiple
            // registered names ARCore rotates through them (double-buffering),
            // and the renderer must bind the per-frame one.
            cameraImage = CameraImage(frame.cameraTextureName, uvTransform ?: FALLBACK_UVS),
            depthImage = lastDepth,
            // Anchors are always reported: ARCore keeps their last pose with
            // a PAUSED state, which is what the scene layer needs to keep
            // anchored content in place (and fire onLost) during a drop.
            anchors = anchorStates(),
            trackedImages = lastTrackedImages,
            nearPlane = nearPlane,
            farPlane = farPlane,
        )
    }

    override fun hitTest(
        screenX: Float,
        screenY: Float,
    ): HitTestResult? {
        // Contract: normalized coordinates (0,0 = top-left); ARCore expects
        // pixels, so scale by the surface size.
        if (surfaceWidth == 0 || surfaceHeight == 0) return null
        val frame = lastFrame ?: return null

        // The cached frame is superseded once update() runs again; ARCore may
        // reject hit tests against it, so guard the call.
        val hits: List<HitResult> =
            try {
                frame.hitTest(screenX * surfaceWidth, screenY * surfaceHeight)
            } catch (e: Exception) {
                SpatialLog.debug(TAG) { "hitTest on superseded frame rejected: ${e.message}" }
                return null
            }
        // The raw list includes hits on the infinite extension of detected
        // planes and arbitrary feature points — a tap that misses tracked
        // geometry can "hit" many meters away. Accept only trustworthy
        // geometry (the hello_ar filter): plane hits inside the detected
        // polygon, depth-map hits, and surface-normal-oriented point hits.
        // The list is distance-sorted, so this picks the closest valid hit.
        val hit =
            hits.firstOrNull { h ->
                when (val trackable = h.trackable) {
                    is Plane -> trackable.isPoseInPolygon(h.hitPose)
                    is DepthPoint -> true
                    is Point -> trackable.orientationMode == Point.OrientationMode.ESTIMATED_SURFACE_NORMAL
                    else -> false
                }
            } ?: return null

        val pose = hit.hitPose
        val plane = hit.trackable as? Plane
        // Plane hits: the plane normal. Depth / surface-normal point hits:
        // ARCore encodes the estimated surface normal as the hit pose's +Y.
        val normalPose = plane?.centerPose ?: pose
        val yAxis = normalPose.yAxis
        val normal = Vec3(yAxis[0], yAxis[1], yAxis[2])

        return HitTestResult(
            position = Vec3(pose.tx(), pose.ty(), pose.tz()),
            normal = normal,
            distance = hit.distance,
            planeId = plane?.let { "plane-${it.hashCode()}" },
        )
    }

    /**
     * Creates an anchor at [pose], attached to the detected plane [planeId]
     * when given (plane-attached anchors track more stably than free-space
     * ones). Returns the anchor id, or null when ARCore refused.
     */
    override fun createAnchor(
        pose: Pose,
        planeId: String?,
    ): String? {
        val arSession = session ?: return null
        val arPose =
            ArPose(
                floatArrayOf(pose.position.x, pose.position.y, pose.position.z),
                floatArrayOf(pose.rotation.x, pose.rotation.y, pose.rotation.z, pose.rotation.w),
            )
        val anchor =
            try {
                val plane =
                    planeId?.let { id ->
                        arSession
                            .getAllTrackables(Plane::class.java)
                            .firstOrNull { "plane-${it.hashCode()}" == id }
                    }
                plane?.createAnchor(arPose) ?: arSession.createAnchor(arPose)
            } catch (e: NotTrackingException) {
                // Expected until tracking is established; the scene layer
                // retries next frame. Not worth a stack trace per tick.
                return null
            } catch (e: SessionPausedException) {
                return null
            } catch (e: Exception) {
                SpatialLog.warn(TAG, e) { "createAnchor failed" }
                return null
            }
        val id = "anchor-${nextAnchorId++}"
        anchorMap[id] = anchor
        return id
    }

    override fun removeAnchor(anchorId: String) {
        anchorMap.remove(anchorId)?.detach()
    }

    // === Frame mapping internals ===

    private fun detectedPlanes(arSession: Session): List<DetectedPlane> =
        arSession
            .getAllTrackables(Plane::class.java)
            // A subsumed plane was merged into another one; ARCore keeps
            // reporting it, which would double shadow catchers and hits.
            .filter { it.trackingState == ArTrackingState.TRACKING && it.subsumedBy == null }
            .map { plane ->
                val pose = plane.centerPose
                val polygon: FloatBuffer = plane.polygon
                val polygonArray = FloatArray(polygon.remaining())
                polygon.get(polygonArray)
                polygon.rewind()

                val vertices =
                    List(polygonArray.size / 2) { i ->
                        Vec3(polygonArray[i * 2], 0f, polygonArray[i * 2 + 1])
                    }

                DetectedPlane(
                    id = "plane-${plane.hashCode()}",
                    type =
                        when (plane.type) {
                            Plane.Type.HORIZONTAL_DOWNWARD_FACING -> PlaneType.HORIZONTAL_DOWN
                            Plane.Type.HORIZONTAL_UPWARD_FACING -> PlaneType.HORIZONTAL_UP
                            Plane.Type.VERTICAL -> PlaneType.VERTICAL
                        },
                    centerPose =
                        Pose(
                            position = Vec3(pose.tx(), pose.ty(), pose.tz()),
                            rotation = Quaternion(pose.qx(), pose.qy(), pose.qz(), pose.qw()),
                        ),
                    extentX = plane.extentX,
                    extentZ = plane.extentZ,
                    vertices = vertices,
                )
            }

    private fun lightEstimate(frame: Frame): LightEstimate? {
        val estimate: ArLightEstimate = frame.lightEstimate
        if (estimate.state != ArLightEstimate.State.VALID) return null

        return when (arConfig?.lightEstimationMode) {
            Config.LightEstimationMode.ENVIRONMENTAL_HDR -> {
                val sh = estimate.environmentalHdrAmbientSphericalHarmonics
                val towardLight = estimate.environmentalHdrMainLightDirection
                val intensityRgb = estimate.environmentalHdrMainLightIntensity
                val maxComponent =
                    maxOf(intensityRgb[0], maxOf(intensityRgb[1], intensityRgb[2])).coerceAtLeast(1e-6f)

                LightEstimate(
                    // Relative luminance of the SH DC term, normalized with the
                    // same middle-grey reference as v1. Provisional scale —
                    // calibrated against real scenes in R4.
                    ambientIntensity =
                        (0.2126f * sh[0] + 0.7152f * sh[1] + 0.0722f * sh[2]) /
                            MIDDLE_GREY_PIXEL_INTENSITY,
                    ambientColor = Vec3(1f, 1f, 1f),
                    // Relative radiance → lux, scaled so 1.0 ≈ direct sun
                    // (SceneView's mapping). Calibrated in R4.
                    mainLightIntensityLux = maxComponent * MAIN_LIGHT_LUX_AT_UNIT_INTENSITY,
                    mainLightColor =
                        Vec3(
                            intensityRgb[0] / maxComponent,
                            intensityRgb[1] / maxComponent,
                            intensityRgb[2] / maxComponent,
                        ),
                    // ARCore reports the direction TOWARD the light; the
                    // contract (and Filament) wants the travel direction.
                    mainLightDirection = Vec3(-towardLight[0], -towardLight[1], -towardLight[2]),
                    sphericalHarmonics = sh,
                    environmentCubemap = acquireCubemap(frame),
                )
            }

            Config.LightEstimationMode.AMBIENT_INTENSITY -> {
                val colorCorrection = FloatArray(4)
                estimate.getColorCorrection(colorCorrection, 0)
                LightEstimate(
                    ambientIntensity = estimate.pixelIntensity / MIDDLE_GREY_PIXEL_INTENSITY,
                    ambientColor = Vec3(colorCorrection[0], colorCorrection[1], colorCorrection[2]),
                    mainLightIntensityLux = 0f,
                    mainLightColor = Vec3(1f, 1f, 1f),
                    mainLightDirection = Vec3(0f, -1f, 0f),
                )
            }

            else -> null
        }
    }

    /**
     * Copies the six RGBA16F faces of ARCore's HDR environment estimate,
     * throttled to ~1 Hz (R4): the estimate evolves slowly and the consumer
     * (Filament IBL prefiltering) is expensive. Null between refreshes —
     * the renderer keeps its last reflections.
     */
    private fun acquireCubemap(frame: Frame): EnvironmentCubemap? {
        val nowNs = frame.timestamp
        if (nowNs - lastCubemapTimestampNs < CUBEMAP_REFRESH_INTERVAL_NS) return null
        val images =
            try {
                frame.lightEstimate.acquireEnvironmentalHdrCubeMap() ?: return null
            } catch (e: Exception) {
                return null // NotYetAvailableException while the estimate warms up
            }
        try {
            if (images.size != 6) return null
            val size = images[0].width
            val bytesPerPixel = 8 // RGBA16F
            val faces =
                images.map { image ->
                    val plane = image.planes[0]
                    val src = plane.buffer
                    val rowStride = plane.rowStride
                    val tight = size * bytesPerPixel
                    val out = ByteBuffer.allocateDirect(size * tight).order(ByteOrder.nativeOrder())
                    if (rowStride == tight) {
                        out.put(src)
                    } else {
                        val row = ByteArray(tight)
                        for (y in 0 until size) {
                            src.position(y * rowStride)
                            src.get(row, 0, row.size)
                            out.put(row)
                        }
                    }
                    out.rewind()
                    out
                }
            lastCubemapTimestampNs = nowNs
            return EnvironmentCubemap(faces, size)
        } finally {
            images.forEach { it.close() }
        }
    }

    private fun acquireDepth(frame: Frame): DepthImage? {
        if (arConfig?.depthMode != Config.DepthMode.AUTOMATIC) return null
        val image =
            try {
                frame.acquireDepthImage16Bits()
            } catch (e: Exception) {
                return null // NotYetAvailableException while depth warms up
            }
        return image.use { depth ->
            val plane = depth.planes[0]
            val width = depth.width
            val height = depth.height
            val src = plane.buffer
            val rowStride = plane.rowStride
            val bytes = width * height * 2
            depthScratchIndex = (depthScratchIndex + 1) % depthScratch.size
            val out =
                depthScratch[depthScratchIndex]?.takeIf { it.capacity() == bytes }
                    ?: ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()).also {
                        depthScratch[depthScratchIndex] = it
                    }
            out.clear()
            if (rowStride == width * 2) {
                out.put(src)
            } else {
                val row =
                    depthRowScratch?.takeIf { it.size == width * 2 }
                        ?: ByteArray(width * 2).also { depthRowScratch = it }
                for (y in 0 until height) {
                    src.position(y * rowStride)
                    src.get(row, 0, row.size)
                    out.put(row)
                }
            }
            out.rewind()
            DepthImage(out, width, height)
        }
    }

    private fun anchorStates(): List<AnchorState> =
        anchorMap.map { (id, anchor) ->
            val pose = anchor.pose
            AnchorState(
                id = id,
                status =
                    when (anchor.trackingState) {
                        ArTrackingState.TRACKING -> AnchorStatus.TRACKING
                        ArTrackingState.PAUSED -> AnchorStatus.PAUSED
                        ArTrackingState.STOPPED -> AnchorStatus.LOST
                    },
                pose =
                    Pose(
                        position = Vec3(pose.tx(), pose.ty(), pose.tz()),
                        rotation = Quaternion(pose.qx(), pose.qy(), pose.qz(), pose.qw()),
                    ),
            )
        }

    private fun trackedImages(arSession: Session): List<TrackedImage> {
        if (trackingConfig?.referenceImages?.isEmpty() != false) return emptyList()

        return arSession
            .getAllTrackables(AugmentedImage::class.java)
            .map { image ->
                val status =
                    when {
                        image.trackingState != ArTrackingState.TRACKING -> TrackedImageStatus.NOT_TRACKING
                        image.trackingMethod == AugmentedImage.TrackingMethod.FULL_TRACKING ->
                            TrackedImageStatus.TRACKING
                        image.trackingMethod == AugmentedImage.TrackingMethod.LAST_KNOWN_POSE ->
                            TrackedImageStatus.LAST_KNOWN_POSE
                        else -> TrackedImageStatus.NOT_TRACKING
                    }
                val pose = image.centerPose
                TrackedImage(
                    imageId = image.name,
                    status = status,
                    pose =
                        if (status == TrackedImageStatus.NOT_TRACKING) {
                            null
                        } else {
                            Pose(
                                position = Vec3(pose.tx(), pose.ty(), pose.tz()),
                                rotation = Quaternion(pose.qx(), pose.qy(), pose.qz(), pose.qw()),
                            )
                        },
                    extentX = image.extentX,
                    extentZ = image.extentZ,
                )
            }
    }

    private fun buildImageDatabase(
        arSession: Session,
        referenceImages: List<ReferenceImage>,
    ): AugmentedImageDatabase? {
        if (referenceImages.isEmpty()) return null

        val database = AugmentedImageDatabase(arSession)
        var added = 0
        referenceImages.forEach { reference ->
            val bitmap =
                BitmapFactory.decodeByteArray(reference.imageBytes, 0, reference.imageBytes.size)
            if (bitmap == null) {
                SpatialLog.warn(TAG) { "reference image '${reference.id}' could not be decoded, skipping" }
                return@forEach
            }
            try {
                database.addImage(reference.id, bitmap, reference.physicalWidthMeters)
                added++
            } catch (e: Exception) {
                // ARCore rejects images with too few features
                SpatialLog.warn(TAG, e) { "reference image '${reference.id}' rejected by ARCore, skipping" }
            }
        }
        return if (added > 0) database else null
    }

    private fun supportsAugmentedImages(arSession: Session): Boolean =
        try {
            val imageConfig =
                Config(arSession).apply {
                    augmentedImageDatabase = AugmentedImageDatabase(arSession)
                }
            arSession.isSupported(imageConfig)
        } catch (e: Exception) {
            false
        }

    private fun Session.supportsLightMode(mode: Config.LightEstimationMode): Boolean =
        try {
            isSupported(Config(this).apply { lightEstimationMode = mode })
        } catch (e: Exception) {
            false
        }

    private fun ArTrackingState.toTrackingState(): TrackingState =
        when (this) {
            ArTrackingState.TRACKING -> TrackingState.NORMAL
            ArTrackingState.PAUSED -> TrackingState.LIMITED
            ArTrackingState.STOPPED -> TrackingState.NOT_AVAILABLE
        }

    private companion object {
        const val TAG = "ARCoreTracking"

        // ARCore's documented middle-grey reference for pixelIntensity;
        // dividing by it normalizes so 1.0 = nominal lighting (v1 contract).
        const val MIDDLE_GREY_PIXEL_INTENSITY = 0.466f
        const val CUBEMAP_REFRESH_INTERVAL_NS = 1_000_000_000L

        // ArCoreApk.checkAvailability may return UNKNOWN_CHECKING briefly;
        // ARCore documents re-querying after ~200 ms.
        const val AVAILABILITY_POLL_MS = 200L
        const val AVAILABILITY_MAX_POLLS = 10

        // ENVIRONMENTAL_HDR main-light intensity is relative radiance where
        // ~1.0 corresponds to direct sunlight; scale into lux for the
        // renderer (provisional — calibrated in R4).
        const val MAIN_LIGHT_LUX_AT_UNIT_INTENSITY = LightEstimate.NOMINAL_MAIN_LIGHT_LUX

        val FALLBACK_UVS = floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
    }
}

private fun LightEstimate.withoutCubemap(): LightEstimate =
    if (environmentCubemap == null) {
        this
    } else {
        LightEstimate(
            ambientIntensity = ambientIntensity,
            ambientColor = ambientColor,
            mainLightIntensityLux = mainLightIntensityLux,
            mainLightColor = mainLightColor,
            mainLightDirection = mainLightDirection,
            sphericalHarmonics = sphericalHarmonics,
        )
    }
