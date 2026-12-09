package io.github.hypercar.carui

import android.os.Bundle
import android.view.WindowManager
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import io.github.hypercar.R
import io.github.hypercar.session.HyperCarRepo
import kotlinx.coroutines.launch

/** Replaces an empty CarPlay display while the receiver app is on the device screen. */
class ProjectionRecoveryActivity : ComponentActivity() {
    private var displayId = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        displayId = display?.displayId ?: -1
        if (!isOnRecoveryDisplay()) {
            finishAndRemoveTask()
            return
        }
        setShowWhenLocked(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.systemBars())
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = Unit
        })
        val button = projectionButton(getText(R.string.car_restore_projection), primary = true).apply {
            minimumWidth = projectionDp(248)
            setOnClickListener {
                if (isOnRecoveryDisplay()) {
                    HyperCarRepo.restoreProjectionToCar(HyperCarRepo.snapshots.value.connectionAttemptId)
                }
            }
        }
        setContentView(projectionPanel(R.string.car_projection_on_device).apply {
            addView(button, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = projectionDp(20) })
        })
        button.requestFocus()
        lifecycleScope.launch {
            CarUiCaster.projectionRecoveryDisplay.collect {
                if (!isOnRecoveryDisplay()) finishAndRemoveTask()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!isOnRecoveryDisplay()) finishAndRemoveTask()
    }

    private fun isOnRecoveryDisplay() =
        displayId > 0 && display?.displayId == displayId &&
            CarUiCaster.currentDisplayId == displayId && CarUiCaster.projectionRecoveryDisplay.value == displayId
}
