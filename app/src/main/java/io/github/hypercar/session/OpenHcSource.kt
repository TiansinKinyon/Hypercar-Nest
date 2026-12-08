package io.github.hypercar.session

import android.content.ComponentName
import android.content.Context

internal object OpenHcSource {
    const val ID = "openhc"
    const val BRIDGE_SERVICE = "io.github.gcbond.openhc.bridge.HyperCarService"
    private const val PACKAGE = "io.github.gcbond.openhc"

    fun launcher(context: Context): ComponentName? =
        context.packageManager.getLaunchIntentForPackage(PACKAGE)?.component
}
