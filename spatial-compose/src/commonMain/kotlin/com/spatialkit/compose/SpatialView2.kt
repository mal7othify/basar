package com.spatialkit.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.spatialkit.dsl.SpatialSceneScope
import com.spatialkit.dsl.spatialScene
import com.spatialkit.engine.EngineError
import com.spatialkit.engine.FrameData
import com.spatialkit.scene.GltfParseException
import com.spatialkit.scene.SpatialScene
import com.spatialkit.scene.SpatialSession2
import com.spatialkit.tracking.TrackingConfig
import com.spatialkit.tracking.TrackingUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * The v2 AR view: the [SpatialView] programming model on the v2 runtime —
 * one Filament renderer fed by the platform's tracking provider.
 *
 * Semantics match v1 [SpatialView]: [content] builds the scene **once**
 * (per lambda identity); afterwards nodes are mutated imperatively from
 * [onFrame] on the frame thread. Gestures feed the session's
 * [com.spatialkit.scene.InteractionManager] and are applied per tick.
 *
 * The callbacks always see the latest lambdas passed to this composable
 * (they are read through `rememberUpdatedState`), so capturing plain
 * locals in them is safe across recompositions.
 *
 * The session pauses while the hosting lifecycle is paused (camera
 * released, frame loop stopped) and resumes with it. A start that failed
 * for a reason the user can fix outside the app (camera permission, AR
 * runtime install) is retried when the host resumes.
 *
 * [config] is read when the session first starts; tracking keeps that
 * configuration for the lifetime of this view, and later changes are
 * ignored. To switch configuration, key the view (for example with
 * `key(config) { SpatialView2(...) }`) so a new session is created.
 *
 * On Android, rotation recreates the session (anchors and imperatively added
 * nodes are lost) unless the hosting Activity handles configuration changes
 * itself (`android:configChanges="orientation|screenSize|screenLayout"`).
 *
 * On Android, a missing or outdated ARCore launches the Play Store install
 * flow and the session starts once the app resumes; an unsupported device
 * reports [EngineError.NotSupported], a missing camera permission
 * [EngineError.PermissionDenied], and a declined install
 * [EngineError.InitializationFailed].
 *
 * Platform support: Android renders through Filament + ARCore. iOS joins
 * with the R2 ARKit adapter and desktop has no AR runtime — there this
 * composable renders nothing and reports [EngineError.NotSupported] once.
 */
@Composable
public fun SpatialView2(
    modifier: Modifier = Modifier,
    config: TrackingConfig = TrackingConfig(),
    gesturesEnabled: Boolean = true,
    onSessionReady: (SpatialSession2) -> Unit = {},
    onFrame: (FrameData) -> Unit = {},
    onError: (EngineError) -> Unit = {},
    content: SpatialSceneScope.() -> Unit = {},
) {
    val currentOnFrame by rememberUpdatedState(onFrame)
    val currentOnError by rememberUpdatedState(onError)
    val currentOnSessionReady by rememberUpdatedState(onSessionReady)

    val stack = rememberSpatialStack2()
    DisposableEffect(stack) {
        onDispose { stack.dispose() }
    }
    val session = stack.session
    if (session == null) {
        LaunchedEffect(stack) { currentOnError(EngineError.NotSupported) }
        return
    }

    // The content block is a build-once description (the v1 update model):
    // it runs when the lambda identity changes, never per frame. A model
    // that fails to parse inside the block surfaces through onError.
    val built =
        remember(content) {
            try {
                BuiltScene2(spatialScene(content), error = null)
            } catch (e: GltfParseException) {
                BuiltScene2(spatialScene {}, error = e)
            }
        }

    // Transfer the built nodes AND anchors into the live session (anchored
    // DSL content only appears once the session creates its provider
    // anchor). A rebuild removes only what the previous build added, so
    // nodes the app added imperatively (placed objects) survive.
    DisposableEffect(built) {
        built.error?.let { e ->
            currentOnError(EngineError.AssetError(e.message ?: "Failed to parse model asset", e))
        }
        val nodes = built.scene.nodes
        val anchors = built.scene.allAnchors
        anchors.forEach { session.scene.addAnchor(it) }
        nodes.forEach { session.scene.add(it) }
        onDispose {
            nodes.forEach { session.scene.remove(it) }
            anchors.forEach { session.scene.removeAnchor(it) }
        }
    }

    SpatialSurface2(
        session = session,
        modifier = if (gesturesEnabled) modifier.spatialGestures(session.interactions) else modifier,
    )

    // Bumped to re-run the start effect when a start that failed for a
    // user-fixable reason should be retried (AR runtime install returned,
    // camera permission granted from settings).
    var startAttempt by remember { mutableIntStateOf(0) }
    val retryStartOnResume = remember { BooleanArray(1) }
    // Config is read once per session (see KDoc); deliberately not a key.
    val initialConfig = remember(session) { config }
    LaunchedEffect(session, startAttempt) {
        try {
            session.start(
                config = initialConfig,
                onFrame = { frame -> currentOnFrame(frame) },
                onError = { error -> currentOnError(error) },
            )
            // A pause during the start leaves the session stopped; it is
            // still ready (the lifecycle observer resumes it).
            currentOnSessionReady(session)
        } catch (e: CancellationException) {
            throw e
        } catch (e: TrackingUnavailableException) {
            when (e.reason) {
                // The platform install UI is up; not an error yet. The
                // lifecycle observer retries once the host resumes.
                TrackingUnavailableException.Reason.INSTALL_REQUESTED -> retryStartOnResume[0] = true

                TrackingUnavailableException.Reason.DEVICE_NOT_SUPPORTED -> currentOnError(EngineError.NotSupported)

                TrackingUnavailableException.Reason.PERMISSION_DENIED -> {
                    retryStartOnResume[0] = true
                    currentOnError(EngineError.PermissionDenied)
                }

                TrackingUnavailableException.Reason.INSTALL_REQUIRED,
                TrackingUnavailableException.Reason.INSTALL_DECLINED,
                TrackingUnavailableException.Reason.UNKNOWN,
                ->
                    currentOnError(
                        EngineError.InitializationFailed(reason = e.message ?: "AR runtime unavailable"),
                    )
            }
        } catch (e: Exception) {
            // e.g. the camera is held by another app: worth retrying on resume.
            retryStartOnResume[0] = true
            currentOnError(
                EngineError.InitializationFailed(
                    reason = e.message ?: "Tracking session failed to start",
                ),
            )
        }
    }

    // AR runtimes require pause/resume with the hosting lifecycle: keep the
    // camera and frame loop off while the app is backgrounded.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    DisposableEffect(lifecycle, session) {
        var pausedByLifecycle = false
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_PAUSE -> {
                        pausedByLifecycle = true
                        session.stop()
                    }

                    Lifecycle.Event.ON_RESUME -> {
                        if (retryStartOnResume[0]) {
                            // Back from the install flow or settings: run the
                            // typed start path again rather than resume().
                            retryStartOnResume[0] = false
                            pausedByLifecycle = false
                            startAttempt++
                        } else if (pausedByLifecycle) {
                            pausedByLifecycle = false
                            scope.launch {
                                try {
                                    session.resume()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    currentOnError(
                                        EngineError.SessionFailed(
                                            reason = e.message ?: "Tracking session failed to resume",
                                        ),
                                    )
                                }
                            }
                        }
                    }

                    else -> Unit
                }
            }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
}

/** A built scene plus the asset failure that emptied it, if any. */
private class BuiltScene2(
    val scene: SpatialScene,
    val error: GltfParseException?,
)

/**
 * The platform pieces behind [SpatialView2]: the tracking provider +
 * Filament renderer composed into a session, plus whatever native
 * resources they need (the shared EGL context on Android). [session] is
 * null on platforms without a v2 runtime yet.
 */
internal interface SpatialStack2 {
    val session: SpatialSession2?

    fun dispose()
}

@Composable
internal expect fun rememberSpatialStack2(): SpatialStack2

/** The platform rendering surface hosting the session's renderer. */
@Composable
internal expect fun SpatialSurface2(
    session: SpatialSession2,
    modifier: Modifier,
)
