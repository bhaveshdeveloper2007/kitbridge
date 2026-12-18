package com.harshkit.phonebridge

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Midnight surfaces and signal colours.
private const val BG = 0xFF090E1C.toInt()
private const val CARD = 0xFF151D31.toInt()
private const val SEP = 0xFF303B53.toInt()
private const val GREY = 0xFFA7B5D1.toInt()
private const val PINK = 0xFFFF375F.toInt()
private const val GREEN = 0xFF53EAC9.toInt()
private const val CYAN = 0xFF64D2FF.toInt()
private const val IOS_GREEN = 0xFF53EAC9.toInt()
private const val ORANGE = 0xFFFF9F0A.toInt()
private const val BLUE = 0xFF0A84FF.toInt()
private const val PURPLE = 0xFFBF5AF2.toInt()
private val BOLD = Typeface.create("sans-serif", Typeface.BOLD)
private val HEAVY = Typeface.create(Typeface.create("sans-serif", Typeface.NORMAL), 800, false)

/** A travelling signal between the paired devices. */
class BridgeView(c: Context) : View(c) {
    var connected = false
        set(v) {
            if (field != v) {
                field = v
                syncMotion()
                invalidate()
            }
        }
    private var t = 0f
    private var visible = false
    private val pulse = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 3400
        repeatCount = ValueAnimator.INFINITE
        interpolator = android.view.animation.LinearInterpolator()
        addUpdateListener { t = it.animatedValue as Float; invalidate() }
    }
    private fun syncMotion() {
        if (visible && connected && ValueAnimator.areAnimatorsEnabled()) {
            if (!pulse.isStarted) pulse.start()
        } else pulse.cancel()
    }
    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visible = isVisible
        syncMotion()
    }
    override fun onDetachedFromWindow() {
        visible = false
        pulse.cancel()
        super.onDetachedFromWindow()
    }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val path = android.graphics.Path()
    private var ink: android.graphics.Shader? = null
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        ink = android.graphics.LinearGradient(w*.16f,0f,w*.84f,0f,
            intArrayOf(GREEN, CYAN, 0xFFA38AFF.toInt()),null,android.graphics.Shader.TileMode.CLAMP)
    }
    override fun onDraw(cv: Canvas) {
        val u = minOf(width / 300f, height / 108f)
        cv.translate((width-300*u)/2, (height-108*u)/2)
        cv.scale(u,u)
        p.style = Paint.Style.STROKE
        p.shader = if (connected) ink else null
        p.color = GREY
        val phase = if (connected) t*6.283185f else 0f
        for (i in -9..9) {
            path.rewind()
            path.moveTo(58f,54f)
            val lift = if (connected) 36f*kotlin.math.sin(phase+i*.17f) else 0f
            path.cubicTo(104f,54f+i*4+lift,157f,54f-i*7-lift,222f,54f)
            p.alpha = if (connected) 215-15*kotlin.math.abs(i) else 60
            p.strokeWidth = if (i==0) 2f else 1f
            cv.drawPath(path,p)
        }
        p.shader = null
        p.color = 0xFFE3EFFF.toInt()
        p.strokeWidth = 3f
        cv.drawRoundRect(14f,15f,58f,93f,10f,10f,p)
        cv.drawLine(30f,85f,42f,85f,p)
        cv.drawRoundRect(222f,25f,288f,75f,7f,7f,p)
        cv.drawLine(215f,82f,295f,82f,p)
        p.style = Paint.Style.FILL
        p.color = if (connected) GREEN else GREY
        cv.drawCircle(36f,53f,5f,p)
        p.color = if (connected) 0xFFBAA6FF.toInt() else GREY
        cv.drawCircle(255f,50f,5f,p)
    }
}

/**
 * Pairing entry point. Protected by android.permission.DUMP, which adb's shell holds and no
 * ordinary app can get — so another app on the phone can't re-pair Kitbridge to its own key.
 */
class PairActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Link.ctx = applicationContext
        val key = intent.getStringExtra("key")
        if (key != null && key.matches(Regex("[0-9a-f]{64}"))) {
            if (Link.storePairingKey(key)) {
                Link.prefs.edit().putString("host", intent.getStringExtra("host")).putInt("port", 47811).apply()
                Link.reconnect()
                Toast.makeText(this, "Paired with Mac", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Secure pairing storage is unavailable. Update Android and try again.", Toast.LENGTH_LONG).show()
            }
        }
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}

/** Shared look for Kitbridge's screens: dark iOS cards, type scale, rows, switches. */
abstract class KitActivity : Activity() {
    override fun onResume() { super.onResume(); ClipWatch.screens++ }
    override fun onPause() {
        super.onPause(); ClipWatch.screens--
        ClipWatch.probe(2000) // checks only if no Kitbridge screen is showing 2 s later
    }

    protected val d get() = resources.displayMetrics.density
    protected fun dp(v: Number) = (v.toFloat() * d).toInt()

    // ---- small view kit ----

    protected fun text(s: String, sp: Float, color: Int, tf: Typeface = Typeface.DEFAULT) =
        TextView(this).apply { text = s; textSize = sp; setTextColor(color); typeface = tf; includeFontPadding = false; letterSpacing = if (sp >= 22) -0.01f else 0f }

    /** Big number + small grey unit, the Fitness "320/400 CAL" look. */
    protected fun value(big: String, unit: String) = SpannableStringBuilder(big).apply {
        val s = length; append(unit)
        setSpan(RelativeSizeSpan(0.6f), s, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(ForegroundColorSpan(GREY), s, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    protected fun card() = LinearLayout(this).apply {
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0x443E718A, 0x66131E38, 0x443B315A)).apply {
            cornerRadius = dp(24).toFloat()
            setStroke(dp(1), 0x55C8EEFF)
        }
        setPadding(dp(18), dp(18), dp(18), dp(18))
        elevation = dp(3).toFloat()
    }

    protected fun tile(parent: LinearLayout, label: String, color: Int, endMargin: Int, onClick: () -> Unit = {}): TextView {
        val t = card().apply { orientation = LinearLayout.VERTICAL; isClickable = true; isFocusable = true; setOnClickListener { onClick() } }
        t.setPadding(dp(12),dp(15),dp(10),dp(15))
        t.background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
            (color and 0x00FFFFFF) or 0x29000000, CARD)).apply {
            cornerRadius = dp(19).toFloat()
            setStroke(dp(1), (color and 0x00FFFFFF) or 0x35000000)
        }
        animatePress(t)
        t.addView(text(label, 13f, color, BOLD), lp(bottom = 8))
        val v = text("—", 28f, Color.WHITE, HEAVY).apply { maxLines = 1 }
        t.addView(v)
        parent.addView(t, LinearLayout.LayoutParams(0, -1, 1f).apply { marginEnd = dp(endMargin) })
        return v
    }

    protected fun row(label: String, color: Int, icon: Int, last: Boolean, trailing: (LinearLayout) -> Unit): View {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val r = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(11), dp(16), dp(11)) }
        val sq = FrameLayout(this).apply { background = GradientDrawable().apply { cornerRadius = dp(8).toFloat(); setColor(color) } }
        sq.addView(ImageView(this).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(Color.WHITE) },
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        r.addView(sq, LinearLayout.LayoutParams(dp(30), dp(30)))
        r.addView(text(label, 17f, Color.WHITE), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14) })
        trailing(r)
        wrap.addView(r)
        if (!last) wrap.addView(View(this).apply { setBackgroundColor(SEP) },
            LinearLayout.LayoutParams(-1, maxOf(1, dp(0.5))).apply { marginStart = dp(60) })
        animatePress(wrap)
        return wrap
    }

    /** iOS switch: 51×31 pill track, white knob, system green when on. */
    protected fun iosSwitch(on: Boolean, changed: (Boolean) -> Unit) = Switch(this).apply {
        val checked = intArrayOf(android.R.attr.state_checked)
        trackDrawable = StateListDrawable().apply {
            addState(checked, GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(IOS_GREEN); setSize(dp(51), dp(31)) })
            addState(intArrayOf(), GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0xFF39393D.toInt()); setSize(dp(51), dp(31)) })
        }
        thumbDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL; setColor(Color.WHITE); setSize(dp(31), dp(31)); setStroke(dp(2), Color.TRANSPARENT)
        }
        trackTintList = null; thumbTintList = null; showText = false; switchMinWidth = dp(51)
        isChecked = on
        setOnCheckedChangeListener { v, b -> v.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK); changed(b) }
    }

    /** A restrained gradient action with Android ripple + a small press response. */
    protected fun actionButton(label: String, accent: Int = BLUE, onClick: () -> Unit) =
        Button(this).apply {
            text = label
            isAllCaps = false
            typeface = BOLD
            textSize = 15f
            setTextColor(Color.WHITE)
            minHeight = dp(50)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = RippleDrawable(
                ColorStateList.valueOf(0x44FFFFFF),
                GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf((accent and 0x00FFFFFF) or 0x88000000.toInt(), 0x88334058.toInt())).apply {
                    cornerRadius = dp(15).toFloat()
                    setStroke(dp(1), 0x55FFFFFF)
                },
                null
            )
            setOnClickListener { onClick() }
            animatePress(this)
        }

    protected fun animatePress(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.975f).scaleY(0.975f).setDuration(90).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(170)
                        .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
            }
            false
        }
    }

    private fun shade(color: Int, amount: Float): Int {
        val a = Color.alpha(color)
        return Color.argb(a, (Color.red(color) * amount).toInt(), (Color.green(color) * amount).toInt(), (Color.blue(color) * amount).toInt())
    }

    protected fun animateEntrance(view: View) {
        view.alpha = 0f
        view.translationY = dp(8).toFloat()
        view.animate().alpha(1f).translationY(0f).setDuration(240)
            .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }

    protected fun lp(top: Int = 0, bottom: Int = 0) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top); bottomMargin = dp(bottom) }
}

private class GlassAmbientView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var phase = 0f
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 9000L; repeatCount = ValueAnimator.INFINITE
        addUpdateListener { phase = it.animatedFraction; invalidate() }
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); if (ValueAnimator.areAnimatorsEnabled()) animator.start() }
    override fun onDetachedFromWindow() { animator.cancel(); super.onDetachedFromWindow() }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        val x1 = w * (0.18f + 0.18f * kotlin.math.sin(phase * Math.PI * 2).toFloat())
        val y1 = h * 0.16f
        paint.shader = RadialGradient(x1, y1, w * .72f, intArrayOf(0x6634DCCB, 0x221C9ACC, 0x00000000), null, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, paint)
        val x2 = w * (0.82f - 0.16f * kotlin.math.sin(phase * Math.PI * 2).toFloat())
        val y2 = h * 0.78f
        paint.shader = RadialGradient(x2, y2, w * .62f, intArrayOf(0x552E65FF, 0x221F2C82, 0x00000000), null, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
    }
}

class MainActivity : KitActivity() {
    private val tick = Handler(Looper.getMainLooper())
    private lateinit var bridge: BridgeView
    private lateinit var heroTitle: TextView
    private lateinit var heroSub: TextView
    private lateinit var codeBtn: TextView
    private lateinit var pill: TextView
    private lateinit var stats: List<TextView>
    private lateinit var perms: LinearLayout
    private lateinit var macSecurity: TextView
    private lateinit var macSecurityAction: Button
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Link.ctx = applicationContext
        // A force-stop (reinstall, setup.sh) unbinds the listener; ask Android to bind it again.
        NotificationListenerService.requestRebind(ComponentName(this, BridgeService::class.java))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(28), dp(16), dp(40)) }

        // Header: date eyebrow, large title, live status pill.
        col.addView(text(SimpleDateFormat("EEEE, d MMM", Locale.getDefault()).format(Date()).uppercase(), 13f, GREY, BOLD))
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(ImageView(this).apply { setImageResource(R.mipmap.ic_launcher) },
            LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(9) })
        head.addView(text("LumaLink", 27f, Color.WHITE, HEAVY), LinearLayout.LayoutParams(0, -2, 1f))
        pill = text("", 13f, Color.WHITE, BOLD).apply { setPadding(dp(12), dp(6), dp(12), dp(6)) }
        head.addView(pill)
        col.addView(head, lp(top = 2, bottom = 14))

        // Hero: the bridge itself, who it's linked to, and how fast.
        val hero = card().apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF133645.toInt(), 0xFF251E49.toInt())).apply {
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), 0xFF38526B.toInt())
            }
            setPadding(dp(18), dp(22), dp(18), dp(20))
            elevation = dp(7).toFloat()
        }
        bridge = BridgeView(this)
        hero.addView(bridge, LinearLayout.LayoutParams(-1, dp(102)))
        heroTitle = text("", 20f, Color.WHITE, BOLD).apply { gravity = Gravity.CENTER }
        hero.addView(heroTitle, lp(top = 16))
        heroSub = text("", 15f, GREY).apply { gravity = Gravity.CENTER }
        hero.addView(heroSub, lp(top = 4))
        codeBtn = text("Enter Mac code", 16f, BLUE, BOLD).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(12), 0, dp(4))
            setOnClickListener { askCode() }
        }
        hero.addView(codeBtn, lp())
        col.addView(hero, lp(bottom = 26))

        // Today: three counters with big numbers.
        col.addView(text("Today", 22f, Color.WHITE, BOLD), lp(bottom = 8))
        val tiles = LinearLayout(this)
        stats = listOf(Triple("Calls", PINK, "calls"), Triple("Messages", GREEN, "msgs"), Triple("Clipboard", CYAN, "clip")).mapIndexed { i, (label, c, kind) ->
            tile(tiles, label, c, endMargin = if (i < 2) 10 else 0) {
                startActivity(Intent(this, HistoryActivity::class.java).putExtra("kind", kind))
            }
        }
        col.addView(tiles, lp(bottom = 26))

        col.addView(text("Camera & Mic", 22f, Color.WHITE, BOLD), lp(bottom = 8))
        val media = card().apply { orientation = LinearLayout.VERTICAL }
        media.addView(text("Phone camera and microphone", 17f, Color.WHITE, BOLD))
        media.addView(text("Stream video and audio to your paired Mac.", 14f, GREY).apply {
            setLineSpacing(0f, 1.2f); setPadding(0, dp(7), 0, dp(12))
        })
        media.addView(actionButton("Open Camera & Mic", 0xFF5747C9.toInt()) {
            startActivity(Intent(this@MainActivity, PhoneCameraActivity::class.java))
        })
        col.addView(media, lp(bottom = 26))

        // Security actions for the paired Mac. No Mac password is stored on or sent by the phone.
        col.addView(text("Security", 22f, Color.WHITE, BOLD), lp(bottom = 8))
        val security = card().apply { orientation = LinearLayout.VERTICAL }
        security.addView(text(Link.macName.ifEmpty { "Your Mac" }, 19f, Color.WHITE, BOLD))
        macSecurity = text("Waiting for Mac status", 15f, GREY).apply { setPadding(0, dp(8), 0, dp(12)) }
        security.addView(macSecurity)
        macSecurityAction = actionButton("Lock Mac", 0xFFE83F62.toInt()) {
            Link.queueMacSecurityAction("mac.lockRequest")
            macSecurity.text = "Requesting a secure lock…"
        }
        security.addView(macSecurityAction, lp())
        col.addView(security, lp(bottom = 26))

        // Settings, grouped iOS-style.
        col.addView(text("Sync", 22f, Color.WHITE, BOLD), lp(bottom = 8))
        val group = card().apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, 0) }
        val rows = listOf(
            Triple("master", "Bridge", IOS_GREEN to android.R.drawable.ic_lock_power_off),
            Triple("calls", "Calls", PINK to android.R.drawable.ic_menu_call),
            Triple("msgs", "Messages & SMS", 0xFF34C759.toInt() to android.R.drawable.sym_action_chat),
            Triple("apps", "App notifications", ORANGE to android.R.drawable.ic_popup_reminder),
            Triple("contacts_sync", "Sync contacts to Mac", 0xFF5E5CE6.toInt() to android.R.drawable.ic_menu_myplaces),
            Triple("clip_out", "Send my copies to Mac", BLUE to android.R.drawable.stat_sys_upload),
            Triple("clip_in", "Receive Mac copies", PURPLE to android.R.drawable.stat_sys_download),
        )
        rows.forEachIndexed { i, (k, label, icon) ->
            group.addView(row(label, icon.first, icon.second, last = i == rows.lastIndex) { r ->
                r.addView(iosSwitch(Link.prefs.getBoolean(k, true)) { v ->
                    if (k == "contacts_sync" && v && checkSelfPermission(Manifest.permission.READ_CONTACTS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        Link.prefs.edit().putBoolean(k, true).apply()
                        requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 3)
                    } else {
                        Link.prefs.edit().putBoolean(k, v).apply()
                        if (k == "master") Link.reconnect()
                        if (k == "contacts_sync") {
                            if (v) PhoneContacts.start(this) else PhoneContacts.stop(this)
                        }
                        refresh()
                    }
                })
            })
        }
        col.addView(group, lp(bottom = 26))

        // Security: says exactly what protects the link.
        col.addView(text("Privacy", 22f, Color.WHITE, BOLD), lp(bottom = 8))
        val sec = card().apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, 0) }
        sec.addView(row("End-to-end encrypted", IOS_GREEN, android.R.drawable.ic_lock_lock, last = false) { r -> r.addView(text("On", 17f, GREY)) })
        sec.addView(text("A new key is agreed for every connection (X25519), and every message is sealed with AES-256-GCM and numbered, so nothing on your Wi-Fi can read, change or replay it. No server — your phone talks only to your Mac.",
            14f, GREY).apply { setLineSpacing(0f, 1.25f); setPadding(dp(60), dp(4), dp(16), dp(14)) })
        col.addView(sec, lp(bottom = 26))

        perms = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(perms)
        col.addView(text("Harshkit · Kitbridge", 13f, GREY).apply { gravity = Gravity.CENTER }, lp(top = 22))

        // Android 15+ draws edge-to-edge: keep content clear of the status and gesture bars.
        // Scroll area stops at the status bar, so content never slides under the clock.
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.TRANSPARENT); isVerticalScrollBarEnabled = false; clipToPadding = true; addView(col)
            setOnApplyWindowInsetsListener { v, ins ->
                val bars = ins.getInsets(android.view.WindowInsets.Type.systemBars())
                v.setPadding(0, bars.top, 0, 0)
                col.setPadding(dp(16), dp(16), dp(16), bars.bottom + dp(32)); ins
            }
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(BG)
            addView(GlassAmbientView(this@MainActivity), FrameLayout.LayoutParams(-1, -1))
            addView(scroll, FrameLayout.LayoutParams(-1, -1))
        })
        if (ValueAnimator.areAnimatorsEnabled()) {
            for (i in 0 until minOf(9,col.childCount)) {
                val child = col.getChildAt(i)
                child.alpha = 0f
                child.translationY = dp(18).toFloat()
                child.animate().alpha(1f).translationY(0f).setStartDelay(i*32L)
                    .setDuration(380).setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        BlindNotice.sync(this)
        ClipWatch.restartIfBlind() // on screen now, so Android can ask "Allow log access?"
        buildPerms()
        tick.post(object : Runnable {
            override fun run() { refresh(); tick.postDelayed(this, 1000) }
        })
    }

    override fun onPause() {
        super.onPause(); tick.removeCallbacksAndMessages(null)
    }

    private fun refresh() {
        val listener = Settings.Secure.getString(contentResolver, "enabled_notification_listeners").orEmpty().contains(packageName)
        val (label, color) = when {
            !listener -> "Needs access" to ORANGE
            Link.connected -> "● Connected" to IOS_GREEN
            !Link.prefs.getBoolean("master", true) -> "Off" to GREY
            else -> "● Searching" to ORANGE
        }
        pill.text = label
        pill.background = GradientDrawable().apply { cornerRadius = dp(20).toFloat(); setColor(color and 0x00FFFFFF or 0x33000000) }
        pill.setTextColor(color)

        macSecurity.text = when (Link.prefs.getString("macLockState", "unknown")) {
            "locked" -> "Mac is locked"
            "unlocked" -> "Mac is unlocked"
            else -> "Waiting for the Mac's first lock status"
        }
        Link.prefs.getString("macLockResult", "")?.takeIf { it.isNotBlank() }?.let { macSecurity.text = it }
        macSecurityAction.isEnabled = Link.connected

        listOf("calls", "msgs", "clip").forEachIndexed { i, k ->
            val enabled = if (k == "clip") Link.on("clip_out") || Link.on("clip_in") else Link.on(k)
            stats[i].text = if (enabled) Link.count(k).toString() else value("Off", "")
        }
        bridge.connected = Link.connected
        codeBtn.visibility = if (Link.connected) View.GONE else View.VISIBLE
        heroTitle.text = when {
            Link.connected -> Link.macName.ifEmpty { "Your Mac" }
            !Link.prefs.getBoolean("master", true) -> "Bridge is off"
            else -> "Looking for your Mac"
        }
        heroSub.text = when {
            Link.connected && Link.rttMs >= 0 -> "Encrypted link · ${Link.rttMs} ms"
            Link.connected -> "Encrypted link"
            !Link.prefs.getBoolean("master", true) -> "Turn on Bridge below"
            else -> "Same Wi-Fi as your Mac"
        }
    }

    /** The code in the Mac's Kitbridge menu ("Connect code: 36"), or a full address. */
    private fun askCode() {
        val field = android.widget.EditText(this).apply {
            hint = "e.g. 36"; setSingleLine()
            keyListener = android.text.method.DigitsKeyListener.getInstance("0123456789.")
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Enter Mac code")
            .setMessage("On your Mac, click the Kitbridge icon in the menu bar and type the Connect code shown there.")
            .setView(field)
            .setPositiveButton("Connect") { _, _ ->
                if (!Link.useCode(field.text.toString())) Toast.makeText(this, "That code doesn't look right", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun buildPerms() {
        perms.removeAllViews()
        val listener = Settings.Secure.getString(contentResolver, "enabled_notification_listeners").orEmpty().contains(packageName)
        val sms = SmsReceiver.granted(this)
        val dialer = checkSelfPermission(Manifest.permission.CALL_PHONE) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val contacts = checkSelfPermission(Manifest.permission.READ_CONTACTS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val callLog = checkSelfPermission(Manifest.permission.READ_CALL_LOG) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val needsSetup = !(listener && sms && dialer && callLog && (contacts || !Link.prefs.getBoolean("contacts_sync", true)))
        if (needsSetup) perms.addView(text("Setup", 22f, Color.WHITE, BOLD), lp(bottom = 8))
        val g = card().apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, 0) }
        val items = listOfNotNull(
            if (!listener) Triple("Notification access", ORANGE, { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }) else null,
            if (!sms) Triple("Full SMS text for OTPs", 0xFF34C759.toInt(), { requestPermissions(arrayOf(Manifest.permission.RECEIVE_SMS), 1) }) else null,
            if (!dialer) Triple("Calls on your Mac (answer, end, dial)", 0xFF34C759.toInt(), { requestPermissions(arrayOf(Manifest.permission.CALL_PHONE, Manifest.permission.ANSWER_PHONE_CALLS), 2) }) else null,
            if (!contacts && Link.prefs.getBoolean("contacts_sync", true)) Triple("Contacts for caller names", 0xFF5E5CE6.toInt(), { requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 3) }) else null,
            if (!callLog) Triple("Caller names and recent calls", 0xFF5E5CE6.toInt(), { requestPermissions(arrayOf(Manifest.permission.READ_CALL_LOG), 4) }) else null,
        )
        if (needsSetup) {
            items.forEachIndexed { i, (label, c, go) ->
                g.addView(row(label, c, android.R.drawable.ic_dialog_alert, last = i == items.lastIndex) { r ->
                    r.addView(text("Allow  ›", 17f, BLUE))
                }.apply { setOnClickListener { go() } })
            }
            perms.addView(g)
        }
        perms.addView(text("Advanced call controls", 22f, Color.WHITE, BOLD), lp(top = 22, bottom = 8))
        val advanced = card().apply { orientation = LinearLayout.VERTICAL }
        advanced.addView(text(if (KitbridgeInCallService.roleHeld(this@MainActivity)) "Kitbridge is your phone app" else "Use the Mac for in-call keypad, hold, and conference controls", 16f, Color.WHITE, BOLD))
        advanced.addView(text("Android requires you to choose Kitbridge as the default phone app. You can switch back to your previous app in Android Settings at any time. Hold and merge appear only when your carrier supports them.", 13f, GREY).apply {
            setLineSpacing(0f, 1.2f); setPadding(0, dp(6), 0, dp(12))
        })
        advanced.addView(actionButton(if (KitbridgeInCallService.roleHeld(this@MainActivity)) "Advanced call controls enabled" else "Enable advanced call controls", 0xFF5E5CE6.toInt()) {
                if (!KitbridgeInCallService.requestDialerRole(this@MainActivity)) {
                    Toast.makeText(this@MainActivity, "Android couldn't open the phone-app selection", Toast.LENGTH_LONG).show()
                }
            }.apply { isEnabled = !KitbridgeInCallService.roleHeld(this@MainActivity) })
        perms.addView(advanced)
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<String>, r: IntArray) {
        super.onRequestPermissionsResult(c, p, r)
        if (c == 3) {
            val granted = r.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED
            Link.prefs.edit().putBoolean("contacts_sync", granted).apply()
            if (granted) PhoneContacts.start(this)
            recreate()
        } else if (c == 4) {
            if (r.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) PhoneCallLog.start(this)
            recreate()
        } else buildPerms()
    }

}

/** Last 20 calls, messages or clipboard items: tap a copy to copy it again, × to delete one, or clear all. */
class HistoryActivity : KitActivity() {
    private lateinit var list: LinearLayout
    private val kind get() = intent.getStringExtra("kind") ?: "msgs"

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Link.ctx = applicationContext
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE) // message/OTP text: keep out of recents previews and screenshots
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(32)) }
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        bar.addView(text("‹ Kitbridge", 17f, BLUE).apply { setPadding(0, dp(8), dp(8), dp(8)); setOnClickListener { finish() } },
            LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(text("Clear all", 17f, PINK).apply {
            setPadding(dp(8), dp(8), 0, dp(8))
            setOnClickListener {
                android.app.AlertDialog.Builder(this@HistoryActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Clear all ${title()}?").setMessage("This deletes the history from this phone.")
                    .setPositiveButton("Clear") { _, _ -> History.clear(kind); render() }
                    .setNegativeButton("Cancel", null).show()
            }
        })
        col.addView(bar)
        col.addView(text(title(), 34f, Color.WHITE, HEAVY), lp(top = 6, bottom = 4))
        col.addView(text("Last 20 · kept only on this phone", 14f, GREY), lp(bottom = 16))
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(list)
        setContentView(ScrollView(this).apply {
            setBackgroundColor(BG); isVerticalScrollBarEnabled = false; clipToPadding = true; addView(col)
            setOnApplyWindowInsetsListener { v, ins ->
                val bars = ins.getInsets(android.view.WindowInsets.Type.systemBars())
                v.setPadding(0, bars.top, 0, 0); col.setPadding(dp(16), dp(12), dp(16), bars.bottom + dp(32)); ins
            }
        })
        render()
    }

    private fun title() = mapOf("calls" to "Calls", "msgs" to "Messages", "clip" to "Clipboard")[kind] ?: "History"

    private fun render() {
        list.removeAllViews()
        val items = History.list(kind)
        if (items.length() == 0) { list.addView(text("Nothing yet.", 17f, GREY), lp(top = 24)); return }
        val group = card().apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, 0) }
        for (i in 0 until items.length()) {
            val it = items.getJSONObject(i)
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(12), dp(8), dp(12)) }
            val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val head = if (kind == "clip") (if (it.optString("dir") == "out") "To Mac" else "From Mac") else
                listOf(it.optString("title"), it.optString("app")).filter { s -> s.isNotEmpty() }.joinToString(" · ")
            val time = android.text.format.DateUtils.getRelativeTimeSpanString(it.optLong("t"), System.currentTimeMillis(), 60_000L)
            body.addView(text("$head  ·  $time", 13f, GREY, BOLD))
            body.addView(text(it.optString("text"), 16f, Color.WHITE).apply { maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END }, lp(top = 4))
            row.addView(body, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(text("✕", 17f, GREY).apply {
                setPadding(dp(14), dp(6), dp(10), dp(6))
                contentDescription = "Delete"
                setOnClickListener { _ -> History.remove(kind, items.getJSONObject(i).optLong("t")); render() }
            })
            if (kind == "clip" && !it.optBoolean("img")) row.setOnClickListener { _ ->
                getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("LumaLink", it.optString("text")))
                Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
            }
            group.addView(row)
            if (i < items.length() - 1) group.addView(View(this).apply { setBackgroundColor(SEP) },
                LinearLayout.LayoutParams(-1, maxOf(1, dp(0.5))).apply { marginStart = dp(16) })
        }
        list.addView(group)
    }
}
