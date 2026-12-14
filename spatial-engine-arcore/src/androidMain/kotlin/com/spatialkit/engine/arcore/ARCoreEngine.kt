package com.spatialkit.engine.arcore

import android.content.Context
import android.graphics.BitmapFactory
import android.view.Surface
import com.google.ar.core.Anchor
import com.google.ar.core.ArCoreApk
import com.google.ar.core.AugmentedImage
import com.google.ar.core.AugmentedImageDatabase
import com.google.ar.core.Camera
import com.google.ar.core.Config
import com.google.ar.core.DepthPoint
import com.google.ar.core.Frame
import com.google.ar.core.HitResult
import com.google.ar.core.Plane
import com.google.ar.core.Point
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.UnavailableApkTooOldException
import com.google.ar.core.exceptions.UnavailableArcoreNotInstalledException
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException
import com.google.ar.core.exceptions.UnavailableSdkTooOldException
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException
import com.spatialkit.core.log.SpatialLog
import com.spatialkit.engine.AnchorRequest
import com.spatialkit.engine.AnchorState
import com.spatialkit.engine.AnchorStatus
import com.spatialkit.engine.DetectedPlane
import com.spatialkit.engine.EngineCapabilities
import com.spatialkit.engine.EngineConfig
import com.spatialkit.engine.EngineError
import com.spatialkit.engine.EngineState
import com.spatialkit.engine.FrameData
import com.spatialkit.engine.GLSurfaceDrivenEngine
import com.spatialkit.engine.HitTestResult
import com.spatialkit.engine.LightEstimate
import com.spatialkit.engine.PlaneType
import com.spatialkit.engine.Quaternion
import com.spatialkit.engine.RaycastResult
import com.spatialkit.engine.SceneData
import com.spatialkit.engine.SessionMode
import com.spatialkit.engine.SpatialEngine
import com.spatialkit.engine.TrackedImage
import com.spatialkit.engine.TrackedImageStatus
import com.spatialkit.engine.Vec3
import com.spatialkit.render.AnchorType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.nio.FloatBuffer
import java.util.EnumSet
import com.google.ar.core.LightEstimate as ArLightEstimate
import com.spatialkit.engine.Pose as EnginePose

/**
 * ARCore implementation of SpatialEngine.
 *
 * Uses Google ARCore for AR capabilities and Filament for rendering.
 */
public class ARCoreEngine(
    private val context: Context,
) : SpatialEngine,
    GLSurfaceDrivenEngine {
    // ARCore components
    private var session: Session? = null
    private var config: Config? = null

    // OpenGL renderer
    private var renderer: SimpleRenderer? = null

    // State management
    private val _state = MutableStateFlow<EngineState>(EngineState.Uninitialized)
    private var _capabilities: EngineCapabilities? = null
    private var currentConfig: EngineConfig? = null
    private var frameCallback: ((FrameData) -> Unit)? = null

    // Scene management
    private val anchorMap = mutableMapOf<String, Anchor>()
    private var currentScene: SceneData? = null

    // Frame timing
    private var lastFrameTime = 0L

    // Cached frame for thread-safe access (from main thread)
    @Volatile
    private var lastFrame: Frame? = null

    // Current rendering surface size in pixels (for normalized hit-test coords)
    @Volatile
    private var surfaceWidth: Int = 0

    @Volatile
    private var surfaceHeight: Int = 0

    // Set when the surface size/rotation changes (or before the ARCore session
    // exists); consumed on the GL thread in onDrawFrame(). The surface usually
    // appears before the session finishes initializing, so applying display
    // geometry only from onSurfaceChanged() would silently no-op and leave the
    // camera background with degenerate UVs (a solid color instead of video).
    @Volatile
    private var displayGeometryDirty = true

    override val state: StateFlow<EngineState> = _state.asStateFlow()

    override val capabilities: EngineCapabilities
        get() =
            _capabilities ?: EngineCapabilities(
                supportsAR = false,
                supportsVR = false, // ARCore doesn't support VR
                supportsPlaneDetection = false,
                supportsImageTracking = false,
                supportsFaceTracking = false,
                supportsHandTracking = false,
                supportsDepthOcclusion = false,
                supportsSpatialAnchors = false,
                maxAnchors = 0,
            )

    override suspend fun initialize(config: EngineConfig) {
        withContext(Dispatchers.Main) {
            SpatialLog.debug(TAG) { "=== INITIALIZE CALLED ===" }
            SpatialLog.debug(TAG) { "Current state: ${_state.value}" }

            if (_state.value != EngineState.Uninitialized && _state.value != EngineState.Disposed) {
                SpatialLog.error(TAG) { "Engine already initialized!" }
                throw IllegalStateException("Engine already initialized")
            }

            _state.value = EngineState.Initializing
            currentConfig = config
            SpatialLog.debug(TAG) { "State set to Initializing" }

            try {
                // Check ARCore availability
                SpatialLog.debug(TAG) { "Checking ARCore availability..." }
                val availability = ArCoreApk.getInstance().checkAvailability(context)
                SpatialLog.debug(TAG) { "ARCore availability: $availability" }

                if (availability != ArCoreApk.Availability.SUPPORTED_INSTALLED) {
                    SpatialLog.error(TAG) { "ARCore not available!" }
                    throw EngineError.NotSupported.toException()
                }

                // Create ARCore session
                SpatialLog.debug(TAG) { "Creating ARCore session..." }
                val arSession =
                    Session(context, EnumSet.noneOf(Session.Feature::class.java)).also {
                        session = it
                    }
                SpatialLog.debug(TAG) { "ARCore session created successfully" }

                // Configure session
                val arConfig =
                    Config(arSession).apply {
                        // Set light estimation mode
                        if (config.enableLightEstimation) {
                            lightEstimationMode = Config.LightEstimationMode.AMBIENT_INTENSITY
                        }

                        // Set plane detection
                        planeFindingMode =
                            if (config.enablePlaneDetection) {
                                Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                            } else {
                                Config.PlaneFindingMode.DISABLED
                            }

                        // Depth for occlusion (M9.3) is opt-in: ARCore computes
                        // depth maps every frame once enabled, which costs
                        // battery/GPU even if never sampled
                        if (config.enableDepthOcclusion &&
                            arSession.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
                        ) {
                            depthMode = Config.DepthMode.AUTOMATIC
                        }

                        // Image tracking (M12.2): Augmented Images database
                        // built from the configured reference images
                        buildImageDatabase(arSession, config.referenceImages)?.let {
                            augmentedImageDatabase = it
                        }

                        // Set focus mode
                        focusMode = Config.FocusMode.AUTO
                    }

                arSession.configure(arConfig)
                this@ARCoreEngine.config = arConfig

                // Initialize OpenGL renderer
                SpatialLog.debug(TAG) { "Creating renderer..." }
                renderer = SimpleRenderer(context)
                SpatialLog.debug(TAG) { "Renderer created" }

                // Check capabilities
                SpatialLog.debug(TAG) { "Checking capabilities..." }
                _capabilities = checkCapabilities(arSession)
                SpatialLog.debug(TAG) { "Capabilities: $_capabilities" }

                _state.value = EngineState.Ready
                SpatialLog.debug(TAG) { "=== INITIALIZATION COMPLETE ===" }
                SpatialLog.debug(TAG) { "State: ${_state.value}" }
            } catch (e: UnavailableArcoreNotInstalledException) {
                _state.value =
                    EngineState.Error(
                        EngineError.InitializationFailed("ARCore not installed"),
                    )
                throw e
            } catch (e: UnavailableUserDeclinedInstallationException) {
                _state.value =
                    EngineState.Error(
                        EngineError.InitializationFailed("User declined ARCore installation"),
                    )
                throw e
            } catch (e: UnavailableApkTooOldException) {
                _state.value =
                    EngineState.Error(
                        EngineError.InitializationFailed("ARCore APK too old"),
                    )
                throw e
            } catch (e: UnavailableSdkTooOldException) {
                _state.value =
                    EngineState.Error(
                        EngineError.InitializationFailed("SDK too old for ARCore"),
                    )
                throw e
            } catch (e: UnavailableDeviceNotCompatibleException) {
                _state.value =
                    EngineState.Error(
                        EngineError.InitializationFailed("Device not compatible with ARCore"),
                    )
                throw e
            } catch (e: Exception) {
                _state.value =
                    EngineState.Error(
                        EngineError.InitializationFailed("Failed to initialize ARCore: ${e.message}"),
                    )
                throw e
            }
        }
    }

    override suspend fun startSession(mode: SessionMode) {
        SpatialLog.debug(TAG) { "=== START SESSION CALLED ===" }
        SpatialLog.debug(TAG) { "Mode: $mode, State: ${_state.value}" }

        if (_state.value != EngineState.Ready) {
            SpatialLog.error(TAG) { "Engine not ready! Current state: ${_state.value}" }
            throw IllegalStateException("Engine not ready. Current state: ${_state.value}")
        }

        val arSession =
            session ?: run {
                SpatialLog.error(TAG) { "ARCore session not initialized!" }
                throw IllegalStateException("ARCore session not initialized")
            }
        SpatialLog.debug(TAG) { "Session exists, starting..." }

        // ARCore only supports AR mode
        if (mode !is SessionMode.AR) {
            _state.value =
                EngineState.Error(
                    EngineError.SessionFailed("ARCore only supports AR mode"),
                )
            return
        }

        try {
            // Resume ARCore session
            arSession.resume()
            _state.value = EngineState.Running(mode)
        } catch (e: CameraNotAvailableException) {
            _state.value =
                EngineState.Error(
                    EngineError.SessionFailed("Camera not available: ${e.message}"),
                )
        }
    }

    override fun stopSession() {
        val arSession = session ?: return

        lastFrame = null
        try {
            arSession.pause()
            _state.value = EngineState.Ready
        } catch (e: Exception) {
            SpatialLog.warn(TAG, e) { "error pausing ARCore session" }
        }
    }

    override fun dispose() {
        stopSession()
        lastFrame = null

        // Clean up anchors
        anchorMap.values.forEach { it.detach() }
        anchorMap.clear()

        // Clean up renderer
        renderer?.destroy()
        renderer = null

        // Clean up ARCore
        session?.close()
        session = null
        config = null

        _state.value = EngineState.Disposed
    }

    override fun onFrame(callback: (FrameData) -> Unit) {
        frameCallback = callback
    }

    override fun submitScene(scene: SceneData) {
        currentScene = scene

        // Process anchor requests, and detach anchors whose requests left
        // the scene so the ARCore anchor set tracks the scene's (unbounded
        // growth otherwise).
        scene.anchors.forEach { anchorRequest ->
            createAnchor(anchorRequest)
        }
        if (anchorMap.size > scene.anchors.size) {
            val requested = scene.anchors.mapTo(HashSet()) { it.id }
            val iterator = anchorMap.entries.iterator()
            while (iterator.hasNext()) {
                val (id, anchor) = iterator.next()
                if (id !in requested) {
                    anchor.detach()
                    iterator.remove()
                }
            }
        }

        // Update Filament scene
        renderer?.updateScene(scene)
    }

    override fun performHitTest(
        screenX: Float,
        screenY: Float,
    ): HitTestResult? {
        // Contract: coordinates are normalized (0,0 = top-left, 1,1 = bottom-right).
        // ARCore expects pixels, so scale by the current surface size.
        if (surfaceWidth == 0 || surfaceHeight == 0) return null
        val frame: Frame = lastFrame ?: return null

        // The cached frame is superseded once the GL thread calls update();
        // ARCore may reject hit tests against it, so guard the call.
        val hits: List<HitResult> =
            try {
                frame.hitTest(screenX * surfaceWidth, screenY * surfaceHeight)
            } catch (e: Exception) {
                SpatialLog.debug(TAG) { "hitTest on superseded frame rejected: ${e.message}" }
                return null
            }
        // Accept only trustworthy geometry (the hello_ar filter): plane hits
        // inside the detected polygon, depth-map hits and surface-normal
        // oriented feature points. Raw results include hits on the infinite
        // extension of planes — a miss can "hit" many meters away.
        val hit: HitResult =
            hits.firstOrNull { h ->
                when (val trackable = h.trackable) {
                    is Plane -> trackable.isPoseInPolygon(h.hitPose)
                    is DepthPoint -> true
                    is Point -> trackable.orientationMode == Point.OrientationMode.ESTIMATED_SURFACE_NORMAL
                    else -> false
                }
            } ?: return null

        val pose: Pose = hit.hitPose
        val plane = hit.trackable as? Plane

        // Extract normal from plane's pose if available
        val normal =
            plane?.centerPose?.let { centerPose ->
                val yAxis = centerPose.yAxis // No parameters in newer API
                Vec3(yAxis[0], yAxis[1], yAxis[2])
            } ?: Vec3(0f, 1f, 0f)

        return HitTestResult(
            position = Vec3(pose.tx(), pose.ty(), pose.tz()),
            normal = normal,
            distance = hit.distance,
            planeId = plane?.let { "plane-${it.hashCode()}" },
        )
    }

    override fun performRaycast(
        origin: Vec3,
        direction: Vec3,
    ): RaycastResult? {
        // Use renderer's raycasting (doesn't need ARCore frame)
        // This is thread-safe and works from any thread
        return renderer?.performRaycast(origin, direction)
    }

    /**
     * Call this from the rendering surface (GLSurfaceView or SurfaceView)
     * to update the AR frame and invoke callbacks.
     */
    override fun onDrawFrame() {
        val arSession = session ?: return
        val arRenderer = renderer ?: return

        if (_state.value !is EngineState.Running) {
            return
        }

        try {
            // Apply pending display geometry before updating the session; the
            // session is often created after the surface, so this cannot be
            // done reliably from onSurfaceChanged().
            if (displayGeometryDirty && surfaceWidth > 0 && surfaceHeight > 0) {
                arSession.setDisplayGeometry(getDisplayRotation(), surfaceWidth, surfaceHeight)
                displayGeometryDirty = false
            }

            // Update ARCore session
            val textureId = arRenderer.getCameraTextureId()
            arSession.setCameraTextureName(textureId)
            val frame = arSession.update()
            val camera = frame.camera

            // No camera image yet (session still warming up) — the external
            // texture is undefined, so drawing would show garbage.
            if (frame.timestamp == 0L) return

            // Cache frame for thread-safe access from main thread
            lastFrame = frame

            // ALWAYS render camera background, even when not tracking
            // This prevents the brown screen issue during initialization
            val isTracking = camera.trackingState == TrackingState.TRACKING

            if (!isTracking) {
                // Not tracking yet - just render the camera background
                // Don't invoke callbacks or render 3D scene
                arRenderer.renderCameraOnly(frame, camera)
                return
            }

            // Camera is tracking - proceed with full rendering

            // Calculate delta time
            val currentTime = System.currentTimeMillis()
            val deltaTime =
                if (lastFrameTime > 0) {
                    (currentTime - lastFrameTime) / 1000f
                } else {
                    0f
                }
            lastFrameTime = currentTime

            // Convert to FrameData
            val frameData = convertToFrameData(frame, deltaTime)

            // Invoke callback
            frameCallback?.invoke(frameData)

            // Depth image for occlusion (M9.3); null until ARCore has depth
            // for this frame. Must be closed after rendering — the depth
            // image pool is small.
            val depthImage =
                if (config?.depthMode == Config.DepthMode.AUTOMATIC) {
                    try {
                        frame.acquireDepthImage16Bits()
                    } catch (e: Exception) {
                        // NotYetAvailableException while depth warms up
                        null
                    }
                } else {
                    null
                }

            try {
                // Render full scene (camera + 3D objects)
                arRenderer.render(frame, camera, frameData.lightEstimate, depthImage)
            } finally {
                depthImage?.close()
            }
        } catch (e: CameraNotAvailableException) {
            _state.value =
                EngineState.Error(
                    EngineError.SessionFailed("Camera not available during frame: ${e.message}"),
                )
        }
    }

    /**
     * Call this when the OpenGL surface is created.
     * This initializes the renderer with a valid GL context.
     */
    override fun onSurfaceCreated() {
        renderer?.initialize()
    }

    /**
     * Get the display rotation from the window manager.
     */
    private fun getDisplayRotation(): Int =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            context.display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            (context.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager)
                .defaultDisplay.rotation
        }

    /**
     * Call this when the surface is created or changed.
     */
    override fun onSurfaceChanged(
        width: Int,
        height: Int,
    ) {
        surfaceWidth = width
        surfaceHeight = height
        renderer?.resize(width, height)

        SpatialLog.debug(TAG) { "Surface changed: ${width}x$height" }
        // Applied on the GL thread in onDrawFrame(), where the session is
        // guaranteed to exist.
        displayGeometryDirty = true
    }

    // === Private Implementation ===

    private fun convertToFrameData(
        frame: Frame,
        deltaTime: Float,
    ): FrameData {
        val camera = frame.camera
        // displayOrientedPose, not pose: the sensor pose is rotated 90°/180°
        // relative to the screen in portrait. The display-oriented pose is
        // consistent with the (display-rotated) view/projection matrices and
        // with what the ARKit and WebXR engines report, so screen-space math
        // (e.g. building tap rays from cameraPose.rotation) works.
        val pose = camera.displayOrientedPose

        return FrameData(
            timestamp = frame.timestamp / 1_000_000, // Convert nanoseconds to milliseconds
            deltaTime = deltaTime,
            cameraPose =
                EnginePose(
                    position =
                        Vec3(
                            pose.tx(),
                            pose.ty(),
                            pose.tz(),
                        ),
                    rotation =
                        Quaternion(
                            pose.qx(),
                            pose.qy(),
                            pose.qz(),
                            pose.qw(),
                        ),
                ),
            projectionMatrix = getProjectionMatrix(camera),
            viewMatrix = getViewMatrix(camera),
            trackingState = camera.trackingState.toEngineTrackingState(),
            detectedPlanes = getDetectedPlanes(frame),
            lightEstimate = getLightEstimate(frame),
            inputSources = emptyList(), // ARCore doesn't have controller input
            anchors = getAnchorStates(frame),
            trackedImages = getTrackedImages(),
        )
    }

    /**
     * Builds the Augmented Images database for image tracking (M12.2).
     * Undecodable images are skipped with a warning so one bad asset doesn't
     * take down session configuration. Returns null when there is nothing to
     * track (leaves the session's default database untouched).
     */
    private fun buildImageDatabase(
        arSession: Session,
        referenceImages: List<com.spatialkit.engine.ReferenceImage>,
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
        SpatialLog.debug(TAG) { "augmented image database: $added/${referenceImages.size} images" }
        return if (added > 0) database else null
    }

    /**
     * Per-frame state of all Augmented Images (M12.2). ARCore keeps every
     * image that was ever detected in the trackables list; images not yet
     * seen don't appear at all — matching the [FrameData.trackedImages]
     * contract.
     */
    private fun getTrackedImages(): List<TrackedImage> {
        if (currentConfig?.referenceImages?.isEmpty() != false) return emptyList()
        val arSession = session ?: return emptyList()

        return arSession
            .getAllTrackables(AugmentedImage::class.java)
            .map { image ->
                val status =
                    when {
                        image.trackingState != TrackingState.TRACKING -> TrackedImageStatus.NOT_TRACKING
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
                            EnginePose(
                                position = Vec3(pose.tx(), pose.ty(), pose.tz()),
                                rotation = Quaternion(pose.qx(), pose.qy(), pose.qz(), pose.qw()),
                            )
                        },
                    extentX = image.extentX,
                    extentZ = image.extentZ,
                )
            }
    }

    private fun getProjectionMatrix(camera: Camera): FloatArray {
        val matrix = FloatArray(16)
        val config = currentConfig
        camera.getProjectionMatrix(matrix, 0, config?.nearPlane ?: 0.1f, config?.farPlane ?: 100f)
        return matrix
    }

    private fun getViewMatrix(camera: Camera): FloatArray {
        val matrix = FloatArray(16)
        camera.getViewMatrix(matrix, 0)
        return matrix
    }

    private fun getDetectedPlanes(frame: Frame): List<DetectedPlane> {
        val arSession = session ?: return emptyList()

        return arSession
            .getAllTrackables(Plane::class.java)
            .filter { it.trackingState == com.google.ar.core.TrackingState.TRACKING }
            .map { plane ->
                val pose = plane.centerPose
                val polygon: FloatBuffer = plane.polygon
                val polygonArray = FloatArray(polygon.remaining())
                polygon.get(polygonArray)
                polygon.rewind()

                val vertices =
                    polygonArray
                        .toList()
                        .chunked(2)
                        .map { (x, z) -> Vec3(x, 0f, z) }

                DetectedPlane(
                    id = "plane-${plane.hashCode()}",
                    type =
                        when (plane.type) {
                            Plane.Type.HORIZONTAL_DOWNWARD_FACING -> PlaneType.HORIZONTAL_DOWN
                            Plane.Type.HORIZONTAL_UPWARD_FACING -> PlaneType.HORIZONTAL_UP
                            Plane.Type.VERTICAL -> PlaneType.VERTICAL
                        },
                    centerPose =
                        EnginePose(
                            position = Vec3(pose.tx(), pose.ty(), pose.tz()),
                            rotation = Quaternion(pose.qx(), pose.qy(), pose.qz(), pose.qw()),
                        ),
                    extentX = plane.extentX,
                    extentZ = plane.extentZ,
                    vertices = vertices,
                )
            }
    }

    private fun getLightEstimate(frame: Frame): LightEstimate? {
        val estimate: ArLightEstimate = frame.lightEstimate
        if (estimate.state != ArLightEstimate.State.VALID) {
            return null
        }

        // Get color correction (ARCore requires passing in an array)
        val colorCorrection = FloatArray(4)
        estimate.getColorCorrection(colorCorrection, 0)

        return LightEstimate(
            // pixelIntensity is average scene luminance where 0.466 is
            // ARCore's middle-grey reference; divide so 1.0 means "nominally
            // lit" (the cross-platform LightEstimate contract)
            ambientIntensity = estimate.pixelIntensity / MIDDLE_GREY_PIXEL_INTENSITY,
            ambientColor =
                Vec3(
                    colorCorrection[0],
                    colorCorrection[1],
                    colorCorrection[2],
                ),
            directionalIntensity = 0f, // Not available in AMBIENT_INTENSITY mode
            directionalDirection = Vec3(0f, -1f, 0f), // Default down
        )
    }

    private fun getAnchorStates(frame: Frame): List<AnchorState> =
        anchorMap.map { (id, anchor) ->
            val pose = anchor.pose
            AnchorState(
                id = id,
                status =
                    when (anchor.trackingState) {
                        TrackingState.TRACKING -> AnchorStatus.TRACKING
                        TrackingState.PAUSED -> AnchorStatus.PAUSED
                        TrackingState.STOPPED -> AnchorStatus.LOST
                    },
                pose =
                    EnginePose(
                        position =
                            Vec3(
                                pose.tx(),
                                pose.ty(),
                                pose.tz(),
                            ),
                        rotation =
                            Quaternion(
                                pose.qx(),
                                pose.qy(),
                                pose.qz(),
                                pose.qw(),
                            ),
                    ),
            )
        }

    private fun createAnchor(request: AnchorRequest) {
        // Skip if anchor already exists
        if (anchorMap.containsKey(request.id)) return

        val arSession = session ?: return

        val anchor =
            when (val type = request.type) {
                is AnchorType.Plane -> {
                    // Find the plane
                    val plane =
                        arSession
                            .getAllTrackables(Plane::class.java)
                            .firstOrNull { "plane-${it.hashCode()}" == type.planeId } ?: return

                    // Create anchor at plane center with offset
                    val pose = plane.centerPose
                    val offsetPose =
                        pose.compose(
                            com.google.ar.core.Pose.makeTranslation(
                                type.offsetFromCenter.x,
                                type.offsetFromCenter.y,
                                type.offsetFromCenter.z,
                            ),
                        )
                    plane.createAnchor(offsetPose)
                }

                is AnchorType.HitTest -> {
                    // Create anchor at hit position
                    val pose =
                        com.google.ar.core.Pose.makeTranslation(
                            type.hitPoint.x,
                            type.hitPoint.y,
                            type.hitPoint.z,
                        )
                    arSession.createAnchor(pose)
                }

                is AnchorType.World -> {
                    // Create anchor at world position
                    val pose =
                        com.google.ar.core.Pose(
                            floatArrayOf(
                                type.position.x,
                                type.position.y,
                                type.position.z,
                            ),
                            floatArrayOf(
                                type.rotation.x,
                                type.rotation.y,
                                type.rotation.z,
                                type.rotation.w,
                            ),
                        )
                    arSession.createAnchor(pose)
                }

                is AnchorType.Persistent -> {
                    // Cloud anchors not implemented in this version
                    null
                }
            }

        anchor?.let {
            anchorMap[request.id] = it
        }
    }

    private fun checkCapabilities(session: Session): EngineCapabilities {
        // Check augmented images support
        val supportsAugmentedImages =
            try {
                val imageConfig =
                    Config(session).apply {
                        augmentedImageDatabase = AugmentedImageDatabase(session)
                    }
                session.isSupported(imageConfig)
            } catch (e: Exception) {
                false
            }

        // Check face tracking support (requires front-facing camera config)
        val supportsFaceTracking =
            try {
                val faceConfig =
                    Config(session).apply {
                        augmentedFaceMode = Config.AugmentedFaceMode.MESH3D
                    }
                session.isSupported(faceConfig)
            } catch (e: Exception) {
                false
            }

        // Check depth support
        val supportsDepth = session.isDepthModeSupported(Config.DepthMode.AUTOMATIC)

        return EngineCapabilities(
            supportsAR = true,
            supportsVR = false,
            supportsPlaneDetection = true,
            supportsImageTracking = supportsAugmentedImages,
            supportsFaceTracking = supportsFaceTracking,
            supportsHandTracking = false,
            supportsDepthOcclusion = supportsDepth,
            supportsSpatialAnchors = true,
            maxAnchors = null, // ARCore imposes no fixed anchor limit
        )
    }

    // Extension functions for ARCore -> Engine type conversion
    private fun TrackingState.toEngineTrackingState(): com.spatialkit.engine.TrackingState =
        when (this) {
            TrackingState.TRACKING -> com.spatialkit.engine.TrackingState.NORMAL
            TrackingState.PAUSED -> com.spatialkit.engine.TrackingState.LIMITED
            TrackingState.STOPPED -> com.spatialkit.engine.TrackingState.NOT_AVAILABLE
        }

    private fun EngineError.toException(): Exception =
        when (this) {
            is EngineError.NotSupported -> IllegalStateException("ARCore not supported")
            is EngineError.PermissionDenied -> SecurityException("Permission denied")
            is EngineError.InitializationFailed -> IllegalStateException(this.reason)
            is EngineError.SessionFailed -> IllegalStateException(this.reason)
            else -> Exception("ARCore error: $this")
        }

    private companion object {
        const val TAG = "ARCoreEngine"

        // ARCore's documented middle-grey reference for pixelIntensity;
        // dividing by it normalizes the estimate so 1.0 = nominal lighting
        const val MIDDLE_GREY_PIXEL_INTENSITY = 0.466f
    }
}
