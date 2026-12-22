package com.facenative.android.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

@Serializable
enum class CallResult(val label: String) {
    ANSWERED("Answered"),
    MISSED("Missed"),
    DECLINED("Declined"),
    ELSEWHERE("Answered on another device"),
    BUSY("Missed while on another call"),
    NO_ANSWER("No answer"),
    CANCELLED("Cancelled"),
    FAILED("Could not connect");

    val isMissed get() = this == MISSED || this == BUSY
}

internal fun callResult(call: ActiveCallState, event: String, reason: String?): CallResult = when {
    call.connectedAtMs != null -> CallResult.ANSWERED
    event == "failed" -> CallResult.FAILED
    event == "declined" -> CallResult.DECLINED
    event == "responded_elsewhere" -> CallResult.ELSEWHERE
    call.phase == CallPhase.INCOMING_RINGING -> CallResult.MISSED
    reason == "local_hangup" -> CallResult.CANCELLED
    call.direction == CallDirection.OUTGOING -> CallResult.NO_ANSWER
    else -> CallResult.FAILED
}

@Serializable
data class CallHistory(val entries: List<CallLogEntry> = emptyList()) {
    fun add(entry: CallLogEntry) = CallHistory((listOf(entry) + entries).take(LIMIT))
    fun remove(entry: CallLogEntry) = CallHistory(entries - entry)

    companion object {
        const val LIMIT = 200
    }
}

@Serializable
data class Person(val handle: String, val name: String = "", val favorite: Boolean = false)

/** Names and favourites saved in this app only. The system contact list is never read in bulk. */
@Serializable
data class People(val all: List<Person> = emptyList()) {
    val favorites get() = all.filter { it.favorite }

    private fun find(handle: String) = handleKey(handle).let { key -> all.firstOrNull { handleKey(it.handle) == key } }

    fun name(handle: String) = find(handle)?.name?.ifBlank { null } ?: displayHandle(handle)
    fun hasName(handle: String) = !find(handle)?.name.isNullOrBlank()
    fun isFavorite(handle: String) = find(handle)?.favorite == true
    fun rename(handle: String, name: String) = update(handle) { it.copy(name = name.trim()) }
    fun favorite(handle: String, on: Boolean) = update(handle) { it.copy(favorite = on) }

    private fun update(handle: String, change: (Person) -> Person): People {
        val old = find(handle)
        val next = change(old ?: Person(handle))
        val keep = next.name.isNotBlank() || next.favorite
        return People(
            when {
                old == null -> if (keep) all + next else all
                keep -> all.map { if (it === old) next else it }
                else -> all - old
            }
        )
    }
}

fun displayHandle(handle: String) = handle.trim().removePrefix("tel:").removePrefix("mailto:")

/** The same person may arrive as tel:+1..., a typed local number, or a mixed-case email. */
internal fun handleKey(handle: String): String {
    val clean = displayHandle(handle)
    if ('@' in clean) return clean.lowercase(Locale.ROOT)
    val digits = clean.filter(Char::isDigit)
    // North American numbers match with or without the country code. Others need all digits.
    return when {
        digits.length == 11 && digits.startsWith("1") -> digits.drop(1)
        digits.isNotEmpty() -> digits
        else -> clean
    }
}

fun initials(name: String): String {
    val words = name.trim().split(Regex("\\s+")).filter { it.firstOrNull()?.isLetter() == true }
    val picked = if (words.size > 1) listOf(words.first(), words.last()) else words
    return picked.joinToString("") { it.first().uppercase(Locale.getDefault()) }
}

fun formatDuration(totalSecs: Long): String {
    val s = totalSecs.coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
    else "%d:%02d".format(s / 60, s % 60)
}

fun callTime(
    atMs: Long,
    nowMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
    use24Hour: Boolean = false
): String {
    val at = Instant.ofEpochMilli(atMs).atZone(zone)
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    fun format(pattern: String) = at.format(DateTimeFormatter.ofPattern(pattern, locale))
    return when (ChronoUnit.DAYS.between(at.toLocalDate(), today)) {
        0L -> format(if (use24Hour) "HH:mm" else "h:mm a")
        1L -> "Yesterday"
        in 2L..6L -> format("EEEE")
        else -> if (at.year == today.year) format("MMM d") else format("MMM d, yyyy")
    }
}

internal class JsonStore<T>(
    private val file: File,
    private val serializer: KSerializer<T>,
    private val empty: T
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** A file that cannot be read is set aside, because the next save would otherwise replace it. */
    fun load(): T {
        if (!file.exists()) return empty
        return runCatching { json.decodeFromString(serializer, file.readText()) }.getOrElse {
            runCatching {
                Files.move(file.toPath(), File(file.path + ".unreadable").toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            empty
        }
    }

    /** Written beside the original and then moved, so a crash cannot leave half a file. */
    fun save(value: T): Boolean = runCatching {
        val next = File(file.path + ".tmp")
        next.writeText(json.encodeToString(serializer, value))
        Files.move(next.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        true
    }.getOrDefault(false)
}
