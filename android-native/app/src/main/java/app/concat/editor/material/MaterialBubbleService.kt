// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import androidx.core.app.ServiceCompat
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.concat.editor.concat
import kotlin.math.abs

/**
 * BK CUT dark charcoal + lime (#CBF53F) floating capture bubble for 1-tap link collection
 * while browsing short-video apps. Enabled only on explicit user toggle.
 */
class MaterialBubbleService : Service() {
    private lateinit var wm: WindowManager
    private lateinit var params: WindowManager.LayoutParams
    private var root: FrameLayout? = null
    private lateinit var bubble: TextView
    private lateinit var panel: LinearLayout
    private lateinit var statusLabel: TextView
    private lateinit var input: EditText

    private var bubbleSize = 0
    private var posX = 0
    private var posY = 0
    private var expanded = false
    private var readOnFocus = false

    private fun dp(n: Int): Int = (n * resources.displayMetrics.density).toInt()
    private fun screenW(): Int = resources.displayMetrics.widthPixels
    private fun screenH(): Int = resources.displayMetrics.heightPixels

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            MaterialTransferService.buildNotification(this, "悬浮收录已开启 · 点此返回关闭"),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
        if (!Settings.canDrawOverlays(this) || runCatching { applicationContext.concat.requireWorkbench() }.isFailure) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (root != null) return START_NOT_STICKY

        wm = getSystemService(WindowManager::class.java)
        bubbleSize = dp(52)
        posX = screenW() - bubbleSize - dp(12)
        posY = screenH() / 2

        params = WindowManager.LayoutParams(
            bubbleSize,
            bubbleSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }

        val container = object : FrameLayout(this) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    collapse()
                    return true
                }
                return super.dispatchTouchEvent(ev)
            }

            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (expanded && event.keyCode == KeyEvent.KEYCODE_BACK) {
                    if (event.action == KeyEvent.ACTION_UP) collapse()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }

            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus) post { readClipboardOnce() }
            }
        }
        container.layoutDirection = View.LAYOUT_DIRECTION_LTR
        root = container

        buildPanel(container)
        buildBubble(container)
        updateLayout()

        try {
            wm.addView(container, params)
            applicationContext.concat.materials.setOverlayActive(true)
        } catch (e: RuntimeException) {
            MaterialDiagnostics.failure("overlay.add", e)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun buildBubble(container: FrameLayout) {
        bubble = TextView(this).apply {
            text = "收录"
            textSize = 13f
            setTextColor(COLOR_INK)
            gravity = Gravity.CENTER
            paint.isFakeBoldText = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_LIME)
                setStroke(dp(1), 0x44000000)
            }
            elevation = dp(4).toFloat()
            setOnClickListener { onBubbleTap() }
            setOnTouchListener(DragTouchListener())
        }
        container.addView(bubble, FrameLayout.LayoutParams(bubbleSize, bubbleSize))
    }

    private fun buildPanel(container: FrameLayout) {
        panel = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(COLOR_SURFACE)
                cornerRadius = bubbleSize / 2f
                setStroke(dp(1), COLOR_BORDER)
            }
            setPadding(dp(16), 0, dp(4), 0)
            visibility = View.GONE
        }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        statusLabel = TextView(this).apply {
            textSize = 11f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(COLOR_LIME)
            text = "BK CUT 收录"
        }
        input = EditText(this).apply {
            textSize = 13f
            isSingleLine = true
            background = null
            setPadding(0, 0, 0, 0)
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF8A8A94.toInt())
            hint = "粘贴作品或主页链接"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    onBubbleTap()
                    true
                } else false
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val str = s?.toString().orEmpty().trim()
                    if (str.isNotEmpty()) readOnFocus = false
                    if (str.isEmpty()) {
                        statusLabel.text = "BK CUT 收录"
                        statusLabel.setTextColor(COLOR_LIME)
                    } else {
                        try {
                            val parsed = MaterialSourceParser(str)
                            statusLabel.text = "${parsed.site.labelZh} · ${if (parsed.isProfile) "主页" else "已识别"}"
                            statusLabel.setTextColor(COLOR_LIME)
                        } catch (_: Exception) {
                            statusLabel.text = "请检查链接"
                            statusLabel.setTextColor(COLOR_DANGER)
                        }
                    }
                }
            })
        }
        body.addView(statusLabel)
        body.addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(22)))
        body.setOnClickListener {
            input.requestFocus()
            getSystemService(InputMethodManager::class.java)?.showSoftInput(input, 0)
        }
        panel.addView(body, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val closeBtn = TextView(this).apply {
            text = "×"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(0xFFABABB3.toInt())
            setOnClickListener { collapse() }
        }
        panel.addView(closeBtn, LinearLayout.LayoutParams(dp(40), bubbleSize))
        container.addView(panel)
    }

    private fun onBubbleTap() {
        if (!expanded) {
            expand()
            return
        }
        val text = input.text.toString().trim().ifEmpty { applicationContext.concat.materials.readClipboardText() }
        if (text.isBlank()) {
            statusLabel.text = "剪贴板无链接"
            statusLabel.setTextColor(COLOR_DANGER)
            return
        }
        if (MaterialTransferService.submitLink(this, text)) {
            collapse()
        }
    }

    private fun expand() {
        expanded = true
        readOnFocus = true
        panel.visibility = View.VISIBLE
        input.setText("")
        input.requestFocus()
        updateLayout()
        root?.post { readClipboardOnce() }
    }

    private fun collapse() {
        if (!expanded) return
        expanded = false
        readOnFocus = false
        root?.let { getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(it.windowToken, 0) }
        input.clearFocus()
        input.setText("")
        panel.visibility = View.GONE
        updateLayout()
    }

    private fun readClipboardOnce() {
        if (!readOnFocus || root?.hasWindowFocus() != true || input.length() > 0) return
        readOnFocus = false
        val clip = applicationContext.concat.materials.readClipboardText()
        val parsed = runCatching { MaterialSourceParser(clip) }.getOrNull()
        if (parsed != null) {
            input.setText(parsed.page.toString())
            input.setSelection(0)
        }
    }

    private fun updateLayout() {
        posX = posX.coerceIn(0, (screenW() - bubbleSize).coerceAtLeast(0))
        posY = posY.coerceIn(0, (screenH() - bubbleSize).coerceAtLeast(0))
        val dockRight = posX >= (screenW() - bubbleSize) / 2
        val extra = if (expanded) minOf(dp(290), maxOf(posX, screenW() - posX - bubbleSize) - dp(4)).coerceAtLeast(0) else 0
        params.x = if (dockRight) posX - extra else posX
        params.y = posY
        params.width = bubbleSize + extra
        params.flags = if (expanded) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        }
        bubble.layoutParams = FrameLayout.LayoutParams(bubbleSize, bubbleSize, if (dockRight) Gravity.END else Gravity.START)
        if (expanded) {
            panel.layoutParams = FrameLayout.LayoutParams(
                (extra - dp(6)).coerceAtLeast(1),
                bubbleSize,
                if (dockRight) Gravity.START else Gravity.END,
            )
        }
        val view = root ?: return
        if (view.isAttachedToWindow) {
            runCatching { wm.updateViewLayout(view, params) }
        }
    }

    override fun onDestroy() {
        root?.let { view ->
            if (view.isAttachedToWindow) runCatching { wm.removeView(view) }
        }
        if (root != null) applicationContext.concat.materials.setOverlayActive(false)
        root = null
        super.onDestroy()
    }

    private inner class DragTouchListener : View.OnTouchListener {
        private var startRawX = 0f
        private var startRawY = 0f
        private var startPosX = 0
        private var startPosY = 0
        private var dragging = false

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            if (expanded) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = event.rawX
                    startRawY = event.rawY
                    startPosX = posX
                    startPosY = posY
                    dragging = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - startRawX).toInt()
                    val dy = (event.rawY - startRawY).toInt()
                    if (!dragging && (abs(dx) > dp(6) || abs(dy) > dp(6))) dragging = true
                    if (dragging) {
                        posX = startPosX + dx
                        posY = startPosY + dy
                        updateLayout()
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) v.performClick()
                    return true
                }
            }
            return false
        }
    }

    companion object {
        private const val NOTIFICATION_ID = 4102
        private const val COLOR_LIME = 0xFFCBF53F.toInt()
        private const val COLOR_INK = 0xFF101217.toInt()
        private const val COLOR_SURFACE = 0xFF19191D.toInt()
        private const val COLOR_BORDER = 0x44FFFFFF
        private const val COLOR_DANGER = 0xFFFF6660.toInt()
    }
}
