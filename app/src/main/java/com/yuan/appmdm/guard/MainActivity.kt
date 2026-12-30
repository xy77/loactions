package com.yuan.appmdm.guard
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.widget.Toast
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.doAfterTextChanged
import kotlin.math.roundToInt

/** All external launches enter here. No device or permission UI is created before unlock. */
class MainActivity : AppCompatActivity() {
    private lateinit var root: FrameLayout
    private lateinit var field: EditText
    private var opening = false
    private val insets by lazy { WindowCompat.getInsetsController(window, window.decorView) }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
if (dpm.isDeviceOwnerApp(packageName)) {
    @Suppress("DEPRECATION")
    dpm.clearDeviceOwnerApp(packageName)
    Toast.makeText(this, "Device Owner 已解除，现在可以卸载了", Toast.LENGTH_LONG).show()
}
        root = FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
            isFocusableInTouchMode = true
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        field = EditText(this).apply {
            isSaveEnabled = false
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setRawInputType(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            gravity = Gravity.CENTER
            textSize = 22f
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.rgb(183, 193, 208))
            }
            doAfterTextChanged { if (it?.toString() == "0") post { unlock() } }
            setOnEditorActionListener { _, action, event ->
                if (action == EditorInfo.IME_ACTION_DONE ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) {
                    if (text.toString() == "0") unlock() else text.clear()
                    true
                } else false
            }
        }
        val width = minOf(dp(264), (resources.displayMetrics.widthPixels * 0.75f).roundToInt())
        root.addView(field, FrameLayout.LayoutParams(width, dp(54), Gravity.CENTER))
        setContentView(root)
        root.requestFocus()
        insets.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun resetInput() {
        field.text.clear()
        root.requestFocus()
        insets.hide(WindowInsetsCompat.Type.ime())
    }

    override fun onResume() {
        super.onResume()
        opening = false
        resetInput()
        insets.hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        resetInput()
    }

    private fun unlock() {
        if (opening || field.text.toString() != "0" || !field.hasFocus() ||
            !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) ||
            isFinishing || isDestroyed) return
        opening = true
        val next = Intent(this, ConsoleActivity::class.java)
        val uri = intent.data
        if (uri?.scheme == BuildConfig.URL_SCHEME && uri.host == "escape") {
            next.data = uri
        } else {
            val extra = ScreenShareService.EXTRA_REQUEST_ID
            intent.getStringExtra(extra)?.takeIf { it.length in 1..128 }?.let { next.putExtra(extra, it) }
        }
        setIntent(Intent())
        resetInput()
        startActivity(next)
    }
}
