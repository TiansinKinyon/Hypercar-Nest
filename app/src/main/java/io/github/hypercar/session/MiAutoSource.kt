package io.github.hypercar.session

import android.content.ComponentName
import android.content.Context

internal object MiAutoSource {
    const val ID = "miauto"
    private val packages = listOf("com.miauto.app", "com.miauto.app.debug")

    fun launcher(context: Context): ComponentName? = packages.firstNotNullOfOrNull {
        context.packageManager.getLaunchIntentForPackage(it)?.component
    }
}
