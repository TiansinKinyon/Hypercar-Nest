package io.github.hypercar.carui

import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import io.github.hypercar.R
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.MiAutoSource
import io.github.hypercar.session.OpenHcSource

/** Source chooser hosted on HyperCar's CarPlay virtual display. */
class PhoneProjectionActivity : ComponentActivity() {
    private val sourceButtons = mutableListOf<Button>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!chooserCurrent()) {
            finishAndRemoveTask()
            return
        }
        setShowWhenLocked(true)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = Unit
        })
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.systemBars())
        val panel = projectionPanel(R.string.phone_projection_choose)
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        panel.addView(buttons, LinearLayout.LayoutParams(
            projectionDp(resources.configuration.screenWidthDp.coerceIn(48, 528) - 48),
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = projectionDp(20) })
        addReceiver(buttons, "CarLink", MiAutoSource.ID, MiAutoSource.launcher(this) != null)
        addReceiver(buttons, "HiCar", OpenHcSource.ID, OpenHcSource.launcher(this) != null)
        setContentView(panel)
        sourceButtons.firstOrNull()?.requestFocus()
    }

    private fun addReceiver(row: LinearLayout, label: String, source: String, installed: Boolean) {
        val title = if (installed) label else getString(R.string.phone_projection_receiver_missing, label)
        val button = projectionButton(title).apply {
            isEnabled = installed
            setOnClickListener {
                if (chooserCurrent()) HyperCarRepo.selectPhoneProjectionReceiver(source)
            }
        }
        row.addView(button, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = projectionDp(6)
            marginEnd = projectionDp(6)
        })
        if (installed) sourceButtons.add(button)
    }

    private fun chooserCurrent(): Boolean =
        display?.displayId?.let { it > 0 && it == CarUiCaster.currentDisplayId } == true &&
            HyperCarRepo.phoneProjectionChooserActive

    override fun onResume() {
        super.onResume()
        if (!chooserCurrent()) finishAndRemoveTask()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!chooserCurrent()) finishAndRemoveTask()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_TAB && sourceButtons.size > 1) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                val current = sourceButtons.indexOfFirst { it === currentFocus }
                val next = when {
                    current < 0 && event.isShiftPressed -> sourceButtons.lastIndex
                    current < 0 -> 0
                    event.isShiftPressed -> Math.floorMod(current - 1, sourceButtons.size)
                    else -> (current + 1) % sourceButtons.size
                }
                if (!sourceButtons[next].requestFocus()) return super.dispatchKeyEvent(event)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
