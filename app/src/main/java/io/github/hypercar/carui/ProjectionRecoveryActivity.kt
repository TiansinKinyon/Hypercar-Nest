package io.github.hypercar.carui

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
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
        val button = Button(this).apply {
            setText(R.string.car_restore_projection)
            textSize = 24f
            minWidth = (224 * resources.displayMetrics.density).toInt()
            minHeight = (88 * resources.displayMetrics.density).toInt()
            setOnClickListener {
                if (isOnRecoveryDisplay()) {
                    HyperCarRepo.restoreProjectionToCar(HyperCarRepo.snapshots.value.connectionAttemptId)
                }
            }
        }
        setContentView(LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(20, 24, 32))
            addView(button)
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
