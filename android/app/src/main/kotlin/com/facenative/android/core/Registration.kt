package com.facenative.android.core

import java.net.URI
import kotlinx.serialization.Serializable

internal const val LEGACY_BRIDGE = "https://registration-relay.beeper.com"

/** Returns the https origin for a typed address, or null if it is not one. */
internal fun bridgeOrigin(text: String): String? = runCatching {
    val typed = text.trim()
    val uri = URI(if ("://" in typed) typed else "https://$typed")
    val ok = uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
        uri.rawQuery == null && uri.rawFragment == null && uri.port in -1..65535 &&
        uri.port != 0 && uri.rawPath in listOf("", "/")
    if (ok) "https://" + uri.host.lowercase() + (if (uri.port == -1) "" else ":${uri.port}") else null
}.getOrNull()

@Serializable
data class RegistrationStatus(
    val registeredAt: Long? = null,
    val renewAt: Long? = null,
    val registration: String,
    val push: String,
    val saved: Boolean = true
) {
    val stopped get() = registration == "stopped"
    val failed get() = registration == "retrying" || stopped || !saved
    val reminderAt: Long? get() {
        val due = renewAt ?: return null
        // For short heartbeat intervals avoid immediately reminding on every refresh.
        val interval = registeredAt?.let { (due - it).coerceAtLeast(0) }
        return due - minOf(3600L, interval?.div(4) ?: 3600L)
    }

    fun advice(now: Long): String = when {
        !saved -> "Registration could not be saved. Check Android storage."
        stopped -> "Registration stopped. Keep the iPhone online and sign in again in FaceNative Settings."
        registration == "retrying" -> "Renewal failed. Bring the iPhone online. FaceNative will retry."
        registration == "working" -> "Renewing registration. Keep the iPhone online."
        renewAt == null -> "Renewal time unavailable. Keep the iPhone online."
        now >= renewAt -> "Renewal is due. Connect the iPhone to Wi-Fi."
        now >= (reminderAt ?: renewAt) -> "Renewal is approaching. Bring the iPhone online."
        else -> "Apple may request an earlier renewal. Calls can stop if the iPhone is offline."
    }
}

data class RelayCheck(
    val checking: Boolean = false,
    val reachable: Boolean? = null,
    val at: Long? = null,
    val firstMiss: Long? = null
) {
    fun result(ok: Boolean, now: Long) = RelayCheck(
        reachable = ok,
        at = now,
        firstMiss = if (ok) null else firstMiss ?: now
    )
}
