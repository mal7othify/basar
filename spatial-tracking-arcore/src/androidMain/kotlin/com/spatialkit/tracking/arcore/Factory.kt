package com.spatialkit.tracking.arcore

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper

/**
 * Creates the ARCore tracking provider.
 *
 * Availability, the ARCore install/update flow and the camera permission
 * check are handled by [ARCoreTrackingProvider.initialize], which reports
 * problems as typed [com.spatialkit.tracking.TrackingUnavailableException]s.
 *
 * @param context Android context (the application context is retained)
 * @param installActivity Activity hosting the ARCore install/update prompt
 *   when the APK is missing or outdated; defaults to the Activity behind
 *   [context], if any
 */
public fun createARCoreTrackingProvider(
    context: Context,
    installActivity: Activity? = context.findActivity(),
): ARCoreTrackingProvider = ARCoreTrackingProvider(context, installActivity)

/** The [Activity] behind a possibly wrapped context, or null (e.g. the application context). */
internal fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}
