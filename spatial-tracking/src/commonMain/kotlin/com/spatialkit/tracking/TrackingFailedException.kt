package com.spatialkit.tracking

/**
 * A running tracking session stopped producing frames because the platform
 * session failed (for example, the camera was taken by another app or became
 * unavailable). The provider has moved to [TrackingSessionState.Failed].
 *
 * Unlike [TrackingUnavailableException], this is raised after a successful
 * start. The failure is usually transient: calling [TrackingProvider.start]
 * again (typically when the host app resumes) retries the platform session.
 */
public class TrackingFailedException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
