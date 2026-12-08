package io.github.hypercar.carui

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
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
        val padding = (24 * resources.displayMetrics.density).toInt()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(padding, padding, padding, padding)
            setBackgroundColor(Color.rgb(20, 24, 32))
        }
        val title = TextView(this).apply {
            setText(R.string.phone_projection_choose)
            setTextColor(Color.WHITE)
            textSize = 24f
            gravity = Gravity.CENTER
        }
        panel.addView(title)
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        panel.addView(buttons, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = padding })
        addReceiver(buttons, "CarLink", MiAutoSource.ID, MiAutoSource.launcher(this) != null)
        addReceiver(buttons, "HiCar", OpenHcSource.ID, OpenHcSource.launcher(this) != null)
        setContentView(panel)
        sourceButtons.firstOrNull()?.requestFocus()
    }

    private fun addReceiver(row: LinearLayout, label: String, source: String, installed: Boolean) {
        val button = Button(this).apply {
            text = if (installed) label else getString(R.string.phone_projection_receiver_missing, label)
            textSize = 19f
            minHeight = (72 * resources.displayMetrics.density).toInt()
            isEnabled = installed
            setOnClickListener {
                if (chooserCurrent()) HyperCarRepo.selectPhoneProjectionReceiver(source)
            }
        }
        row.addView(button, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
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
                val step = if (event.isShiftPressed) -1 else 1
                sourceButtons[Math.floorMod(current + step, sourceButtons.size)].requestFocus()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
