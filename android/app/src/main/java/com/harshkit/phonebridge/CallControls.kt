package com.harshkit.phonebridge

import android.app.Activity
import android.content.Context
import android.content.Intent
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
import android.widget.Button
import android.widget.GridLayout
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
class PhoneInCallActivity : KitActivity() {
    private lateinit var title: TextView
    private lateinit var subtitle: TextView
    private lateinit var controls: LinearLayout
    private val main = Handler(Looper.getMainLooper())
    private var ringtone: Ringtone? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        title = text("Phone call", 28f, android.graphics.Color.WHITE, android.graphics.Typeface.DEFAULT_BOLD)
        subtitle = text("", 16f, 0xFF8E8E93.toInt())
        controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(24), dp(40), dp(24), dp(40)); setBackgroundColor(0xFF000000.toInt())
            addView(title); addView(subtitle, lp(top = 10, bottom = 28)); addView(controls)
        }
        setContentView(root)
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
        subtitle.text = when (call.state) {
            Call.STATE_RINGING -> "Incoming call"
            Call.STATE_HOLDING -> "On hold"
            Call.STATE_DIALING, Call.STATE_CONNECTING -> "Calling…"
            else -> "Connected"
        }
        if (call.state == Call.STATE_RINGING) startRingtone() else stopRingtone()
        controls.removeAllViews()
        val id = calls.firstOrNull { it === call }?.let { c -> "telecom-${c.details.creationTimeMillis}-${number.hashCode()}-${System.identityHashCode(c)}" } ?: return
        fun button(label: String, action: String, digit: String = "") {
            controls.addView(Button(this).apply { text = label; minHeight = dp(48); setOnClickListener { KitbridgeInCallService.act(id, action, digit); refresh() } }, lp(bottom = 8))
        }
        if (call.state == Call.STATE_RINGING) { button("Answer", "answer"); button("Decline", "decline") }
        else {
            button(if (call.state == Call.STATE_HOLDING) "Resume" else "Hold", if (call.state == Call.STATE_HOLDING) "unhold" else "hold")
            controls.addView(Button(this).apply { text = "Add call"; minHeight = dp(48); setOnClickListener { startActivity(Intent(Intent.ACTION_DIAL)) } }, lp(bottom = 8))
            button("Mute / unmute", "mute"); button("Speaker", "speaker")
            button("End call", "hangup")
            if (call.conferenceableCalls.isNotEmpty()) button("Merge calls", "merge")
        }
        val pad = GridLayout(this).apply { columnCount = 3 }
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#").forEach { d ->
            pad.addView(Button(this).apply { text = d; setOnClickListener { KitbridgeInCallService.act(id, "dtmf", d) } }, GridLayout.LayoutParams().apply { width = dp(72); height = dp(52) })
        }
        controls.addView(pad)
        if (calls.count { it.state == Call.STATE_ACTIVE || it.state == Call.STATE_HOLDING } > 1) button("Merge conference", "merge")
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
            row.forEach { digit -> line.addView(Button(this).apply { text = digit; setOnClickListener { number.append(digit) } }, LinearLayout.LayoutParams(dp(76), dp(58))) }
            col.addView(line)
        }
        col.addView(Button(this).apply { text = "Call"; setOnClickListener {
            val uri = android.net.Uri.fromParts("tel", number.text.toString(), null)
            runCatching { getSystemService(TelecomManager::class.java).placeCall(uri, Bundle()) }
                .onFailure { Toast.makeText(this@PhoneDialerActivity, "Call couldn't start", Toast.LENGTH_SHORT).show() }
            finish()
        } }, lp(top = 14))
        setContentView(col)
    }
}
