package com.spatialkit.tracking

/**
 * Thrown by [TrackingProvider.initialize] when the platform AR runtime cannot
 * be used, with a typed [reason] so the UI layer can react without parsing
 * messages (install prompts, settings deep links, "not supported" screens).
 */
public class TrackingUnavailableException(
    public val reason: Reason,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    public enum class Reason {
        /** The device cannot run the AR runtime at all. */
        DEVICE_NOT_SUPPORTED,

        /**
         * The AR runtime needs to be installed or updated and an install flow
         * was launched. The provider is left uninitialized; call
         * [TrackingProvider.initialize] again once the host resumes.
         */
        INSTALL_REQUESTED,

        /**
         * The AR runtime needs to be installed or updated but no install flow
         * could be launched (no Activity available); the host must run the
         * platform install prompt itself and then re-initialize.
         */
        INSTALL_REQUIRED,

        /** The user declined to install the AR runtime. */
        INSTALL_DECLINED,

        /** The camera (or another required) permission was not granted. */
        PERMISSION_DENIED,

        /** Availability could not be determined (network/Play Services error). */
        UNKNOWN,
    }
}
