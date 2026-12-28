package com.igris.assistant

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager

/**
 * Listens for incoming phone state changes so IGRIS HUD knows when a call is ringing.
 */
class IgrisCallReceiver : BroadcastReceiver() {
    companion object {
        @Volatile
        var lastState: String = "IDLE"
        @Volatile
        var isRinging: Boolean = false
        @Volatile
        var onCallStateChanged: ((String) -> Unit)? = null
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        lastState = state
        isRinging = (state == TelephonyManager.EXTRA_STATE_RINGING)
        @Suppress("DEPRECATION")
        val incomingNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
        IgrisCallAnnouncer.onCallStateChanged(context, state, incomingNumber)
        onCallStateChanged?.invoke(state)
    }
}
