package io.github.hypercar.session

import android.content.ComponentName
import android.content.Context
import io.github.hypercar.bridge.CarLinkBridge

internal object MiAutoSource {
    const val ID = "miauto"
    private val packages = listOf("com.miauto.app", "com.miauto.app.preview", "com.miauto.app.debug")
    fun ownsPackage(packageName: String) = packageName in packages

    fun installedPackages(context: Context): List<String> = packages.filter {
        runCatching { context.packageManager.getApplicationInfo(it, 0) }.isSuccess
    }

    fun launcher(context: Context): ComponentName? {
        val manager = context.packageManager
        val launchers = packages.mapNotNull { manager.getLaunchIntentForPackage(it)?.component }
        return launchers.firstOrNull { launcher ->
            runCatching {
                manager.getServiceInfo(ComponentName(launcher.packageName, CarLinkBridge.SERVICE), 0)
                    .let { it.enabled && it.exported }
            }.getOrDefault(false)
        } ?: launchers.firstOrNull()
    }
}
