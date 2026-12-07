package com.harshkit.phonebridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.util.Base64
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.telecom.InCallService
import android.telecom.TelecomManager
import android.app.role.RoleManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Optional Android dialer-role integration for carrier call hold, DTMF and conference controls. */
class KitbridgeInCallService : InCallService() {
    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        synchronized(lock) { callIds[call] = stableId(call) }
        call.registerCallback(callback)
        refreshCall(call)
        runCatching {
            startActivity(Intent(this, PhoneInCallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
    }

    override fun onCallRemoved(call: Call) {
        call.unregisterCallback(callback)
        synchronized(lock) { callIds.remove(call) }
        val remaining = callsSnapshot()
        Link.send(org.json.JSONObject().put("t", "call.removed").put("id", stableId(call)).put("remaining", remaining.isNotEmpty()))
        if (remaining.isEmpty()) instance = null else remaining.forEach(::refreshCall)
        super.onCallRemoved(call)
    }

    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) = refreshCall(call)
        override fun onDetailsChanged(call: Call, details: Call.Details) = refreshCall(call)
        override fun onConferenceableCallsChanged(call: Call, conferenceableCalls: MutableList<Call>) = refreshCall(call)
        override fun onParentChanged(call: Call, parent: Call?) = refreshCall(call)
        override fun onChildrenChanged(call: Call, children: MutableList<Call>) = refreshCall(call)
    }

    private fun stableId(call: Call): String {
        val number = call.details.handle?.schemeSpecificPart.orEmpty()
        return "telecom-${call.details.creationTimeMillis}-${number.hashCode()}-${System.identityHashCode(call)}"
    }

    private fun callsSnapshot(): List<Call> = synchronized(lock) { callIds.keys.toList() }

    private fun refreshCall(call: Call) {
        val id = synchronized(lock) { callIds[call] ?: stableId(call) }
        val number = call.details.handle?.schemeSpecificPart.orEmpty()
        val state = when (call.state) {
            Call.STATE_RINGING, Call.STATE_SIMULATED_RINGING -> "ringing"
            Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_SELECT_PHONE_ACCOUNT -> "dialing"
            Call.STATE_ACTIVE -> "active"
            Call.STATE_HOLDING -> "holding"
            Call.STATE_DISCONNECTED, Call.STATE_DISCONNECTING -> "ended"
            else -> "active"
        }
        val capabilities = call.details.callCapabilities
        val can = org.json.JSONArray().apply {
            if (state == "ringing") { put("answer"); put("decline") }
            if (state in setOf("active", "holding", "dialing")) put("hangup")
            if (capabilities and Call.Details.CAPABILITY_HOLD != 0) put(if (state == "holding") "unhold" else "hold")
            if (call.conferenceableCalls.isNotEmpty() || capabilities and Call.Details.CAPABILITY_MERGE_CONFERENCE != 0) put("merge")
            if (state == "active") put("dtmf")
            put("mute"); put("speaker")
        }
        val name = PhoneContacts.nameForNumber(number) ?: number.ifBlank { "Phone" }
        Link.send(org.json.JSONObject().put("t", "call").put("id", id).put("state", state)
            .put("app", "Phone").put("name", name).put("number", number).put("can", can)
            .put("advanced", true).put("held", state == "holding"))
    }

    companion object {
        private val lock = Any()
        private val callIds = IdentityHashMap<Call, String>()
        @Volatile private var instance: KitbridgeInCallService? = null
        private val main = Handler(Looper.getMainLooper())

        fun requestDialerRole(activity: Activity): Boolean {
            val roles = activity.getSystemService(RoleManager::class.java) ?: return false
            if (!roles.isRoleAvailable(RoleManager.ROLE_DIALER) || roles.isRoleHeld(RoleManager.ROLE_DIALER)) return false
            activity.startActivityForResult(roles.createRequestRoleIntent(RoleManager.ROLE_DIALER), 71)
            return true
        }

        fun roleHeld(context: Context): Boolean = runCatching {
            context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_DIALER) == true
        }.getOrDefault(false)

        fun act(id: String, action: String, digit: String = ""): Boolean {
            val service = instance ?: return false
            val result = booleanArrayOf(false)
            val done = CountDownLatch(1)
            main.post {
                try {
                    val target = synchronized(lock) { callIds.entries.firstOrNull { it.value == id }?.key }
                    if (target != null) result[0] = when (action) {
                        "answer" -> { target.answer(android.telecom.VideoProfile.STATE_AUDIO_ONLY); true }
                        "decline", "hangup" -> { target.disconnect(); true }
                        "hold" -> { target.hold(); true }
                        "unhold" -> { target.unhold(); true }
                        "merge" -> {
                            val peer = target.conferenceableCalls.firstOrNull()
                            if (peer != null) target.conference(peer)
                            else if (target.details.callCapabilities and Call.Details.CAPABILITY_MERGE_CONFERENCE != 0) target.mergeConference()
                            else return@post
                            true
                        }
                        "dtmf" -> {
                            val tone = digit.singleOrNull()?.takeIf { it in "0123456789*#" } ?: return@post
                            target.playDtmfTone(tone)
                            main.postDelayed({ runCatching { target.stopDtmfTone() } }, 150)
                            true
                        }
                        "mute" -> { service.setMuted(!service.callAudioState.isMuted); true }
                        "speaker" -> {
                            val state = service.callAudioState
                            val route = if (state.route == android.telecom.CallAudioState.ROUTE_SPEAKER)
                                android.telecom.CallAudioState.ROUTE_EARPIECE else android.telecom.CallAudioState.ROUTE_SPEAKER
                            service.setAudioRoute(route); true
                        }
                        else -> false
                    }
                } catch (_: Exception) { result[0] = false } finally { done.countDown() }
            }
            return done.await(900, TimeUnit.MILLISECONDS) && result[0]
        }

        fun toggleHoldOnPrimary(): Boolean {
            val service = instance ?: return false
            val call = service.callsSnapshot().firstOrNull { it.state == Call.STATE_ACTIVE || it.state == Call.STATE_HOLDING } ?: return false
            return act(synchronized(lock) { callIds[call] ?: return false }, if (call.state == Call.STATE_HOLDING) "unhold" else "hold")
        }

        fun activeCalls(): List<Call> = instance?.callsSnapshot().orEmpty()
    }
}

/** Phone-side UI required when the user chooses Kitbridge as the Android dialer. */
private class LiveCallWaveView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF67E8D5.toInt() }
    private val density = resources.displayMetrics.density
    private var phase = 0f
    private val motion = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 920
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (ValueAnimator.areAnimatorsEnabled()) motion.start()
    }
    override fun onDetachedFromWindow() { motion.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val count = 25
        val gap = 3f * density
        val bar = (width - gap * (count - 1)) / count
        val centerY = height / 2f
        val maxHeight = height * 0.88f
        repeat(count) { index ->
            val envelope = 0.25 + 0.75 * kotlin.math.abs(kotlin.math.sin(index * 0.58 + phase * Math.PI * 2))
            val h = (maxHeight * envelope).toFloat()
            val x = index * (bar + gap)
            canvas.drawRoundRect(RectF(x, centerY - h / 2, x + bar, centerY + h / 2), bar, bar, paint)
        }
    }
}

class PhoneInCallActivity : KitActivity() {
    private lateinit var title: TextView
    private lateinit var subtitle: TextView
    private lateinit var avatar: FrameLayout
    private lateinit var avatarInitials: TextView
    private lateinit var avatarPhoto: ImageView
    private lateinit var wave: LiveCallWaveView
    private lateinit var controls: LinearLayout
    private val main = Handler(Looper.getMainLooper())
    private var ringtone: Ringtone? = null
    private var renderedSignature = ""
    private var avatarPhotoNumber: String? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        title = text("Phone call", 27f, android.graphics.Color.WHITE, android.graphics.Typeface.DEFAULT_BOLD).apply { gravity = Gravity.CENTER; maxLines = 1 }
        subtitle = text("", 15f, 0xFF9BA3B8.toInt()).apply { gravity = Gravity.CENTER }
        avatarInitials = text("•", 42f, android.graphics.Color.WHITE, android.graphics.Typeface.DEFAULT_BOLD).apply { gravity = Gravity.CENTER }
        avatarPhoto = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL }
        }
        avatar = FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF6175F5.toInt(), 0xFF8A5BE6.toInt())).apply { shape = GradientDrawable.OVAL }
            clipToOutline = true
            elevation = dp(12).toFloat()
            addView(avatarInitials, FrameLayout.LayoutParams(-1, -1))
            addView(avatarPhoto, FrameLayout.LayoutParams(-1, -1))
        }
        wave = LiveCallWaveView(this)
        controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(24), dp(36), dp(24), dp(32))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF111522.toInt(), 0xFF08090E.toInt()))
            addView(avatar, LinearLayout.LayoutParams(dp(116), dp(116)).apply { bottomMargin = dp(28) })
            addView(title)
            addView(subtitle, lp(top = 8, bottom = 14))
            addView(wave, LinearLayout.LayoutParams(dp(236), dp(48)).apply { bottomMargin = dp(30) })
            addView(controls)
        }
        setContentView(root)
        animateEntrance(root)
        refresh()
    }

    override fun onResume() { super.onResume(); main.post(refreshLoop) }
    override fun onPause() { super.onPause(); main.removeCallbacks(refreshLoop); stopRingtone() }
    override fun onDestroy() { stopRingtone(); super.onDestroy() }
    private val refreshLoop = object : Runnable { override fun run() { refresh(); main.postDelayed(this, 600) } }

    private fun refresh() {
        val calls = KitbridgeInCallService.activeCalls()
        val call = calls.firstOrNull { it.state == Call.STATE_RINGING || it.state == Call.STATE_ACTIVE || it.state == Call.STATE_HOLDING || it.state == Call.STATE_DIALING }
        if (call == null) { finish(); return }
        val number = call.details.handle?.schemeSpecificPart.orEmpty()
        title.text = PhoneContacts.nameForNumber(number) ?: number.ifBlank { "Phone call" }
        avatarInitials.text = title.text.toString().split(" ").filter { it.isNotBlank() }.take(2).mapNotNull { it.firstOrNull()?.uppercaseChar() }.joinToString("").ifBlank { "•" }
        if (avatarPhotoNumber != number) {
            avatarPhotoNumber = number
            val encoded = PhoneContacts.photoForNumber(number)
            val image = encoded?.let { runCatching { Base64.decode(it, Base64.DEFAULT) }.getOrNull() }
                ?.let { bytes -> BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
            avatarPhoto.setImageBitmap(image)
            avatarPhoto.visibility = if (image == null) View.GONE else View.VISIBLE
        }
        subtitle.text = when (call.state) {
            Call.STATE_RINGING -> "Incoming call"
            Call.STATE_HOLDING -> "On hold"
            Call.STATE_DIALING, Call.STATE_CONNECTING -> "Calling…"
            else -> {
                val start = call.details.connectTimeMillis
                val elapsed = if (start > 0) ((System.currentTimeMillis() - start) / 1000).coerceAtLeast(0) else 0
                "Connected · %d:%02d".format(elapsed / 60, elapsed % 60)
            }
        }
        wave.visibility = if (call.state == Call.STATE_ACTIVE) View.VISIBLE else View.INVISIBLE
        if (call.state == Call.STATE_RINGING) startRingtone() else stopRingtone()
        val signature = "${calls.size}:${call.state}:${call.details.callCapabilities}:${call.conferenceableCalls.size}"
        if (signature == renderedSignature) return
        renderedSignature = signature
        controls.removeAllViews()
        val id = calls.firstOrNull { it === call }?.let { c -> "telecom-${c.details.creationTimeMillis}-${number.hashCode()}-${System.identityHashCode(c)}" } ?: return
        fun action(label: String, verb: String, color: Int, digit: String = "") =
            actionButton(label, color) { KitbridgeInCallService.act(id, verb, digit); refresh() }
        fun row(vararg buttons: Button) {
            val line = LinearLayout(this).apply { gravity = Gravity.CENTER; orientation = LinearLayout.HORIZONTAL }
            buttons.forEachIndexed { index, button ->
                line.addView(button, LinearLayout.LayoutParams(0, dp(48), 1f).apply { if (index > 0) marginStart = dp(8) })
            }
            controls.addView(line, lp(bottom = 10))
        }
        if (call.state == Call.STATE_RINGING) {
            row(action("Decline", "decline", 0xFFE83F62.toInt()), action("Answer", "answer", 0xFF22B98A.toInt()))
        }
        else {
            row(
                action("Mute", "mute", 0xFF42485A.toInt()),
                action("Speaker", "speaker", 0xFF42485A.toInt()),
                action(if (call.state == Call.STATE_HOLDING) "Resume" else "Hold", if (call.state == Call.STATE_HOLDING) "unhold" else "hold", 0xFF6957D9.toInt())
            )
            val extra = mutableListOf(
                actionButton("Add call", 0xFF42485A.toInt()) { startActivity(Intent(Intent.ACTION_DIAL)) }
            )
            if (call.conferenceableCalls.isNotEmpty()) extra += action("Merge", "merge", 0xFF6957D9.toInt())
            row(*extra.toTypedArray())
            val pad = GridLayout(this).apply { columnCount = 3; useDefaultMargins = false }
            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#").forEach { digit ->
                val key = actionButton(digit, 0xFF272C39.toInt()) { KitbridgeInCallService.act(id, "dtmf", digit) }
                pad.addView(key, GridLayout.LayoutParams().apply { width = dp(68); height = dp(45); setMargins(dp(4), dp(3), dp(4), dp(3)) })
            }
            controls.addView(pad, lp(bottom = 8))
            controls.addView(actionButton("End call", 0xFFE83F62.toInt()) { KitbridgeInCallService.act(id, "hangup"); refresh() },
                LinearLayout.LayoutParams(dp(210), dp(50)).apply { gravity = Gravity.CENTER })
        }
    }

    private fun startRingtone() {
        if (ringtone?.isPlaying == true) return
        ringtone = runCatching {
            RingtoneManager.getRingtone(applicationContext, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
        }.getOrNull()?.also { runCatching { it.play() } }
    }

    private fun stopRingtone() { runCatching { ringtone?.stop() }; ringtone = null }
}

class PhoneDialerActivity : KitActivity() {
    private lateinit var number: TextView
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(22), dp(28), dp(22), dp(28)) }
        number = text(intent?.data?.schemeSpecificPart.orEmpty(), 26f, android.graphics.Color.WHITE, android.graphics.Typeface.DEFAULT_BOLD).apply { gravity = Gravity.CENTER }
        col.addView(number, lp(bottom = 16))
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#").chunked(3).forEach { row ->
            val line = LinearLayout(this).apply { gravity = Gravity.CENTER }
            row.forEach { digit -> line.addView(actionButton(digit, 0xFF292E3D.toInt()) { number.append(digit) }, LinearLayout.LayoutParams(dp(76), dp(58))) }
            col.addView(line)
        }
        col.addView(actionButton("Call", 0xFF22B98A.toInt()) {
            val uri = android.net.Uri.fromParts("tel", number.text.toString(), null)
            runCatching { getSystemService(TelecomManager::class.java).placeCall(uri, Bundle()) }
                .onFailure { Toast.makeText(this@PhoneDialerActivity, "Call couldn't start", Toast.LENGTH_SHORT).show() }
            finish()
        }, lp(top = 14))
        setContentView(col)
    }
}
