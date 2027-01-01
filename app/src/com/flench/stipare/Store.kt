package com.flench.stipare

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// kind: normal | launch_settings | configure_device | send_to_apps | fake
data class ActionDef(
    val id: String,
    var title: String,
    var kind: String, // var: parse() forces the two stub ids to "fake" (see below)
    val apps: MutableList<String>, // linked app package names, no cap
    val modes: List<String>        // empty = shows in every mode
)

data class Fav(val type: String, val ref: String) // type: action | app

// One JSON file holds everything: actions, links, favorites, settings.
// Loaded on app start, saved on every change, survives restarts.
class Store(private val ctx: Context) {
    var onboardingDone = false
    var hideFakeActions = false
    var itemSize = "medium" // small | medium | large — scales every list row
    var favoritesSet = false // true once the user has added/removed a favorite
    // Modes are individual toggles now, not a picker (Dec 29, 2026):
    // several can be on at once. Only vacation exists so far; work and
    // school come later. vacationMode = the plane button shows on Home;
    // vacationActive = the vacation favorites are currently showing.
    var vacationMode = false
    var vacationActive = false
    val vacationFavorites = mutableListOf<Fav>()
    // Last time the "this app is AI generated" reminder was shown, in
    // epoch millis. 0 = never shown, so it shows on the next open after
    // this build, then every 3 days after that.
    var lastAiReminderMs = 0L
    // Shizuku opt-in (Dec 30, 2026): true once Glenn taps "Control
    // system settings" in Settings and allows Shizuku. The Shizuku
    // controls only appear in Configure Device while this is true AND
    // Shizuku is actually running. Reset everything clears it (fresh
    // install state); the device-level WRITE_SECURE_SETTINGS grant
    // survives a reset, so re-allowing just re-shows the controls.
    var shizukuAllowed = false
    // Lock messages (Dec 30, 2026): Glenn's own list of messages for
    // the Other Apps lock to pick from, one at random each time it
    // appears. Empty = the built-in quotes are used (current behavior).
    val lockMessages = mutableListOf<String>()
    // Blocking pop-up wait (Dec 30, 2026): how long the countdown runs
    // before the Go / Close button appears, in seconds. One setting for
    // BOTH the Other Apps lock and the AI reminder. 3 seconds was too
    // short — Glenn blows right past it. Range 3–30, default 3.
    var waitSeconds = 3
    // Randomize Other Apps position (Dec 31, 2026): when true, the
    // Other Apps row sits at a random spot in the actions list each
    // time the list is built, instead of always last. Default true —
    // that is the feature; turning it off pins Other Apps last again.
    var randomizeOtherApps = true
    val actions = mutableListOf<ActionDef>()
    val favorites = mutableListOf<Fav>()
    val accessLog = mutableListOf<String>() // timestamped Other Apps launches, newest last; capped at 100

    private val file: File get() = File(ctx.filesDir, "stipare-data.json")

    fun load() {
        val raw = if (file.exists()) file.readText() else null
        if (raw != null) {
            try { parse(JSONObject(raw)); return } catch (_: Exception) { /* fall through to defaults */ }
        }
        parse(JSONObject(ctx.assets.open("default_actions.json").bufferedReader().readText()))
    }

    private fun parse(root: JSONObject) {
        onboardingDone = root.optBoolean("onboardingDone", false)
        hideFakeActions = root.optBoolean("hideFakeActions", false)
        itemSize = root.optString("itemSize", "medium").takeIf { it in setOf("small", "medium", "large") } ?: "medium"
        favoritesSet = root.optBoolean("favoritesSet", false)
        actions.clear()
        root.optJSONArray("actions")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val apps = mutableListOf<String>()
                o.optJSONArray("apps")?.let { a -> for (j in 0 until a.length()) apps.add(a.getString(j)) }
                val modes = mutableListOf<String>()
                o.optJSONArray("modes")?.let { m -> for (j in 0 until m.length()) modes.add(m.getString(j)) }
                actions.add(ActionDef(o.getString("id"), o.getString("title"), o.optString("kind", "normal"), apps, modes))
            }
        }
        // Renames (Dec 29, 2026): keep saved data in sync with the shipped
        // list, so an update shows the new names even though the saved file
        // takes precedence over the asset file. Glenn's rule: every action
        // title is a verb or verb + subject/object, max 5 words.
        val renames = mapOf(
            "send-receive-money" to "Send or receive money",
            "event-scheduler" to "Schedule events",
            "public-transit" to "Use public transit",
            "view-websites" to "View QR websites",
            "contact-management" to "Manage contacts",
            "phone" to "Call people",
            "camera" to "Take photos",
            "view-social" to "View social media",
            "passwords" to "Manage passwords",
            "two-fa" to "Get 2FA codes",
            "timers" to "Set timers",
            "alarms" to "Set alarms",
            "music-listening" to "Listen to music",
            "document-scanning" to "Scan documents",
            "task-management" to "Manage tasks",
            "email" to "Check email",
            "nfc-payments" to "Make NFC payments",
            "app-store" to "Open app store",
            "health" to "Track health",
            "prayer" to "Pray",
            "voice-recorder" to "Record voice",
            "habits" to "Track habits",
            "mobile-banking" to "Bank on mobile",
            "budget" to "Track budget",
            "translator" to "Translate languages"
        )
        for ((id, title) in renames) action(id)?.let { it.title = title }
        // Merge in any shipped actions missing from the saved file, so an
        // update can add new actions without wiping the user's links. The
        // saved file takes precedence over the asset file, so without this
        // a new action would only ever appear on a fresh install — Glenn
        // hit exactly that with Do calculations and View event schedules.
        try {
            val shipped = JSONObject(ctx.assets.open("default_actions.json").bufferedReader().readText())
            shipped.optJSONArray("actions")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.getString("id")
                    if (action(id) == null) {
                        val apps = mutableListOf<String>()
                        o.optJSONArray("apps")?.let { a -> for (j in 0 until a.length()) apps.add(a.getString(j)) }
                        val modes = mutableListOf<String>()
                        o.optJSONArray("modes")?.let { m -> for (j in 0 until m.length()) modes.add(m.getString(j)) }
                        actions.add(ActionDef(id, o.getString("title"), o.optString("kind", "normal"), apps, modes))
                    }
                }
            }
        } catch (_: Exception) { /* asset missing — keep what we have */ }
        // Fake actions never hold links (Dec 30, 2026): Glenn linked apps
        // to Scroll social media / Watch videos and tapping them launched
        // the app instead of the stub screen. A saved file's kind can't be
        // trusted on its own, so force the two stub ids to kind "fake" and
        // drop any links they hold — they can never launch anything. The
        // apps themselves stay installed and show up in Other Apps again,
        // which is exactly what the stub screen promises.
        for (a in actions) {
            if (a.id == "fake-social" || a.id == "fake-videos") {
                a.kind = "fake"
                a.apps.clear()
            }
        }
        favorites.clear()
        root.optJSONArray("favorites")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val f = Fav(o.getString("type"), o.getString("ref"))
                // No duplicates, and never more than 5 — even if an old
                // saved file somehow holds more.
                if (favorites.none { it.type == f.type && it.ref == f.ref }) favorites.add(f)
            }
        }
        if (favorites.size > 5) {
            val trimmed = favorites.take(5)
            favorites.clear(); favorites.addAll(trimmed)
        }
        vacationMode = root.optBoolean("vacationMode", false)
        vacationActive = root.optBoolean("vacationActive", false)
        vacationFavorites.clear()
        root.optJSONArray("vacationFavorites")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val f = Fav(o.getString("type"), o.getString("ref"))
                if (vacationFavorites.none { it.type == f.type && it.ref == f.ref }) vacationFavorites.add(f)
            }
        }
        if (vacationFavorites.size > 5) {
            val trimmed = vacationFavorites.take(5)
            vacationFavorites.clear(); vacationFavorites.addAll(trimmed)
        }
        if (!vacationMode) vacationActive = false
        lastAiReminderMs = root.optLong("lastAiReminderMs", 0L)
        shizukuAllowed = root.optBoolean("shizukuAllowed", false)
        // Lock messages: blank entries are dropped, so an empty or
        // whitespace-only message never becomes a blank lock screen.
        lockMessages.clear()
        root.optJSONArray("lockMessages")?.let { arr ->
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "").trim()
                if (s.isNotEmpty()) lockMessages.add(s)
            }
        }
        // Wait: clamped to 3–30, so a stale or hand-edited saved value
        // outside the range can never produce a 0-second (or 5-minute)
        // countdown.
        waitSeconds = root.optInt("waitSeconds", 3).coerceIn(3, 30)
        randomizeOtherApps = root.optBoolean("randomizeOtherApps", true)
        accessLog.clear()
        root.optJSONArray("accessLog")?.let { arr ->
            for (i in 0 until arr.length()) accessLog.add(arr.getString(i))
        }
    }

    fun save() {
        val root = JSONObject()
        root.put("onboardingDone", onboardingDone)
        root.put("hideFakeActions", hideFakeActions)
        root.put("itemSize", itemSize)
        root.put("favoritesSet", favoritesSet)
        root.put("vacationMode", vacationMode)
        root.put("vacationActive", vacationActive)
        root.put("lastAiReminderMs", lastAiReminderMs)
        root.put("shizukuAllowed", shizukuAllowed)
        root.put("waitSeconds", waitSeconds)
        root.put("randomizeOtherApps", randomizeOtherApps)
        root.put("lockMessages", JSONArray(lockMessages))
        val arr = JSONArray()
        for (a in actions) {
            val o = JSONObject()
            o.put("id", a.id); o.put("title", a.title); o.put("kind", a.kind)
            o.put("apps", JSONArray(a.apps))
            o.put("modes", JSONArray(a.modes))
            arr.put(o)
        }
        root.put("actions", arr)
        val favs = JSONArray()
        for (f in favorites) {
            val o = JSONObject(); o.put("type", f.type); o.put("ref", f.ref); favs.put(o)
        }
        root.put("favorites", favs)
        val vfavs = JSONArray()
        for (f in vacationFavorites) {
            val o = JSONObject(); o.put("type", f.type); o.put("ref", f.ref); vfavs.put(o)
        }
        root.put("vacationFavorites", vfavs)
        root.put("accessLog", JSONArray(accessLog))
        file.writeText(root.toString(2))
    }

    // Forced logging: every app opened from Other Apps is recorded with a
    // timestamp, newest last, capped at 100 entries. Saved immediately so
    // the entry survives even if the app is backgrounded right after.
    fun logAccess(entry: String) {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())
        accessLog.add("$ts — $entry")
        if (accessLog.size > 100) accessLog.removeAt(0)
        save()
    }

    fun action(id: String) = actions.firstOrNull { it.id == id }

    // The two stub (fake) actions. Their kind is "fake" in the shipped
    // file, but the check goes by id as well as kind: Glenn's install had
    // them behaving like normal actions, so no saved-data state may ever
    // route them anywhere but the stub screen or let an app be linked to
    // them. parse() also forces their kind to "fake" on load (above).
    fun isFake(a: ActionDef) = a.kind == "fake" || a.id == "fake-social" || a.id == "fake-videos"

    // Resets (Dec 30, 2026). Each granular reset clears ONLY its own
    // thing — nothing else. "Reset linked apps" in particular leaves
    // favorites and vacation mode exactly as they are, even if a
    // favorited app is now unlinked.
    fun resetAll() {
        onboardingDone = false
        hideFakeActions = false
        itemSize = "medium"
        favoritesSet = false
        vacationMode = false
        vacationActive = false
        vacationFavorites.clear()
        favorites.clear()
        accessLog.clear()
        lastAiReminderMs = 0L
        shizukuAllowed = false
        lockMessages.clear()
        waitSeconds = 3
        randomizeOtherApps = true
        for (a in actions) a.apps.clear()
    }
    fun resetLinks() {
        for (a in actions) a.apps.clear()
    }
    fun resetFavorites() {
        favorites.clear()
        // Stay true: the empty list is deliberate, so a fresh-install
        // default must NOT be re-applied over it on the next launch.
        favoritesSet = true
    }
    fun resetVacation() {
        vacationMode = false
        vacationActive = false
        vacationFavorites.clear()
    }
    fun resetSettings() {
        itemSize = "medium"
        hideFakeActions = false
        // The blocking wait is a setting, so it goes back to 3 seconds.
        // Lock messages are content, not a setting — they stay.
        waitSeconds = 3
        // Other Apps position randomization is a setting too — back to
        // on, which is the default (random spot, not pinned last).
        randomizeOtherApps = true
    }
    fun clearAccessLog() {
        accessLog.clear()
    }

    fun isExclusive(a: ActionDef) = a.kind == "configure_device" || a.kind == "send_to_apps"
}
