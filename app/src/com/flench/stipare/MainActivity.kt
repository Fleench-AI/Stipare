package com.flench.stipare

import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.net.TetheringInterface
import android.net.TetheringManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.RemoteException
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.*
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : Activity() {

    // True black palette: every background is #000000, regardless of
    // system theme. (Theme StipareDark covers the widgets; these cover
    // the views built here.) The divider is a #222222 hairline so the
    // line itself is still visible against black.
    private val C_BG = 0xFF000000.toInt()
    private val C_TEXT = 0xFFEDEDED.toInt()
    private val C_SUB = 0xFFAAAAAA.toInt()
    private val C_DIM = 0xFF999999.toInt()
    private val C_DIV = 0xFF222222.toInt()

    private lateinit var store: Store
    private lateinit var container: FrameLayout
    private val stack = ArrayDeque<Screen>()
    private val handler = Handler(Looper.getMainLooper())
    // Home fade (Dec 30, 2026): when Home is pressed while inside
    // Stipare, the home screen fades in instead of animating like a
    // new activity popping up. Set only on the Home-intent path
    // (onNewIntent); consumed by homeView() on the next build, so
    // back-button and other navigation keep their normal animations.
    private var fadeHomeIn = false
    // The two-tier home clock: hour over minutes, date below. Kept as
    // fields so the 30-second tick can update them in place.
    private var hourView: TextView? = null
    private var minuteView: TextView? = null
    private var dateView: TextView? = null
    private var appsCache: List<AppInfo>? = null
    // Auto-detect installs (Dec 30, 2026): the installed package set
    // Glenn last saw. Compared on every resume and on every package
    // broadcast, so a newly installed app appears without a force-stop.
    private var knownAppPkgs: Set<String>? = null
    // Package broadcasts fire the moment an app is installed, removed
    // or replaced. The receiver just refreshes the lists if the set
    // changed — it never touches the store or the navigation stack.
    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshAppsIfChanged()
        }
    }
    // Stipare modules (Dec 30, 2026): apps that carry the
    // com.flench.stipare.MODULE meta-data tag, live under
    // com.flench.stipare.*, and are signed with the same key as Stipare.
    // They never appear in any app list — only in Configure Device
    // (the one settings menu now; placement no longer filters which
    // surface shows them, since Settings and Configure are the same
    // menu — see configureView()).
    data class ModuleInfo(val pkg: String, val label: String, val kind: String, val placement: String)
    private var modulesCache: List<ModuleInfo> = emptyList()
    private var modulePkgs: Set<String> = emptySet()
    private var modulesScanned = false
    // Module tags (Dec 30, 2026). Detection is the meta-data tag + the
    // package prefix + the shared signature — no Binder status query
    // anymore (the status line in Settings claimed a module was on even
    // when it wasn't, so it's gone entirely, not fixed).
    companion object {
        const val MODULE_TAG = "com.flench.stipare.MODULE"
        const val MODULE_PLACEMENT_TAG = "com.flench.stipare.MODULE_PLACEMENT"
        const val MODULE_PKG_PREFIX = "com.flench.stipare."
        // Runtime permission requests for the system settings controls.
        const val REQ_BLUETOOTH_CONNECT = 1001
        const val REQ_CAMERA = 1002
        // Shizuku permission request code (Dec 30, 2026).
        const val REQ_SHIZUKU = 1003
    }
    // Kept as a field (not a local) so favoriting an app from the All Apps
    // list doesn't reset the "not linked only" filter on refresh.
    private var allAppsUnlinkedOnly = false
    // System settings controls (Dec 30, 2026): the flashlight has no
    // system query for its state, so Stipare tracks the torch it turned
    // on itself. A runtime-permission toggle waits here while the system
    // permission dialog is up, and applies if the user grants it.
    private var torchOn = false
    private var pendingPermissionAction: (() -> Unit)? = null
    private var pendingPermissionCode = 0
    // Shizuku (Dec 30, 2026): listeners that refresh the Configure menu
    // when the Shizuku binder appears or dies, so the Shizuku controls
    // show up when Shizuku starts and the notice shows when it drops.
    // Registered in onCreate, removed in onDestroy.
    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode != REQ_SHIZUKU) return@OnRequestPermissionResultListener
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            // Permission granted — now grant the system-level permissions
            // at the shell level (pm grant through the Shizuku binder),
            // off the UI thread (the shell command blocks until it exits).
            Thread {
                val granted = grantShizukuPermissions()
                runOnUiThread {
                    if (granted) {
                        store.shizukuAllowed = true; store.save()
                        // The tethering grant may have landed too — retry
                        // the hotspot state callback now.
                        registerTetheringCallback()
                        toast("System settings controls on")
                    } else {
                        toast("Could not grant the system settings permission — make sure Shizuku is running and try again")
                    }
                    refresh()
                }
            }.start()
        } else {
            toast("Shizuku permission denied — system settings controls stay off")
            refresh()
        }
    }
    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        // Shizuku started: if the Configure menu (or a system settings
        // section menu behind it) is open, rebuild it so the Shizuku
        // controls appear (and the notice goes away).
        if (stack.isNotEmpty() && (stack.last() == Screen.Configure || stack.last() is Screen.SystemSection)) refresh()
    }
    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        // Shizuku died: if the Configure menu (or a system settings
        // section menu behind it) is open, rebuild it so the Shizuku
        // controls hide and the "not running" notice shows.
        if (stack.isNotEmpty() && (stack.last() == Screen.Configure || stack.last() is Screen.SystemSection)) refresh()
    }
    // Hotspot (Dec 30, 2026): TetheringManager has no synchronous state
    // query in API 36, so the state is tracked by a TetheringEvent-
    // Callback (registered below) plus the start/stop callbacks. Like
    // the flashlight, it can go stale if the hotspot is switched
    // elsewhere while the callback is not registered.
    private var hotspotOn = false
    private var tetheringManager: TetheringManager? = null
    private var tetheringCallbackRegistered = false
    private val tetheringCallback = object : TetheringManager.TetheringEventCallback {
        override fun onTetheredInterfacesChanged(interfaces: Set<TetheringInterface>) {
            val on = interfaces.any { it.type == TetheringManager.TETHERING_WIFI }
            if (on != hotspotOn) {
                hotspotOn = on
                if (stack.isNotEmpty() && (stack.last() == Screen.Configure || stack.last() is Screen.SystemSection)) refresh()
            }
        }
    }
    private fun registerTetheringCallback() {
        if (tetheringCallbackRegistered) return
        val tm = try { getSystemService(TetheringManager::class.java) } catch (_: Exception) { null } ?: return
        tetheringManager = tm
        try {
            tm.registerTetheringEventCallback(mainExecutor, tetheringCallback)
            tetheringCallbackRegistered = true
        } catch (_: Exception) { /* no tethering permission — hotspot state stays as the field */ }
    }

    data class AppInfo(val label: String, val pkg: String)

    sealed interface Screen {
        data object Home : Screen
        data object Onboarding : Screen
        data class ActionDetail(val actionId: String) : Screen
        data object AllApps : Screen
        data class LinkPicker(val pkg: String) : Screen
        data object OtherApps : Screen
        data object ActionsAZ : Screen
        data object Configure : Screen
        // No separate Settings screen anymore (Dec 30, 2026): the
        // launcher settings live inline in Configure Device.
        // System settings sections (Dec 31, 2026): each section is its
        // own menu (subpage) — Connectivity, Display, Sound, Device —
        // listed under a "System settings" group in Configure Device.
        // The old single SystemControls menu (one page with all four
        // sections) is gone. id is one of "connectivity", "display",
        // "sound", "device".
        data class SystemSection(val id: String) : Screen
        data object LockMessages : Screen
        data object Favorites : Screen
        data object FavoritePicker : Screen
        data object Breathing : Screen
        data class Stub(val actionId: String) : Screen
        data object AccessLog : Screen
        data object VacationFavorites : Screen
        data object OtherAppsLock : Screen
        data object AiReminder : Screen
        data object Reset : Screen
    }

    private val quotes = listOf(
        "Focus is a matter of deciding what not to do.",
        "The best time to start was yesterday. The next best time is now.",
        "Small deeds done are better than great deeds planned.",
        "Simplicity is the soul of efficiency.",
        "You will never find time for anything. If you want time, you must make it.",
        "Either you run the day or the day runs you.",
        "Distraction is the enemy of depth.",
        "What gets measured gets managed."
    )

    private val tick = object : Runnable {
        override fun run() {
            val now = Date()
            hourView?.text = SimpleDateFormat("hh", Locale.getDefault()).format(now)
            minuteView?.text = SimpleDateFormat("mm", Locale.getDefault()).format(now)
            dateView?.text = SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(now)
            handler.postDelayed(this, 30_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        store.load()
        // Fresh install (no user data yet): the home favorites default to
        // the five from Glenn's mockup. Once the user has set favorites,
        // theirs win — defaults are never re-applied over them.
        if (store.favorites.isEmpty() && !store.favoritesSet) {
            store.favorites.addAll(defaultFavorites())
            store.save()
        }
        scanModules() // modules, before the first screen builds its lists
        container = FrameLayout(this)
        container.setBackgroundColor(C_BG)
        setContentView(container)
        // Safe area (Dec 30, 2026): nothing draws under the navigation
        // bar or in the status bar area. The container holds every
        // screen, so padding it by the system-bar insets keeps ALL
        // content — home, lists, settings, Configure, lock, AI reminder
        // — inside the safe area: below the status bar, above the nav
        // bar. (Target SDK 36 enforces edge-to-edge on Android 15, so
        // without this the content sits under the bars.) Home keeps its
        // layout — the clock and the favorites just sit inside the safe
        // area now. System bars only, not the keyboard: Stipare has no
        // text input, and the IME inset would shift content for no
        // reason.
        container.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        container.requestApplyInsets()
        // Shizuku listeners (Dec 30, 2026): the Configure menu rebuilds
        // when the binder appears or dies, so the controls and the
        // "not running" notice track Shizuku's real state.
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        Shizuku.addBinderReceivedListener(shizukuBinderReceivedListener)
        Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        // Auto-detect installs (Dec 30, 2026): package broadcasts
        // refresh the app lists live, so a newly installed app appears
        // without a force-stop. Runtime receiver — Stipare is the
        // default launcher, so this process is normally alive; onResume
        // is the backstop for a dead process, and a fresh launch
        // re-queries anyway.
        val packageFilter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(packageReceiver, packageFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(packageReceiver, packageFilter)
        }
        // Hotspot state: try to register the tethering callback now; it
        // is retried after a Shizuku opt-in, when the tethering
        // permission may have been granted.
        registerTetheringCallback()
        handler.post(tick)
        // Back button via the platform dispatcher (API 33+). The manifest
        // sets android:enableOnBackInvokedCallback="true", which is what
        // lets this registration through the framework's checker. The
        // callback is registered after the Activity's own internal one at
        // the same priority, so it becomes the top callback and the Window
        // Manager invokes only it — the old onBackPressed() path is
        // bypassed, never double-handled. There are no pop-up dialogs
        // anymore: the lock and the AI reminder are full screens now, so
        // back pops the lock like any screen and does nothing on the
        // reminder screen.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                object : OnBackInvokedCallback {
                    override fun onBackInvoked() = handleBack()
                }
            )
        }
        show(if (store.onboardingDone) Screen.Home else Screen.Onboarding)
    }

    // One back handler for every path. The screen stack models navigation,
    // so back always returns to the screen the user came from: the actions
    // list goes back to Home, Configure / link picker / All Apps /
    // favorites manager go back to their caller. On Home (or Onboarding)
    // the stack has one screen, so back does nothing — it never exits or
    // drops out of the launcher.
    private fun handleBack() {
        // The AI reminder can't be skipped: back does nothing on it.
        // Close is the only way out, once it appears.
        if (stack.last() == Screen.AiReminder) return
        store.save() // back press saves, like the Save button
        if (stack.size > 1) { stack.removeLast(); refresh(preserveScroll = false) }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // API 33+: back is owned by our OnBackInvokedDispatcher callback
            // (registered in onCreate). This override is a no-op here so the
            // Activity's internal back path can never double-handle a press
            // or finish the launcher.
        } else {
            // Below API 33 there is no framework dispatcher, so the
            // deprecated override is the back path.
            handleBack()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        try { unregisterReceiver(packageReceiver) } catch (_: Exception) { }
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
        Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        if (tetheringCallbackRegistered) {
            try { tetheringManager?.unregisterTetheringEventCallback(tetheringCallback) } catch (_: Exception) { }
        }
        super.onDestroy()
    }

    // Every time the app comes to the foreground, check whether the AI
    // reminder is due. The 3-day gate keeps it from repeating on every
    // return from another app.
    override fun onResume() {
        super.onResume()
        maybeShowAiReminder()
        // Auto-detect installs (Dec 30, 2026): the app set may have
        // changed while Stipare was in the background. This is the
        // backstop for the package broadcast (a dead process has no
        // receiver). It rebuilds the current screen only if the set
        // actually changed, so a resume with no change replays nothing.
        val refreshed = refreshAppsIfChanged()
        // System settings controls (Dec 30, 2026): re-read the real
        // system state when coming back to the Configure menu or a
        // system settings section menu behind it — e.g. after granting
        // WRITE_SETTINGS or notification policy access, or after
        // answering the Bluetooth enable dialog.
        if (!refreshed && stack.isNotEmpty() && (stack.last() == Screen.Configure || stack.last() is Screen.SystemSection)) refresh()
    }

    // Runtime permissions for the system settings controls (Bluetooth,
    // camera). A toggle that asked for a permission applies itself if
    // the user grants it; a denial gets a toast, and the menu rebuilds
    // either way so the toggle shows the true state.
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == pendingPermissionCode && pendingPermissionAction != null) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                pendingPermissionAction?.invoke()
            } else {
                toast("Permission needed to change that setting")
            }
            pendingPermissionAction = null
            pendingPermissionCode = 0
        }
        if (stack.isNotEmpty()) refresh()
    }

    // Going Home resets to the home screen (Dec 30, 2026): the launcher
    // IS the home screen, so pressing the system Home button must land
    // on Home, not on whatever screen was open. The manifest sets
    // launchMode="singleTask", so the HOME intent is delivered here via
    // onNewIntent instead of creating a second MainActivity — with the
    // old standard mode the task was just brought forward untouched, so
    // Home left him on the last screen he was on. Back is untouched: it
    // still walks the stack, and does nothing on Home. The stack reset
    // also detaches the old screen's views, which stops any running
    // countdown (lock / AI reminder) via their detach listeners.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_HOME)) {
            if (store.onboardingDone) {
                // Fade, don't pop (Dec 30, 2026): the task coming
                // forward plays the default "new activity" open
                // animation, which looks like a relaunch. A fade
                // transition plus a fade of the home content itself
                // reads as just arriving home. Stack reset unchanged.
                fadeHomeIn = true
                stack.clear()
                show(Screen.Home)
                overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
            }
        }
    }

    // ---- navigation ----
    private fun show(screen: Screen) { stack.addLast(screen); refresh(preserveScroll = false) }
    // Scroll position (Dec 31, 2026): rebuilding a menu after a
    // control tap used to dump the user back to the top — the whole
    // menu was rebuilt to refresh one control's state, and the new
    // ScrollView starts at 0. Now a same-screen rebuild saves the
    // current ScrollView's position and puts it back after the
    // rebuild, so a toggle or picker leaves you where you were.
    // Navigation passes preserveScroll = false, so a newly opened
    // menu still starts at the top, as the one-handed design wants.
    // The restore is posted, so it runs after layout, when the new
    // ScrollView knows its content height; scrollTo clamps if the
    // content shrank. Screens with no ScrollView (Home, the
    // countdown screens) have nothing to save or restore.
    private fun refresh(preserveScroll: Boolean = true) {
        val oldY = if (preserveScroll) findScrollView(container)?.scrollY ?: 0 else 0
        container.removeAllViews()
        hourView = null; minuteView = null; dateView = null
        container.addView(build(stack.last()))
        if (preserveScroll && oldY > 0) {
            val sv = findScrollView(container)
            sv?.post { sv.scrollTo(0, oldY) }
        }
    }
    // The first ScrollView under a view, if any. Menus built with
    // bottomScroll() or scroll() hold exactly one; Home and the
    // countdown screens hold none.
    private fun findScrollView(v: View?): ScrollView? {
        if (v == null) return null
        if (v is ScrollView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findScrollView(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    // List item size (Configure Device): Small / Medium / Large. Both the text size
    // and the row height of every list row in the app scale with it.
    private val itemScale: Float get() = when (store.itemSize) {
        "small" -> 0.8f
        "large" -> 1.25f
        else -> 1f
    }
    private fun itemSp(base: Float) = base * itemScale
    private fun itemDp(base: Int) = (base * itemScale).toInt()

    // One-handed list geometry: content taller than 60% of the screen is a
    // long list and starts under a 40% top offset, so its first rows sit
    // low on screen (thumb reach). The offset is part of the scrollable
    // content, so it scrolls away as you scroll up and rows can travel to
    // the top of the screen. Shorter lists sit at the bottom edge.
    private val LIST_LONG_FRACTION = 0.60f
    private val LIST_TOP_OFFSET_FRACTION = 0.40f

    // Windows Phone (Metro) list entrance: rows slide in slightly from the
    // side and fade in, one after another with a short stagger. Quick and
    // subtle — ~220ms per row, ~35ms apart, capped so long lists settle
    // fast. Plain ViewPropertyAnimator, no extra dependencies.
    private fun metroIn(view: View, index: Int) {
        view.alpha = 0f
        view.translationX = dp(28).toFloat()
        view.animate().alpha(1f).translationX(0f)
            .setStartDelay(minOf(index, 12) * 35L)
            .setDuration(220)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .start()
    }

    // ---- view helpers ----
    private fun column(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(16), dp(24), dp(16))
    }
    private fun scroll(col: LinearLayout): ScrollView = ScrollView(this).apply {
        addView(col.apply { layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) })
    }
    // One-handed lists, corrected: every list opens at its FIRST item,
    // positioned lower on the screen (in thumb reach), and you scroll UP
    // to see the rest. Short lists sit at the bottom edge (weight-1
    // spacer); long lists start under a top offset so the first rows sit
    // low on screen, and scroll up in normal order. Nothing auto-scrolls
    // to the end. The offset is decided up front from the measured
    // content height, so nothing shifts after layout — and for long lists
    // it lives INSIDE the scrollable content, so it scrolls away as you
    // scroll up and rows can travel to the top of the screen.
    private fun bottomScroll(col: LinearLayout): View {
        val screenH = resources.displayMetrics.heightPixels
        val widthSpec = View.MeasureSpec.makeMeasureSpec(resources.displayMetrics.widthPixels, View.MeasureSpec.EXACTLY)
        col.measure(widthSpec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val longList = col.measuredHeight > (screenH * LIST_LONG_FRACTION).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(C_BG)
        }
        if (longList) {
            val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            wrap.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (screenH * LIST_TOP_OFFSET_FRACTION).toInt()) })
            wrap.addView(col.apply { layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) })
            val sv = ScrollView(this).apply { addView(wrap) }
            root.addView(sv.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT) })
        } else {
            val sv = ScrollView(this).apply {
                addView(col.apply { layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) })
            }
            root.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f) })
            root.addView(sv.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) })
        }
        // Windows Phone entrance: the rows cascade in after the title.
        for (i in 1 until col.childCount) metroIn(col.getChildAt(i), i - 1)
        return root
    }
    private fun header(text: String): TextView = TextView(this).apply {
        this.text = text; textSize = 14f; setTextColor(C_DIM)
        setPadding(dp(4), dp(20), dp(4), dp(4))
    }
    private fun divider(): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply { topMargin = dp(8); bottomMargin = dp(8) }
        setBackgroundColor(C_DIV)
    }
    private fun row(title: String, sub: String? = null, showArrow: Boolean = false, onClick: (() -> Unit)? = null): View {
        val outer = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(4), dp(itemDp(14)), dp(4), dp(itemDp(14))) }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) }
        col.addView(TextView(this).apply { text = title; textSize = itemSp(20f); setTextColor(C_TEXT) })
        if (sub != null) col.addView(TextView(this).apply { text = sub; textSize = itemSp(14f); setTextColor(C_SUB) })
        outer.addView(col)
        // Arrow rule: a row that opens a menu or another screen gets a
        // right-edge arrow; a row that acts in place gets none.
        if (showArrow) outer.addView(TextView(this).apply { text = "→"; textSize = itemSp(20f); setTextColor(C_TEXT) })
        if (onClick != null) outer.setOnClickListener { onClick() }
        return outer
    }
    // Plain text row in the paper-mockup style: title on the left, an arrow
    // pinned to the right edge when the row opens a list (an action with
    // linked apps). No icons, no badges, no stars.
    private fun plainRow(title: String, showArrow: Boolean, onClick: (() -> Unit)? = null): View {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(4), dp(itemDp(14)), dp(4), dp(itemDp(14))) }
        r.addView(TextView(this).apply {
            text = title; textSize = itemSp(20f); setTextColor(C_TEXT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (showArrow) r.addView(TextView(this).apply { text = "→"; textSize = itemSp(20f); setTextColor(C_TEXT) })
        if (onClick != null) r.setOnClickListener { onClick() }
        return r
    }
    private fun checkRow(title: String, checked: Boolean, onToggle: (Boolean) -> Unit): View {
        val cb = CheckBox(this).apply { text = title; isChecked = checked; textSize = itemSp(18f); setTextColor(C_TEXT); setPadding(dp(4), dp(itemDp(10)), dp(4), dp(itemDp(10))) }
        cb.setOnCheckedChangeListener { _, v -> onToggle(v) }
        return cb
    }

    // ---- modules ----
    // Detection is a PackageManager query — no module ever runs (Dec 30,
    // 2026). Runs at startup and whenever Configure Device opens, so a module
    // installed while Stipare is running shows up without a restart.
    private fun scanModules() {
        val found = mutableListOf<ModuleInfo>()
        try {
            val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                packageManager.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong()))
            else @Suppress("DEPRECATION") packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
            for (ai in apps) {
                val kind = ai.metaData?.getString(MODULE_TAG) ?: continue
                if (!ai.packageName.startsWith(MODULE_PKG_PREFIX)) continue
                if (!signaturesMatch(ai.packageName)) continue
                val placement = ai.metaData?.getString(MODULE_PLACEMENT_TAG) ?: "settings"
                found.add(ModuleInfo(ai.packageName, ai.loadLabel(packageManager).toString().trim(), kind, placement))
            }
        } catch (_: Exception) { /* no modules visible — treat as none */ }
        val newPkgs = found.map { it.pkg }.toSet()
        if (newPkgs != modulePkgs) appsCache = null // a module appeared or vanished: reload the app lists
        modulePkgs = newPkgs
        modulesCache = found
        modulesScanned = true
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun certDigests(pkg: String): Set<String>? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val flags = PackageManager.GET_SIGNING_CERTIFICATES
                val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                    packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(flags.toLong()))
                else @Suppress("DEPRECATION") packageManager.getPackageInfo(pkg, flags)
                info.signingInfo?.apkContentsSigners?.map { sha256(it.toByteArray()) }?.toSet()
            } else {
                @Suppress("DEPRECATION")
                val info = packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
                @Suppress("DEPRECATION")
                info.signatures?.map { sha256(it.toByteArray()) }?.toSet()
            }
        } catch (_: Exception) { null }
    }

    // Same signing key as Stipare itself. Package names aren't reserved —
    // anyone can name an app com.flench.stipare.anything and add the tag —
    // so the signature is the real trust anchor. Mismatch = ignored.
    private fun signaturesMatch(pkg: String): Boolean {
        val self = certDigests(packageName) ?: return false
        val other = certDigests(pkg) ?: return false
        return self.intersect(other).isNotEmpty()
    }

    // ---- app loading ----
    private fun loadApps(): List<AppInfo> {
        appsCache?.let { return it }
        if (!modulesScanned) scanModules()
        val intent = Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            packageManager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
        else @Suppress("DEPRECATION") packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        val out = list.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            // Modules never appear in any app list — All Apps, Other Apps,
            // the link picker and the favorites pickers all come from here.
            if (pkg == packageName || pkg in modulePkgs) null
            else AppInfo(info.loadLabel(packageManager).toString().trim(), pkg)
        }.distinctBy { it.pkg }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
        appsCache = out
        return out
    }
    // Auto-detect installs (Dec 30, 2026): refreshes the app lists
    // when the installed set actually changed — a newly installed app
    // (e.g. Syncthing-Fork) appears without a force-stop and reopen.
    // The package broadcast is the trigger and onResume is the
    // backstop (a process that was dead has no receiver). The module
    // scan re-runs too, in case the new app is a module. Screens with
    // a running countdown (lock, AI reminder, breathing) are not
    // rebuilt: a rebuild would restart their timer. They show no app
    // list, so the stale view is harmless — the next navigation builds
    // fresh. A resume with no change rebuilds nothing, so the home
    // entrance does not replay every time the user comes back.
    // Returns true if it rebuilt the current screen.
    private fun refreshAppsIfChanged(): Boolean {
        val before = knownAppPkgs
        appsCache = null
        scanModules()
        val after = loadApps().map { it.pkg }.toSet()
        knownAppPkgs = after
        if (before == null) return false // first check: the screen was just built from this data
        if (before == after) return false
        if (stack.isEmpty()) return false
        return when (stack.last()) {
            Screen.OtherAppsLock, Screen.AiReminder, Screen.Breathing -> false
            else -> { refresh(); true }
        }
    }
    private fun appLabel(pkg: String): String = loadApps().firstOrNull { it.pkg == pkg }?.label ?: pkg
    // Duplicate display names (Dec 30, 2026): two apps can share the
    // exact same label (Samsung Messages and Google Messages are both
    // "Messages"). Every app list counts its labels; a label that
    // appears more than once in that list gets the package name shown
    // underneath it as a small dim subheading, so the two can be told
    // apart. Unique names show no subheading.
    private fun duplicateLabels(apps: List<AppInfo>): Set<String> {
        val counts = mutableMapOf<String, Int>()
        for (a in apps) counts[a.label] = (counts[a.label] ?: 0) + 1
        return counts.filter { it.value > 1 }.keys
    }
    private fun launchApp(pkg: String) {
        val i = packageManager.getLaunchIntentForPackage(pkg)
        if (i != null) startActivity(i) else toast("Can't launch that app")
    }
    // "Linked" means linked to any action at all — including Send to
    // other Apps and Configure Device (Dec 30, 2026). An app linked to
    // Send IS linked, just to that tab, so it must not show in the Not
    // linked only filter. The 79352cd change counted send-links as
    // unlinked, which wrongly put them in the filter.
    private fun linkedToAnything(pkg: String) = store.actions.any { it.apps.contains(pkg) }

    // But it DOES live in Other Apps: an app belongs there when it has no
    // link except possibly to Send to other Apps. Configure Device apps
    // don't go to Other Apps — they live on the Configure page.
    private fun inOtherApps(pkg: String) = store.actions.none { it.kind != "send_to_apps" && it.apps.contains(pkg) }

    // ---- favorites ----
    // Favorites are capped at 5. The cap is enforced here on every add path
    // (star from the app list, pick from the Favorites manager), and Store
    // also trims on load, so the list can never hold more than 5.
    private fun toggleFav(type: String, ref: String, label: String) {
        val existing = store.favorites.firstOrNull { it.type == type && it.ref == ref }
        if (existing != null) {
            store.favorites.remove(existing); store.favoritesSet = true; store.save(); toast("Removed $label from favorites")
        } else {
            if (store.favorites.size >= 5) { toast("Favorites is full (5 max)"); return }
            store.favorites.add(Fav(type, ref)); store.favoritesSet = true; store.save(); toast("Added $label to favorites")
        }
        refresh()
    }
    private fun favLabel(f: Fav): String = when (f.type) {
        "action" -> store.action(f.ref)?.title ?: f.ref
        else -> appLabel(f.ref)
    }
    // The five default favorites (Glenn's mockup, Dec 29, 2026), used only
    // when there is no user data yet. Messages / Phone / Maps are apps that
    // launch directly; Use public transit and Listen to music are actions
    // that open a menu. The SMS and dialer apps come from the system
    // defaults, with the usual package names as fallbacks; Maps is Google
    // Maps (com.google.android.apps.maps).
    private fun defaultFavorites(): List<Fav> {
        val out = mutableListOf<Fav>()
        resolveSmsPackage()?.let { out.add(Fav("app", it)) }
        resolveDialerPackage()?.let { out.add(Fav("app", it)) }
        if (store.action("public-transit") != null) out.add(Fav("action", "public-transit"))
        resolveMapsPackage()?.let { out.add(Fav("app", it)) }
        if (store.action("music-listening") != null) out.add(Fav("action", "music-listening"))
        return out
    }
    private fun launchable(pkg: String) = packageManager.getLaunchIntentForPackage(pkg) != null
    private fun pkgByLabel(label: String) = loadApps().firstOrNull { it.label.equals(label, ignoreCase = true) }?.pkg
    private fun resolveSmsPackage(): String? {
        Telephony.Sms.getDefaultSmsPackage(this)?.takeIf { launchable(it) }?.let { return it }
        for (pkg in listOf("com.google.android.apps.messaging", "com.samsung.android.messaging", "com.android.mms")) {
            if (launchable(pkg)) return pkg
        }
        return pkgByLabel("Messages")
    }
    private fun resolveDialerPackage(): String? {
        val tm = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
        tm?.defaultDialerPackage?.takeIf { launchable(it) }?.let { return it }
        for (pkg in listOf("com.google.android.dialer", "com.samsung.android.dialer", "com.android.dialer")) {
            if (launchable(pkg)) return pkg
        }
        return pkgByLabel("Phone")
    }
    private fun resolveMapsPackage(): String? {
        if (launchable("com.google.android.apps.maps")) return "com.google.android.apps.maps"
        return pkgByLabel("Maps")
    }
    private fun openFav(f: Fav) {
        if (f.type == "action") {
            val a = store.action(f.ref) ?: return
            onActionTap(a)
        } else launchApp(f.ref)
    }

    // ---- action tapping ----
    private fun onActionTap(a: ActionDef) {
        // A stub (fake) action ALWAYS opens the unavailable screen (Dec
        // 30, 2026) — never a linked app, whatever its saved state says.
        // The check goes by id as well as kind: Glenn's install had
        // these two launching their linked apps, so a stale kind in the
        // saved file must not be able to bypass the stub. (Store.parse()
        // also forces their kind to "fake" and drops their links on load,
        // and the link picker no longer lists them at all.)
        if (store.isFake(a)) { show(Screen.Stub(a.id)); return }
        when (a.kind) {
            // Launch System Settings and Configure Device open the same
            // menu (Dec 30, 2026): it bundles the launcher settings, a row
            // that launches the default Android Settings app (not a linked
            // app), and the apps linked under Configure Device. Both
            // actions stay in the list.
            "launch_settings" -> show(Screen.Configure)
            "configure_device" -> show(Screen.Configure)
            "send_to_apps" -> {
                val i = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, "Shared from AI Stipare") }
                startActivity(Intent.createChooser(i, "Send to"))
            }
            else -> {
                // 1 linked app: launch it directly, no menu. 0: message. 2-3: list.
                when (a.apps.size) {
                    0 -> show(Screen.ActionDetail(a.id))
                    1 -> launchApp(a.apps[0])
                    else -> show(Screen.ActionDetail(a.id))
                }
            }
        }
    }
    // A stub (fake action) opens a plain text screen: the thing is
    // unavailable, and the only way to it is through Other Apps — which
    // gets logged. No button to Other Apps, just one back to Home.
    private fun stubView(actionId: String): View {
        val a = store.action(actionId) ?: return homeView()
        val col = column()
        col.addView(TextView(this).apply { text = a.title; textSize = 26f; setTextColor(C_TEXT); setPadding(dp(4), dp(8), dp(4), dp(16)) })
        col.addView(TextView(this).apply {
            text = "This is unavailable. If you truly need to do this, you can access the apps for this under Other Apps. It will be logged for later."
            textSize = 18f; setTextColor(C_TEXT); setPadding(dp(4), dp(8), dp(4), dp(24))
        })
        col.addView(Button(this).apply {
            text = "Home"
            setOnClickListener { while (stack.size > 1) stack.removeLast(); refresh(preserveScroll = false) }
        })
        return scroll(col)
    }

    // ---- screens ----
    private fun build(screen: Screen): View = when (screen) {
        Screen.Home -> homeView()
        Screen.Onboarding -> onboardingView()
        is Screen.ActionDetail -> actionDetailView(screen.actionId)
        Screen.AllApps -> allAppsView()
        is Screen.LinkPicker -> linkPickerView(screen.pkg)
        Screen.OtherApps -> otherAppsView()
        Screen.ActionsAZ -> actionsAZView()
        Screen.Configure -> configureView()
        is Screen.SystemSection -> systemSectionView(screen.id)
        Screen.LockMessages -> lockMessagesView()
        Screen.Favorites -> favoritesView()
        Screen.FavoritePicker -> favoritePickerView()
        Screen.Breathing -> breathingView()
        is Screen.Stub -> stubView(screen.actionId)
        Screen.AccessLog -> accessLogView()
        Screen.VacationFavorites -> vacationFavoritesView()
        Screen.OtherAppsLock -> otherAppsLockView()
        Screen.AiReminder -> aiReminderView()
        Screen.Reset -> resetView()
    }

    // Home, in the paper-mockup style, and nothing else — laid out for
    // one-handed use: the big clock stays at the top, and the favorites,
    // divider, and "Use phone" button are anchored at the bottom, with
    // flexible empty space between them so every tappable row is in thumb
    // reach. Favorites are plain text rows: a favorited action gets a
    // right-edge arrow (it opens a menu), a favorited app gets no arrow
    // (it launches directly).
    private fun homeView(): View {
        // Home fade (Dec 30, 2026): on the Home-intent path the content
        // fades in as one piece instead of the rows cascading in — the
        // slide cascade on top of the task transition is what read as a
        // new activity popping up. Consumed here, so only that one build
        // fades; every other Home build animates as normal.
        val fadeIn = fadeHomeIn
        fadeHomeIn = false
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C_BG)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        // Two-tier clock: big hour over big minutes, date below, filling
        // the top of the screen. 12-hour, no AM/PM marker.
        val hour = TextView(this).apply {
            textSize = 72f; setTextColor(C_TEXT); gravity = Gravity.CENTER_HORIZONTAL
            text = SimpleDateFormat("hh", Locale.getDefault()).format(Date())
            setPadding(dp(24), dp(24), dp(24), 0)
        }
        hourView = hour
        root.addView(hour)
        val minutes = TextView(this).apply {
            textSize = 72f; setTextColor(C_TEXT); gravity = Gravity.CENTER_HORIZONTAL
            text = SimpleDateFormat("mm", Locale.getDefault()).format(Date())
            setPadding(dp(24), 0, dp(24), dp(4))
        }
        minuteView = minutes
        root.addView(minutes)
        val date = TextView(this).apply {
            textSize = 18f; setTextColor(C_TEXT); gravity = Gravity.CENTER_HORIZONTAL
            text = SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(Date())
            setPadding(dp(24), 0, dp(24), dp(8))
        }
        dateView = date
        root.addView(date)
        // Plane button: only when vacation mode is on in Settings. Outline
        // (dim) while the normal favorites are showing, full color while
        // the vacation favorites are showing. Tap swaps the two sets.
        if (store.vacationMode) {
            val plane = TextView(this).apply {
                text = "✈"; textSize = 32f; gravity = Gravity.CENTER_HORIZONTAL
                setTextColor(if (store.vacationActive) C_TEXT else C_DIM)
                setPadding(dp(24), dp(4), dp(24), dp(8))
                setOnClickListener {
                    if (store.vacationFavorites.isEmpty()) { toast("Choose vacation favorites in Configure Device first"); return@setOnClickListener }
                    store.vacationActive = !store.vacationActive; store.save(); refresh()
                }
            }
            root.addView(plane)
        }
        // Flexible empty space: pushes the favorites to the bottom.
        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        })
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(24))
        }
        // Which favorites show: the vacation set while vacation mode is
        // active, the normal set otherwise.
        val shownFavs = if (store.vacationActive) store.vacationFavorites.take(5) else store.favorites.take(5)
        for ((i, f) in shownFavs.withIndex()) {
            val r = plainRow(favLabel(f), f.type == "action") { openFav(f) }
            bottom.addView(r)
            if (!fadeIn) metroIn(r, i)
        }
        bottom.addView(divider())
        val usePhone = plainRow("Use phone", true) { show(Screen.ActionsAZ) }
        bottom.addView(usePhone)
        if (!fadeIn) metroIn(usePhone, shownFavs.size)
        root.addView(bottom)
        if (fadeIn) {
            root.alpha = 0f
            root.animate().alpha(1f).setDuration(250).start()
        }
        return root
    }

    private fun onboardingView(): View {
        val col = column()
        col.addView(TextView(this).apply { text = "AI Stipare"; textSize = 32f; setTextColor(C_TEXT); gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, dp(40), 0, dp(24)) })
        col.addView(TextView(this).apply { text = "Your home screen is a list of things to do, not apps."; textSize = 18f; setPadding(dp(4), dp(8), dp(4), dp(8)) })
        col.addView(TextView(this).apply { text = "Tap an action to see the apps linked to it."; textSize = 18f; setPadding(dp(4), dp(8), dp(4), dp(8)) })
        col.addView(TextView(this).apply { text = "Other apps sit behind a little friction, on purpose."; textSize = 18f; setPadding(dp(4), dp(8), dp(4), dp(8)) })
        col.addView(Button(this).apply {
            text = "Get started"
            setOnClickListener { store.onboardingDone = true; store.save(); stack.removeLast(); show(Screen.Home) }
        })
        return scroll(col)
    }

    private fun actionDetailView(actionId: String): View {
        val a = store.action(actionId) ?: return homeView()
        val col = column()
        col.addView(TextView(this).apply { text = a.title; textSize = 26f; setTextColor(C_TEXT); setPadding(dp(4), dp(8), dp(4), dp(16)) })
        if (a.apps.isEmpty()) {
            col.addView(TextView(this).apply { text = "No apps linked yet."; textSize = 16f; setTextColor(C_SUB); setPadding(dp(4), dp(8), dp(4), dp(8)) })
        } else {
            val dups = duplicateLabels(a.apps.mapNotNull { pkg -> loadApps().firstOrNull { it.pkg == pkg } })
            for (pkg in a.apps.toList()) {
                val label = appLabel(pkg)
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(4), dp(itemDp(6)), dp(4), dp(itemDp(6))) }
                val nameCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setPadding(0, dp(itemDp(8)), 0, dp(itemDp(8)))
                    setOnClickListener { launchApp(pkg) }
                }
                nameCol.addView(TextView(this).apply { text = label; textSize = itemSp(20f); setTextColor(C_TEXT) })
                if (label in dups) nameCol.addView(TextView(this).apply { text = pkg; textSize = itemSp(14f); setTextColor(C_SUB) })
                // No remove button here (Dec 30, 2026): unlinking from
                // the action detail is too easy to do by accident, so
                // it's just not a feature. Tapping the row launches the
                // app; unlinking happens only in the link picker.
                row.addView(nameCol)
                col.addView(row)
            }
        }
        col.addView(divider())
        col.addView(row("Add apps to this action", showArrow = true) { show(Screen.AllApps) })
        return bottomScroll(col)
    }

    private fun appListView(apps: List<AppInfo>, onTap: (AppInfo) -> Unit, showFav: Boolean = false, showArrow: Boolean = false): View {
        val lv = ListView(this)
        // Entrance runs once, for the rows visible on open; after the first
        // layout pass it stops, so scrolling never replays it.
        var entranceOpen = true
        lv.post { entranceOpen = false }
        // Long lists open low: the top offset is a non-selectable header
        // view, so it scrolls away with the rows and the top of the screen
        // gets used once you start scrolling. Must be added before
        // setAdapter, or ListView throws.
        if (longListByRows(apps.size)) {
            lv.addHeaderView(View(this).apply {
                layoutParams = android.widget.AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * LIST_TOP_OFFSET_FRACTION).toInt())
            }, null, false)
        }
        // Duplicate display names in THIS list get the package name
        // underneath (see duplicateLabels).
        val dups = duplicateLabels(apps)
        lv.adapter = object : BaseAdapter() {
            override fun getCount() = apps.size
            override fun getItem(p: Int) = apps[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
                val app = apps[p]
                val row = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(16), dp(itemDp(10)), dp(16), dp(itemDp(10))) }
                val nameCol = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setPadding(0, dp(itemDp(6)), 0, dp(itemDp(6)))
                }
                nameCol.addView(TextView(this@MainActivity).apply { text = app.label; textSize = itemSp(18f); setTextColor(C_TEXT) })
                if (app.label in dups) nameCol.addView(TextView(this@MainActivity).apply { text = app.pkg; textSize = itemSp(14f); setTextColor(C_SUB) })
                row.addView(nameCol)
                if (showArrow) row.addView(TextView(this@MainActivity).apply { text = "→"; textSize = itemSp(18f); setTextColor(C_TEXT); setPadding(0, dp(itemDp(6)), 0, dp(itemDp(6))) })
                if (showFav) {
                    val fav = store.favorites.any { it.type == "app" && it.ref == app.pkg }
                    row.addView(Button(this@MainActivity).apply {
                        text = if (fav) "★" else "☆"
                        setOnClickListener { toggleFav("app", app.pkg, app.label) }
                    })
                }
                row.setOnClickListener { onTap(app) }
                if (entranceOpen && p < 12) metroIn(row, p) else { row.alpha = 1f; row.translationX = 0f }
                return row
            }
        }
        return bottomList(lv, apps.size)
    }

    // Estimated content height for a ListView of rowCount rows, used to
    // decide up front whether it is a long list (starts low) or a short
    // one (sits at the bottom edge).
    private fun longListByRows(rowCount: Int): Boolean {
        val screenH = resources.displayMetrics.heightPixels
        val rowH = dp(itemDp(10)) * 2 + dp(itemDp(6)) * 2 + dp(itemDp(24))
        return rowCount * rowH > (screenH * LIST_LONG_FRACTION).toInt()
    }

    // One-handed ListView: short lists sit at the bottom edge; long lists
    // start at their first item, positioned lower on the screen, and scroll
    // up in normal order. Nothing auto-scrolls to the end. The top offset
    // for a long list is a header view on the ListView itself (added in
    // appListView before setAdapter), so it scrolls away with the content
    // and rows can travel to the top of the screen.
    private fun bottomList(lv: ListView, rowCount: Int): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(C_BG)
        }
        if (longListByRows(rowCount)) {
            root.addView(lv.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT) })
        } else {
            root.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f) })
            root.addView(lv.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) })
        }
        return root
    }

    private fun allAppsView(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(8), dp(8), dp(8)) }
        val title = TextView(this).apply { text = "All apps"; textSize = 24f; setTextColor(C_TEXT); setPadding(dp(16), dp(12), dp(16), dp(4)) }
        root.addView(title)
        val toggle = Button(this).apply { text = if (allAppsUnlinkedOnly) "Show: Not linked only" else "Show: All" }
        root.addView(toggle)
        val holder = FrameLayout(this).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f) }
        root.addView(holder)
        fun fill() {
            val apps = if (allAppsUnlinkedOnly) loadApps().filter { !linkedToAnything(it.pkg) } else loadApps()
            holder.removeAllViews()
            holder.addView(appListView(apps, onTap = { show(Screen.LinkPicker(it.pkg)) }, showFav = true, showArrow = true))
        }
        toggle.setOnClickListener {
            allAppsUnlinkedOnly = !allAppsUnlinkedOnly
            toggle.text = if (allAppsUnlinkedOnly) "Show: Not linked only" else "Show: All"
            fill()
        }
        fill()
        return root
    }

    // Linking is immediate now (Dec 29, 2026): tapping a checkbox links
    // or unlinks the app right away and saves. The old Save button only
    // committed on tap, so going back without finding it (buried at the
    // bottom of a 35-item list) silently threw the link away — Glenn
    // linked his budget app to Track budget and it never stuck.
    private fun linkPickerView(pkg: String): View {
        val col = column()
        col.addView(TextView(this).apply { text = "Link ${appLabel(pkg)}"; textSize = 24f; setTextColor(C_TEXT); setPadding(dp(4), dp(8), dp(4), dp(4)) })
        col.addView(TextView(this).apply { text = "Tap an action to link or unlink this app. Links save right away. Up to 3 actions per app, and an action can hold as many apps as you like. Configure Device and Send to other Apps can't be paired with other actions."; textSize = 14f; setTextColor(C_SUB); setPadding(dp(4), dp(4), dp(4), dp(12)) })
        val selected = store.actions.filter { it.apps.contains(pkg) }.map { it.id }.toMutableSet()
        val boxes = mutableMapOf<String, CheckBox>()
        // Once an exclusive action (Send to other Apps, Configure Device)
        // is selected, it is the only link — every other checkbox is
        // disabled so it can't be paired with anything (Dec 30, 2026).
        // Unchecking the exclusive re-enables them. There is no cap on
        // apps per action: an action can hold as many apps as it likes.
        // The app side still caps at 3 normal actions — that's enforced
        // in the listener below, not here.
        fun refreshBoxes() {
            val exclusiveSelected = selected.any { id -> store.action(id)?.let { store.isExclusive(it) } == true }
            for ((id, box) in boxes) {
                box.isEnabled = !exclusiveSelected || selected.contains(id)
            }
        }
        // Sorted A–Z like the normal actions list, except Send to other
        // Apps is pinned first (Dec 30, 2026): Glenn sends a lot of apps
        // there instead of uninstalling them, so it belongs at the top.
        // Fake actions are NOT listed at all (Dec 30, 2026): no app can
        // be tied to Scroll social media / Watch videos, so tapping them
        // can never launch anything. Excluded by id as well as kind,
        // same as the tap routing — a stale kind in the saved file must
        // not sneak one back in.
        val ordered = store.actions.filter { !store.isFake(it) }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title })
        val sendFirst = ordered.filter { it.kind == "send_to_apps" } + ordered.filter { it.kind != "send_to_apps" }
        for (a in sendFirst) {
            val cb = CheckBox(this).apply {
                text = a.title; isChecked = selected.contains(a.id); textSize = itemSp(18f); setTextColor(C_TEXT)
                setPadding(dp(4), dp(itemDp(10)), dp(4), dp(itemDp(10)))
            }
            cb.setOnCheckedChangeListener { _, checked ->
                if (checked) {
                    if (store.isExclusive(a)) {
                        // Exclusive: unlink from everything else first.
                        // Each uncheck fires its own listener, which
                        // removes the link and saves; then this one lands.
                        // No size cap: an exclusive action can hold as
                        // many apps as Glenn sends it (Dec 30, 2026).
                        for ((id, box) in boxes) {
                            if (id != a.id && box.isChecked) box.isChecked = false
                        }
                        selected.clear(); selected.add(a.id)
                        if (!a.apps.contains(pkg)) a.apps.add(pkg)
                        store.save(); toast("Linked to ${a.title}")
                    } else if (selected.any { id -> store.action(id)?.let { store.isExclusive(it) } == true }) {
                        cb.isChecked = false
                        toast("Configure Device and Send to other Apps can't be paired with other actions")
                    } else if (selected.size >= 3) {
                        // An app holds at most 3 normal actions (Glenn's
                        // rule, Dec 30, 2026): Amtrak can do Timers,
                        // Alarms and Public Transit, but a 4th gets
                        // blocked. Actions, the other way round, hold
                        // unlimited apps — there is no cap on that side.
                        cb.isChecked = false
                        toast("An app can link to at most 3 actions")
                    } else {
                        selected.add(a.id)
                        if (!a.apps.contains(pkg)) a.apps.add(pkg)
                        store.save(); toast("Linked to ${a.title}")
                    }
                } else {
                    // Unlink right away, so going back never loses it.
                    selected.remove(a.id)
                    a.apps.remove(pkg)
                    store.save()
                }
                refreshBoxes()
            }
            boxes[a.id] = cb
            col.addView(cb)
        }
        refreshBoxes()
        return bottomScroll(col)
    }

    // Blocking pop-ups (Dec 30, 2026): after the countdown, the Go /
    // Close button appears at a random position ANYWHERE on the screen
    // — random x AND y — not just a left/center/right slot. It is
    // always fully visible and tappable: the position is picked after
    // layout (so the screen and button sizes are known), inside the
    // safe area (the root sits inside the container, which the insets
    // already pad), below the text block so the message stays readable,
    // and clamped by the button's own measured size so it never runs
    // off an edge.
    private fun placeRandomButton(root: FrameLayout, topBlock: View, button: Button) {
        root.post {
            button.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val bw = button.measuredWidth
            val bh = button.measuredHeight
            val maxX = (root.width - bw).coerceAtLeast(0)
            val minY = topBlock.bottom + dp(16)
            val maxY = (root.height - bh).coerceAtLeast(minY)
            val x = if (maxX > 0) (0..maxX).random() else 0
            val y = if (maxY > minY) (minY..maxY).random() else minY
            button.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = x; topMargin = y }
            root.addView(button)
        }
    }

    // The Other Apps lock is a full screen now (Dec 30, 2026), not a
    // pop-up: it fills the whole screen like any other screen. The
    // text and the countdown sit close to the TOP of the screen, and
    // the Go button appears at a random position anywhere on the
    // screen once the countdown ends. Back takes you all the way home;
    // system back pops this screen like any other, back to where you
    // came from.
    private fun otherAppsLockView(): View {
        // The message comes from Glenn's own list when he has set one
        // (Dec 30, 2026) — one picked at random each time the lock
        // appears. Empty list = the built-in quotes, as before.
        val quote = if (store.lockMessages.isNotEmpty()) store.lockMessages.random() else quotes.random()
        val root = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(C_BG)
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        top.addView(TextView(this).apply { text = "Other Apps is locked."; textSize = 20f; setTextColor(C_TEXT); setPadding(dp(4), dp(8), dp(4), dp(4)) })
        top.addView(TextView(this).apply { text = "\"$quote\""; textSize = 16f; setTextColor(C_SUB); setPadding(dp(4), dp(8), dp(4), dp(16)) })
        // Countdown first: just the number, no button yet. The Go
        // button's position is randomized up front, before you can
        // continue, and the button only appears once the countdown ends.
        // The wait is Glenn's setting (Dec 30, 2026): 3–30 seconds,
        // default 3 — the same setting the AI reminder uses.
        val count = TextView(this).apply { text = "${store.waitSeconds}"; textSize = 32f; setTextColor(C_TEXT); gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, dp(8), 0, dp(8)) }
        top.addView(count)
        // Back is always there, and it takes you all the way home.
        val back = Button(this).apply { text = "Back" }
        top.addView(back)
        root.addView(top)
        val go = Button(this).apply { text = "Go" }
        var left = store.waitSeconds
        val countdown = object : Runnable {
            override fun run() {
                left--
                if (left <= 0) {
                    count.visibility = View.GONE
                    placeRandomButton(root, top, go)
                } else { count.text = "$left"; handler.postDelayed(this, 1000) }
            }
        }
        // Stop the countdown if the user leaves the screen early, or it
        // would keep posting after the view is gone.
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) { handler.removeCallbacks(countdown) }
        })
        handler.postDelayed(countdown, 1000)
        go.setOnClickListener { handler.removeCallbacks(countdown); show(Screen.OtherApps) }
        back.setOnClickListener { handler.removeCallbacks(countdown); while (stack.size > 1) stack.removeLast(); refresh(preserveScroll = false) }
        return root
    }

    // The AI reminder (Dec 30, 2026): every 3 days, when the app is
    // opened, a full screen reminds Glenn this launcher is AI generated
    // and he has his own version to finish. Same pattern as the Other Apps
    // lock: a few-second countdown with no button, then the Close button
    // appears in a random spot. There is no way out except Close once it
    // appears: system back does nothing on this screen (see handleBack).
    // The shown-time is stamped before the screen opens, so it counts as
    // shown even if the app is killed mid-countdown.
    private fun maybeShowAiReminder() {
        if (!store.onboardingDone) return
        val now = System.currentTimeMillis()
        if (now - store.lastAiReminderMs < 3L * 24 * 60 * 60 * 1000) return
        store.lastAiReminderMs = now; store.save()
        show(Screen.AiReminder)
    }

    private fun aiReminderView(): View {
        val root = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(C_BG)
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        top.addView(TextView(this).apply { text = "This app is AI generated."; textSize = 20f; setTextColor(C_TEXT); setPadding(dp(4), dp(8), dp(4), dp(4)) })
        top.addView(TextView(this).apply {
            text = "You have your own version you're working on — finish that version. Don't keep using this one instead of building yours."
            textSize = 16f; setTextColor(C_TEXT); setPadding(dp(4), dp(8), dp(4), dp(16))
        })
        // The wait is Glenn's setting (Dec 30, 2026): 3–30 seconds,
        // default 3 — the same setting the Other Apps lock uses. The
        // reminder text itself is fixed: Glenn said he will not change
        // it, so there is no editor for it.
        val count = TextView(this).apply { text = "${store.waitSeconds}"; textSize = 32f; setTextColor(C_TEXT); gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, dp(8), 0, dp(8)) }
        top.addView(count)
        root.addView(top)
        val close = Button(this).apply { text = "Close" }
        var left = store.waitSeconds
        val countdown = object : Runnable {
            override fun run() {
                left--
                if (left <= 0) {
                    count.visibility = View.GONE
                    placeRandomButton(root, top, close)
                } else { count.text = "$left"; handler.postDelayed(this, 1000) }
            }
        }
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) { handler.removeCallbacks(countdown) }
        })
        handler.postDelayed(countdown, 1000)
        close.setOnClickListener { handler.removeCallbacks(countdown); if (stack.size > 1) { stack.removeLast(); refresh() } }
        return root
    }

    private fun otherAppsView(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(8), dp(8), dp(8)) }
        root.addView(TextView(this).apply { text = "Other Apps"; textSize = 24f; setTextColor(C_TEXT); setPadding(dp(16), dp(12), dp(16), dp(4)) })
        root.addView(TextView(this).apply { text = "Apps with no assigned action, in random order."; textSize = 14f; setTextColor(C_SUB); setPadding(dp(16), dp(0), dp(16), dp(8)) })
        val holder = FrameLayout(this).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f) }
        root.addView(holder)
        val apps = loadApps().filter { inOtherApps(it.pkg) }.shuffled()
        holder.addView(appListView(apps, onTap = { app ->
            store.logAccess("Opened ${app.label} from Other Apps")
            launchApp(app.pkg)
        }))
        return root
    }

    // The actions list: every defined action, A–Z. Other Apps never
    // sorts into the A–Z list, whatever it would alphabetize as
    // (Dec 30, 2026) — by default it sits at a random spot in the
    // list instead (Dec 31, 2026), a different spot each time the
    // list is built, so it is never the same tap twice. Turned off
    // in Configure Device, it is pinned last, as before. Tapping an
    // action behaves as usual; Other Apps goes through the lock popup.
    private fun actionsAZView(): View {
        val col = column()
        col.addView(TextView(this).apply { text = "Actions"; textSize = 26f; setTextColor(C_TEXT); setPadding(dp(4), dp(8), dp(4), dp(16)) })
        val entries = mutableListOf<Triple<String, Boolean, () -> Unit>>()
        for (a in store.actions) {
            if (a.kind == "fake" && store.hideFakeActions) continue
            // Arrow rule: a row gets an arrow when tapping it opens a menu
            // or another screen. A normal action opens its linked-apps menu
            // only with 2+ linked apps; 0 apps shows the no-apps message and
            // 1 app launches directly, so neither gets an arrow. The system
            // screens and the share sheet get arrows. A fake action opens
            // the unavailable screen, not a menu — no arrow.
            val arrow = when (a.kind) {
                "normal" -> a.apps.size >= 2
                "launch_settings", "configure_device", "send_to_apps" -> true
                else -> false
            }
            entries.add(Triple(a.title, arrow) { onActionTap(a) })
        }
        entries.sortWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.first })
        // (No separate "Settings" row anymore, Dec 30, 2026: the
        // launcher settings live in Configure Device, which is already
        // in the list above as its own action.)
        val otherApps = plainRow("Other Apps", true) { show(Screen.OtherAppsLock) }
        if (store.randomizeOtherApps) {
            val rows = entries.map { (title, arrow, onClick) -> plainRow(title, arrow, onClick) }.toMutableList()
            rows.add((0..rows.size).random(), otherApps)
            for (r in rows) col.addView(r)
        } else {
            for ((title, arrow, onClick) in entries) col.addView(plainRow(title, arrow, onClick))
            col.addView(otherApps)
        }
        return bottomScroll(col)
    }

    // Lock messages (Dec 30, 2026): Glenn's own list of messages for
    // the Other Apps lock to pick from, one at random each time. Tap a
    // message to edit it, ✕ to remove it, "Add a message" to add one.
    // Empty list = the built-in quotes are used instead. Saved at once,
    // like everything else.
    private fun lockMessagesView(): View {
        val col = column()
        col.addView(TextView(this).apply { text = "Lock messages"; textSize = 26f; setTextColor(C_TEXT); setPadding(dp(4), dp(8), dp(4), dp(4)) })
        col.addView(TextView(this).apply { text = "The Other Apps lock shows one of these at random each time it appears. Tap one to edit it. Empty list? The built-in quotes are used instead."; textSize = 14f; setTextColor(C_SUB); setPadding(dp(4), dp(4), dp(4), dp(16)) })
        if (store.lockMessages.isEmpty()) {
            col.addView(TextView(this).apply { text = "No custom messages yet — using the built-in quotes."; textSize = 16f; setTextColor(C_SUB); setPadding(dp(4), dp(8), dp(4), dp(8)) })
        } else {
            for ((i, msg) in store.lockMessages.withIndex()) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(4), dp(itemDp(6)), dp(4), dp(itemDp(6))) }
                val nameCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setPadding(0, dp(itemDp(8)), 0, dp(itemDp(8)))
                    setOnClickListener {
                        showLockMessageDialog(msg) { edited ->
                            store.lockMessages[i] = edited; store.save(); refresh()
                        }
                    }
                }
                nameCol.addView(TextView(this).apply { text = msg; textSize = itemSp(18f); setTextColor(C_TEXT) })
                val rm = Button(this).apply {
                    text = "✕"
                    setOnClickListener { store.lockMessages.removeAt(i); store.save(); refresh() }
                }
                row.addView(nameCol)
                row.addView(rm)
                col.addView(row)
            }
        }
        col.addView(divider())
        col.addView(row("Add a message", showArrow = true) {
            showLockMessageDialog(null) { text -> store.lockMessages.add(text); store.save(); refresh() }
        })
        return bottomScroll(col)
    }

    // Add / edit dialog for one lock message. Blank input is refused —
    // a blank message would show as an empty lock screen.
    private fun showLockMessageDialog(existing: String?, onDone: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(existing ?: "")
            setTextColor(C_TEXT)
            hint = "Lock message"
            setHintTextColor(C_DIM)
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add a lock message" else "Edit lock message")
            .setView(wrap)
            .setPositiveButton("Save") { _, _ ->
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) onDone(text) else toast("Message can't be empty")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // Wait picker (Dec 30, 2026): how long the countdown runs before
    // the Go / Close button appears, in the Other Apps lock AND the AI
    // reminder — one setting for both. The options are the whole range
    // (3–30 seconds), so the picker enforces the range by construction;
    // Store.parse() also clamps any saved value to 3–30.
    private fun showWaitPicker() {
        val options = listOf(3, 5, 10, 15, 20, 30)
        AlertDialog.Builder(this)
            .setTitle("Wait before Go / Close")
            .setItems(options.map { "$it seconds" }.toTypedArray()) { _, which ->
                store.waitSeconds = options[which]; store.save(); toast("Wait is ${options[which]} seconds"); refresh()
            }
            .show()
    }

    // Reset (Dec 30, 2026): a Reset screen reached from Configure Device, with a
    // full reset plus one granular reset per thing. Every option asks
    // for confirmation first — these are destructive. Each granular
    // reset clears ONLY its own thing: "Reset linked apps" leaves
    // favorites, vacation mode, settings and the access log exactly as
    // they are, even if a favorited app is now unlinked. After a reset
    // the screen rebuilds and a toast says what was reset.
    private fun resetView(): View {
        val col = column()
        col.addView(TextView(this).apply { text = "Reset"; textSize = 26f; setTextColor(C_TEXT); setPadding(dp(4), dp(8), dp(4), dp(16)) })
        col.addView(TextView(this).apply { text = "Each option asks first. A reset only clears what it names — nothing else."; textSize = 14f; setTextColor(C_SUB); setPadding(dp(4), dp(4), dp(4), dp(16)) })
        fun option(title: String, sub: String, confirmTitle: String, confirmMsg: String, confirmButton: String, doneMsg: String, run: () -> Unit) {
            col.addView(row(title, sub, showArrow = true) {
                AlertDialog.Builder(this)
                    .setTitle(confirmTitle)
                    .setMessage(confirmMsg)
                    .setPositiveButton(confirmButton) { _, _ -> run(); store.save(); refresh(); toast(doneMsg) }
                    .setNegativeButton("Cancel", null)
                    .show()
            })
        }
        option("Reset everything", "Clears all data and restores fresh-install state",
            "Reset everything?",
            "This clears everything: all links, favorites, vacation mode and vacation favorites, settings, the access log and the AI reminder. The app goes back to how it was on a fresh install, with the five default favorites.",
            "Reset", "Everything reset — fresh install state") {
            store.resetAll()
            // Fresh-install state includes the five mockup favorites
            // (onCreate applies them on a fresh install; do the same
            // here so Home looks right immediately, not only after a
            // restart). favoritesSet stays false, as on a fresh install.
            store.favorites.addAll(defaultFavorites())
        }
        option("Reset linked apps", "Unlinks all apps. Favorites and vacation mode stay.",
            "Reset linked apps?",
            "This unlinks every app from every action. Favorites, vacation mode and vacation favorites, settings and the access log stay exactly as they are — even if a favorited app is now unlinked.",
            "Reset", "All apps unlinked") { store.resetLinks() }
        option("Reset favorites", "Clears your favorites. Links and settings stay.",
            "Reset favorites?",
            "This clears your favorites. Links, vacation mode, settings and the access log stay exactly as they are.",
            "Reset", "Favorites cleared") { store.resetFavorites() }
        option("Reset vacation mode", "Turns off vacation mode and clears vacation favorites.",
            "Reset vacation mode?",
            "This turns vacation mode off and clears the vacation favorites. Normal favorites, links and settings stay exactly as they are.",
            "Reset", "Vacation mode reset") { store.resetVacation() }
        option("Reset settings", "Item size, hide fake actions and Other Apps position back to defaults.",
            "Reset settings?",
            "This puts the list item size back to Medium, turns Hide fake actions off, and turns Other Apps position randomization back on. Links, favorites, vacation mode and the access log stay exactly as they are.",
            "Reset", "Settings reset to defaults") { store.resetSettings() }
        option("Clear access log", "Clears the Other Apps access log.",
            "Clear access log?",
            "This clears every entry in the access log. Nothing else changes.",
            "Clear", "Access log cleared") { store.clearAccessLog() }
        return bottomScroll(col)
    }

    // The access log: every app opened from Other Apps, timestamped, for
    // later. Newest first. The stub screen promises this logging, so it
    // lives here where it can actually be read.
    private fun accessLogView(): View {
        val col = column()
        col.addView(TextView(this).apply { text = "Access log"; textSize = 26f; setTextColor(C_TEXT); setPadding(dp(4), dp(8), dp(4), dp(16)) })
        if (store.accessLog.isEmpty()) {
            col.addView(TextView(this).apply { text = "Nothing logged yet."; textSize = 16f; setTextColor(C_SUB); setPadding(dp(4), dp(8), dp(4), dp(8)) })
        } else {
            for (entry in store.accessLog.asReversed()) {
                col.addView(TextView(this).apply { text = entry; textSize = 16f; setTextColor(C_TEXT); setPadding(dp(4), dp(8), dp(4), dp(8)) })
            }
        }
        return bottomScroll(col)
    }

    private fun showItemSizePicker() {
        val labels = arrayOf("Small", "Medium", "Large")
        val values = arrayOf("small", "medium", "large")
        AlertDialog.Builder(this)
            .setTitle("List item size")
            .setItems(labels) { _, which -> store.itemSize = values[which]; store.save(); refresh() }
            .show()
    }

    // ---- system settings controls (Dec 30, 2026) ----
    // Direct controls (Wi-Fi, Bluetooth, brightness, auto-rotate, media
    // volume, Do Not Disturb, flashlight, screen timeout) live in
    // their own section menus — Connectivity, Display, Sound, Device —
    // listed under a "System settings" group in Configure Device
    // (Dec 31, 2026). Shizuku controls (mobile data, airplane mode,
    // dark mode, hotspot) are mixed into the SAME sections — no
    // separate "Via Shizuku" section — and only appear once Glenn opts
    // in via Configure Device → "Control system settings" AND Shizuku
    // is running.
    // Every control reads the real system state when the menu opens and
    // rebuilds after a change. A missing permission or access routes to
    // the grant screen (or explains) — never a crash, never silence.

    // A labeled slider. onChange writes the value and returns the
    // effective value, so the label always shows the truth (a clamped
    // or refused write shows the old value, not the dragged one).
    // onStart runs when the user first touches the slider — the place
    // to route to a grant screen before any write is attempted.
    private fun sliderRow(title: String, value: Int, max: Int, label: (Int) -> String, onStart: (() -> Unit)? = null, onChange: (Int) -> Int): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(4), dp(itemDp(8)), dp(4), dp(itemDp(8))) }
        val labelView = TextView(this).apply { text = "$title — ${label(value)}"; textSize = itemSp(18f); setTextColor(C_TEXT) }
        col.addView(labelView)
        val bar = SeekBar(this).apply { this.max = max; progress = value }
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, v: Int, fromUser: Boolean) {
                if (!fromUser) return
                val effective = onChange(v)
                labelView.text = "$title — ${label(effective)}"
                // If the write was refused or clamped, snap the thumb
                // back to the real value instead of leaving it where
                // the user dragged it.
                if (sb != null && effective != v) sb.progress = effective
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { onStart?.invoke() }
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        col.addView(bar)
        return col
    }

    // Routes to the "modify system settings" grant screen (brightness,
    // auto-rotate, screen timeout). onResume rebuilds the Configure
    // menu when Glenn comes back, so the control shows the real state.
    private fun openWriteSettingsGrant() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")))
        } catch (_: Exception) { toast("Could not open the permission screen") }
    }

    @Suppress("DEPRECATION")
    private fun wifiRow(): View {
        val wm = try { getSystemService(Context.WIFI_SERVICE) as WifiManager } catch (_: Exception) { null }
        val enabled = try { wm?.isWifiEnabled } catch (_: SecurityException) { null } ?: false
        return checkRow("Wi-Fi", enabled) { want ->
            if (wm == null) { toast("Wi-Fi is not available on this device"); refresh(); return@checkRow }
            try {
                if (!wm.setWifiEnabled(want)) wifiFallback()
            } catch (_: SecurityException) { wifiFallback() }
            refresh()
        }
    }
    // Android 10+ regular apps generally cannot toggle Wi-Fi directly —
    // setWifiEnabled returns false or throws. The Wi-Fi panel is the
    // honest fallback, not a silent no-op.
    private fun wifiFallback() {
        toast("Android won't let an app switch Wi-Fi directly — use the panel")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startActivity(Intent(Settings.Panel.ACTION_WIFI))
            else startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
        } catch (_: Exception) { toast("Could not open Wi-Fi settings") }
    }

    @Suppress("DEPRECATION")
    private fun bluetoothRow(): View? {
        val adapter = try { (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter } catch (_: Exception) { null }
        if (adapter == null) return null // no Bluetooth hardware — hide the row
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        val enabled = try { adapter.isEnabled } catch (_: SecurityException) { false }
        return checkRow("Bluetooth", enabled) { want ->
            if (!granted) {
                // Ask for BLUETOOTH_CONNECT first; the permission-result
                // callback applies this same toggle if Glenn grants it.
                pendingPermissionAction = { applyBluetooth(adapter, want) }
                pendingPermissionCode = REQ_BLUETOOTH_CONNECT
                requestPermissions(arrayOf(android.Manifest.permission.BLUETOOTH_CONNECT), REQ_BLUETOOTH_CONNECT)
                return@checkRow
            }
            applyBluetooth(adapter, want)
        }
    }
    @Suppress("DEPRECATION")
    private fun applyBluetooth(adapter: BluetoothAdapter, want: Boolean) {
        try {
            val ok = if (want) adapter.enable() else adapter.disable()
            if (!ok) bluetoothFallback(want)
        } catch (_: SecurityException) { bluetoothFallback(want) }
        refresh()
    }
    // Android 13+ may refuse a direct Bluetooth switch. Enabling goes
    // to the system enable dialog; disabling goes to Bluetooth settings.
    private fun bluetoothFallback(want: Boolean) {
        if (want) {
            try { startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) } catch (_: Exception) { toast("Could not open Bluetooth settings") }
        } else {
            toast("Android won't let an app switch Bluetooth off directly — use system settings")
            try { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) } catch (_: Exception) { }
        }
    }

    private fun brightnessRow(): View {
        val resolver = contentResolver
        val current = try { Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 128) } catch (_: Exception) { 128 }
        return sliderRow("Brightness", current, 255, { v -> "${v * 100 / 255}%" },
            onStart = {
                if (!Settings.System.canWrite(this)) {
                    toast("Stipare needs the \"modify system settings\" permission — enable it, then drag again")
                    openWriteSettingsGrant()
                }
            },
            onChange = { v ->
                if (!Settings.System.canWrite(this)) return@sliderRow current
                val value = v.coerceIn(10, 255) // never 0 — a black screen you can't see to fix
                try { Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, value) } catch (_: SecurityException) { return@sliderRow current }
                value
            })
    }

    private fun autoRotateRow(): View {
        val resolver = contentResolver
        val on = try { Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 1) } catch (_: Exception) { 1 } == 1
        return checkRow("Auto-rotate", on) { want ->
            if (!Settings.System.canWrite(this)) {
                toast("Stipare needs the \"modify system settings\" permission — enable it, then try again")
                openWriteSettingsGrant()
                refresh()
                return@checkRow
            }
            try { Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, if (want) 1 else 0) } catch (_: SecurityException) { toast("Could not change auto-rotate") }
            refresh()
        }
    }

    private fun volumeRow(): View {
        val am = try { getSystemService(Context.AUDIO_SERVICE) as AudioManager } catch (_: Exception) { null }
            ?: return TextView(this).apply { text = "Media volume unavailable"; textSize = itemSp(16f); setTextColor(C_SUB) }
        val max = try { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) } catch (_: Exception) { 15 }
        val current = try { am.getStreamVolume(AudioManager.STREAM_MUSIC) } catch (_: Exception) { 0 }
        return sliderRow("Media volume", current, max, { v -> "$v / $max" }, onChange = { v ->
            try { am.setStreamVolume(AudioManager.STREAM_MUSIC, v, AudioManager.FLAG_SHOW_UI) } catch (_: SecurityException) { return@sliderRow current }
            v
        })
    }

    private fun dndRow(): View {
        val nm = try { getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager } catch (_: Exception) { null }
            ?: return TextView(this).apply { text = "Do Not Disturb unavailable"; textSize = itemSp(16f); setTextColor(C_SUB) }
        val on = try { nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL } catch (_: Exception) { false }
        return checkRow("Do Not Disturb", on) { want ->
            if (!nm.isNotificationPolicyAccessGranted) {
                toast("Stipare needs Do Not Disturb access — enable it, then try again")
                try { startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) } catch (_: Exception) { toast("Could not open the permission screen") }
                refresh()
                return@checkRow
            }
            try {
                nm.setInterruptionFilter(if (want) NotificationManager.INTERRUPTION_FILTER_NONE else NotificationManager.INTERRUPTION_FILTER_ALL)
            } catch (_: SecurityException) { toast("Could not change Do Not Disturb") }
            refresh()
        }
    }

    private fun flashlightRow(): View {
        return checkRow("Flashlight", torchOn) { want ->
            if (checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                // Ask for CAMERA first; the permission-result callback
                // applies this same toggle if Glenn grants it.
                pendingPermissionAction = { applyFlashlight(want) }
                pendingPermissionCode = REQ_CAMERA
                requestPermissions(arrayOf(android.Manifest.permission.CAMERA), REQ_CAMERA)
                return@checkRow
            }
            applyFlashlight(want)
        }
    }
    private fun applyFlashlight(want: Boolean) {
        val cm = try { getSystemService(Context.CAMERA_SERVICE) as CameraManager } catch (_: Exception) { null }
        if (cm == null) { toast("Flashlight is not available on this device"); refresh(); return }
        try {
            val id = cm.cameraIdList.firstOrNull { id ->
                try { cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } catch (_: Exception) { false }
            }
            if (id == null) { toast("No flashlight on this device"); refresh(); return }
            cm.setTorchMode(id, want)
            torchOn = want
        } catch (_: Exception) { toast("Could not switch the flashlight") }
        refresh()
    }

    private fun screenTimeoutRow(): View {
        val resolver = contentResolver
        val options = listOf(
            "15 seconds" to 15_000, "30 seconds" to 30_000, "1 minute" to 60_000,
            "2 minutes" to 120_000, "5 minutes" to 300_000, "10 minutes" to 600_000,
            "Never" to Int.MAX_VALUE
        )
        val current = try { Settings.System.getInt(resolver, Settings.System.SCREEN_OFF_TIMEOUT, 30_000) } catch (_: Exception) { 30_000 }
        val label = when {
            current > 600_000 -> "Never" // covers Int.MAX_VALUE and any system clamp above 10 min
            options.any { it.second == current } -> options.first { it.second == current }.first
            else -> "${current / 1000} seconds"
        }
        return row("Screen timeout", label, showArrow = true) {
            if (!Settings.System.canWrite(this)) {
                toast("Stipare needs the \"modify system settings\" permission — enable it, then try again")
                openWriteSettingsGrant()
                refresh()
                return@row
            }
            AlertDialog.Builder(this)
                .setTitle("Screen timeout")
                .setItems(options.map { it.first }.toTypedArray()) { _, which ->
                    try { Settings.System.putInt(resolver, Settings.System.SCREEN_OFF_TIMEOUT, options[which].second) } catch (_: SecurityException) { toast("Could not change the screen timeout") }
                    refresh()
                }
                .show()
        }
    }

    // ---- Shizuku controls (Dec 30, 2026) ----
    // The four Shizuku-powered controls. They only appear in Configure
    // Device when Glenn has opted in (store.shizukuAllowed) AND the
    // Shizuku binder is alive. They write through Settings.Global /
    // Settings.Secure / TetheringManager, which need WRITE_SECURE_
    // SETTINGS / TETHER_PRIVILEGED — granted at the shell level by pm
    // grant when Glenn allows Shizuku.

    // Binder liveness, guarded: pingBinder is the safe check, and the
    // try/catch covers the IllegalStateException the README warns about.
    // This is the ONLY detection Stipare uses now (Dec 31, 2026): the
    // Shizuku API's v3 provider path is package-name agnostic — the
    // manager (Shizuku or a fork like Sheevery) delivers the binder to
    // this app's provider, and the provider accepts it without checking
    // the sender's package. So there is no package-name check anywhere:
    // the old getPackageInfo("moe.shizuku.privileged.api") gate said
    // "not installed" for Sheevery and blocked the allow flow entirely.
    private fun isShizukuRunning(): Boolean {
        return try { Shizuku.pingBinder() } catch (_: Exception) { false }
    }
    private fun shizukuControlsVisible(): Boolean = store.shizukuAllowed && isShizukuRunning()
    private fun shizukuStateText(): String {
        if (store.shizukuAllowed) return "On"
        return "Off"
    }

    // Runs a shell command through the Shizuku binder (as shell) and
    // returns its exit code, or -1 if the binder or the command failed.
    // Must be called OFF the UI thread — waitFor() blocks until the
    // command exits. Uses the public IShizukuService AIDL: the Shizuku
    // class's own newProcess is private in API 13.1.5.
    private fun runShellCommand(cmd: Array<String>): Int {
        return try {
            val binder = Shizuku.getBinder() ?: return -1
            val service = IShizukuService.Stub.asInterface(binder)
            val proc = service.newProcess(cmd, null, null)
            proc.waitFor()
        } catch (_: RemoteException) { -1 } catch (_: Exception) { -1 }
    }

    // Grants the system-level permissions the Shizuku controls need, by
    // running pm grant as shell through the Shizuku binder. WRITE_SECURE_
    // SETTINGS is the one the Settings writes need — it has the
    // development flag, so pm grant can give it. TETHER_PRIVILEGED is
    // attempted for the hotspot, but it has NO development flag, so pm
    // grant may refuse it; the hotspot toggle then fails gracefully.
    // Returns true only if WRITE_SECURE_SETTINGS is held.
    private fun grantShizukuPermissions(): Boolean {
        val hasWriteSecure = checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED
        val writeSecure = if (hasWriteSecure) true
            else runShellCommand(arrayOf("pm", "grant", packageName, "android.permission.WRITE_SECURE_SETTINGS")) == 0
        // Best effort for the hotspot — a failure here does not block
        // the other three controls.
        runShellCommand(arrayOf("pm", "grant", packageName, "android.permission.TETHER_PRIVILEGED"))
        return writeSecure
    }

    // The "Control system settings" row in Configure Device: tap to opt in (or,
    // when already on, to opt out). Opt-in runs the Shizuku allow flow;
    // the permission-result listener finishes it (pm grant + persist).
    private fun onControlSystemSettingsRow() {
        if (store.shizukuAllowed) {
            // Already on — offer to turn it off. This hides the
            // controls; it does not revoke anything in the Shizuku app.
            AlertDialog.Builder(this)
                .setTitle("Control system settings")
                .setMessage("System settings controls are on. Turn them off? The mobile data, airplane mode, dark mode and hotspot controls will be hidden from Configure Device.")
                .setPositiveButton("Turn off") { _, _ -> store.shizukuAllowed = false; store.save(); toast("System settings controls off"); refresh() }
                .setNegativeButton("Keep on", null)
                .show()
            return
        }
        if (!isShizukuRunning()) {
            // No compatible service is bound right now. Stipare no longer
            // checks for one package name — Shizuku and its forks (e.g.
            // Sheevery) all speak the same API — it just needs a service
            // actually running before it can ask for permission.
            toast("Shizuku is not running — start Shizuku or Sheevery, then tap again")
            return
        }
        try {
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                // Already allowed in Shizuku — just do the pm grants.
                Thread {
                    val granted = grantShizukuPermissions()
                    runOnUiThread {
                        if (granted) { store.shizukuAllowed = true; store.save(); registerTetheringCallback(); toast("System settings controls on") }
                        else toast("Could not grant the system settings permission — make sure Shizuku is running and try again")
                        refresh()
                    }
                }.start()
            } else if (Shizuku.shouldShowRequestPermissionRationale()) {
                toast("Shizuku permission was denied — allow Stipare in the Shizuku app, then tap again")
            } else {
                Shizuku.requestPermission(REQ_SHIZUKU)
            }
        } catch (_: Exception) {
            toast("Could not reach Shizuku — make sure it is running and try again")
        }
    }

    // Mobile data (Shizuku). "mobile_data" is a hidden Settings.Global
    // key, so it is used as a literal. Samsung may keep per-subscription
    // state that this global key does not move — Glenn's S24 is the test.
    private fun mobileDataRow(): View {
        val resolver = contentResolver
        val on = try { Settings.Global.getInt(resolver, "mobile_data", 1) } catch (_: Exception) { 1 } == 1
        return checkRow("Mobile data", on) { want ->
            try {
                Settings.Global.putInt(resolver, "mobile_data", if (want) 1 else 0)
            } catch (_: SecurityException) { toast("Could not change mobile data — the system settings permission may have been revoked") }
            refresh()
        }
    }

    // Airplane mode (Shizuku). Writing the setting alone does not flip
    // the radios — the system also needs the AIRPLANE_MODE broadcast,
    // which a regular app cannot send, so it runs as shell through
    // Shizuku (fire-and-forget; the setting write already happened).
    private fun airplaneModeRow(): View {
        val resolver = contentResolver
        val on = try { Settings.Global.getInt(resolver, Settings.Global.AIRPLANE_MODE_ON, 0) } catch (_: Exception) { 0 } == 1
        return checkRow("Airplane mode", on) { want ->
            try {
                Settings.Global.putInt(resolver, Settings.Global.AIRPLANE_MODE_ON, if (want) 1 else 0)
                Thread {
                    runShellCommand(arrayOf("am", "broadcast", "-a", "android.intent.action.AIRPLANE_MODE", "--ez", "state", if (want) "true" else "false"))
                }.start()
            } catch (_: SecurityException) { toast("Could not change airplane mode — the system settings permission may have been revoked") }
            refresh()
        }
    }

    // System dark mode (Shizuku). ui_night_mode: 1 = light, 2 = dark.
    // Samsung behavior still needs Glenn's S24 test.
    private fun darkModeRow(): View {
        val resolver = contentResolver
        val on = try { Settings.Secure.getInt(resolver, "ui_night_mode", 1) } catch (_: Exception) { 1 } == 2
        return checkRow("Dark mode", on) { want ->
            try {
                Settings.Secure.putInt(resolver, "ui_night_mode", if (want) 2 else 1)
            } catch (_: SecurityException) { toast("Could not change dark mode — the system settings permission may have been revoked") }
            refresh()
        }
    }

    // Hotspot (Shizuku). Uses the public TetheringManager API
    // (TetheringRequest + start/stop callbacks). It needs TETHER_
    // PRIVILEGED, which pm grant may refuse (no development flag) — if
    // so, startTethering throws SecurityException and the toggle says
    // so instead of silently doing nothing. State comes from the
    // TetheringEventCallback (hotspotOn field); a UserService running
    // as shell is the follow-up if the grant does not take.
    private fun hotspotRow(): View {
        val tm = tetheringManager ?: try { getSystemService(TetheringManager::class.java) } catch (_: Exception) { null }
        return checkRow("Hotspot", hotspotOn) { want ->
            if (tm == null) { toast("Hotspot is not available on this device"); refresh(); return@checkRow }
            val request = TetheringManager.TetheringRequest.Builder(TetheringManager.TETHERING_WIFI).build()
            try {
                if (want) {
                    tm.startTethering(request, mainExecutor, object : TetheringManager.StartTetheringCallback {
                        override fun onTetheringStarted() { hotspotOn = true; refresh() }
                        override fun onTetheringFailed(error: Int) { toast("Could not start the hotspot (error $error)"); refresh() }
                    })
                } else {
                    tm.stopTethering(request, mainExecutor, object : TetheringManager.StopTetheringCallback {
                        override fun onStopTetheringSucceeded() { hotspotOn = false; refresh() }
                        override fun onStopTetheringFailed(error: Int) { toast("Could not stop the hotspot (error $error)"); refresh() }
                    })
                }
            } catch (_: SecurityException) {
                toast("Could not change the hotspot — the hotspot permission could not be granted")
                refresh()
            } catch (_: Exception) { toast("Could not change the hotspot"); refresh() }
        }
    }

    // Configure Device: the one settings menu (Dec 30, 2026). The
    // separate launcher Settings page is gone — its rows are spread
    // inline here instead, under "Launcher" — and the system settings
    // controls live one tap behind "System settings", so this menu
    // stays less cluttered. The apps linked to Configure Device are
    // still listed right here on the page, no link to another page.
    private fun configureView(): View {
        val col = column()
        col.addView(TextView(this).apply { text = "Configure Device"; textSize = 26f; setTextColor(C_TEXT); setPadding(dp(4), dp(8), dp(4), dp(16)) })
        // System settings (Dec 31, 2026): each section is its own menu
        // (subpage) — Connectivity, Display, Sound, Device — listed
        // here under a "System settings" group, with the Shizuku
        // opt-in and the row that opens the default Android Settings
        // app. The old single "System settings" submenu (one page
        // with all four sections) is gone.
        col.addView(header("System settings"))
        // Control system settings (Dec 30, 2026): the Shizuku opt-in.
        // Tapping runs the Shizuku allow flow; the sub shows the state
        // (Off / On). The Shizuku-powered controls only appear while
        // this is on AND a compatible service (Shizuku or a fork like
        // Sheevery) is running.
        col.addView(row("Control system settings", shizukuStateText(), showArrow = true) { onControlSystemSettingsRow() })
        col.addView(row("Launch System Settings", showArrow = true) { startActivity(Intent(Settings.ACTION_SETTINGS)) })
        col.addView(row("Connectivity", showArrow = true) { show(Screen.SystemSection("connectivity")) })
        col.addView(row("Display", showArrow = true) { show(Screen.SystemSection("display")) })
        col.addView(row("Sound", showArrow = true) { show(Screen.SystemSection("sound")) })
        col.addView(row("Device", showArrow = true) { show(Screen.SystemSection("device")) })
        col.addView(row("Link apps → actions", showArrow = true) { show(Screen.AllApps) })
        col.addView(checkRow("Hide fake actions", store.hideFakeActions) { store.hideFakeActions = it; store.save() })
        // Launcher settings (Dec 30, 2026): spread inline in this menu,
        // not on their own page. "Link apps" is not repeated here — the
        // "Link apps → actions" row above already goes to All Apps.
        // The Save button is gone with the old Settings page: every row
        // here saves right away, and back saves too.
        col.addView(header("Launcher"))
        col.addView(row("Manage Favorites", showArrow = true) { show(Screen.Favorites) })
        // Modes are toggles now, not a picker: several can be on at once.
        // Only vacation exists so far; work and school come later.
        col.addView(checkRow("Vacation mode", store.vacationMode) { v -> store.vacationMode = v; if (!v) store.vacationActive = false; store.save() })
        col.addView(row("Vacation favorites", showArrow = true) { show(Screen.VacationFavorites) })
        col.addView(row("Other Apps", showArrow = true) { show(Screen.OtherAppsLock) })
        // Randomize Other Apps position (Dec 31, 2026): when on, the
        // Other Apps row sits at a random spot in the actions list
        // instead of always last. The toggle lives here, with the
        // other Other Apps friction settings (lock messages, wait).
        col.addView(checkRow("Randomize Other Apps position", store.randomizeOtherApps) { store.randomizeOtherApps = it; store.save() })
        col.addView(row("Access log", showArrow = true) { show(Screen.AccessLog) })
        col.addView(row("Lock messages", showArrow = true) { show(Screen.LockMessages) })
        col.addView(row("Wait before Go / Close", "${store.waitSeconds} seconds", showArrow = true) { showWaitPicker() })
        col.addView(row("List item size: ${store.itemSize.replaceFirstChar { it.uppercase() }}", showArrow = true) { showItemSizePicker() })
        col.addView(row("Reset", showArrow = true) { show(Screen.Reset) })
        // Modules (Dec 30, 2026): Settings and Configure are one menu
        // now, so every detected module shows here, whatever its
        // placement says. Detection itself is unchanged — the tag, the
        // package prefix and the signature check still run in
        // scanModules(). Tap a module to open its own settings screen.
        // No status shown here: the status line said the module was on
        // even when it wasn't, so it's gone entirely — not fixed,
        // removed. The module's own settings is where its on/off
        // toggle lives.
        scanModules()
        if (modulesCache.isNotEmpty()) {
            col.addView(header("Modules"))
            for (m in modulesCache) {
                col.addView(row(m.label, m.kind, showArrow = true) { launchApp(m.pkg) })
            }
        }
        col.addView(divider())
        col.addView(header("Configure Device apps"))
        val pkgs = store.action("configure")?.apps ?: emptyList()
        val apps = pkgs.mapNotNull { pkg -> loadApps().firstOrNull { it.pkg == pkg } }
        if (apps.isEmpty()) {
            col.addView(TextView(this).apply { text = "No apps linked to Configure Device."; textSize = 16f; setTextColor(C_SUB); setPadding(dp(4), dp(8), dp(4), dp(8)) })
        } else {
            val dups = duplicateLabels(apps)
            for (app in apps) col.addView(row(app.label, if (app.label in dups) app.pkg else null) { launchApp(app.pkg) })
        }
        return bottomScroll(col)
    }

    // System settings sections (Dec 31, 2026): each section is its
    // own menu now — Connectivity, Display, Sound, Device — listed
    // under a "System settings" group in Configure Device. The old
    // single menu (one page with all four sections) is gone. The
    // controls themselves, their behavior, the Shizuku opt-in,
    // gating and notice are unchanged — only the placement moved.
    // Direct controls (Wi-Fi, Bluetooth, brightness, auto-rotate,
    // media volume, Do Not Disturb, flashlight, screen timeout)
    // always appear. Shizuku controls (mobile data, airplane mode,
    // dark mode, hotspot) are mixed into the SAME sections — no
    // separate "Via Shizuku" section — and only appear once Glenn
    // has opted in AND Shizuku is running. The "not running" notice
    // shows only in the sections that hold Shizuku controls
    // (Connectivity, Display) — Sound and Device have none, so
    // there is nothing to warn about there. Every control reads the
    // real system state when the menu opens and rebuilds after a
    // change. A missing permission or access routes to the grant
    // screen (or explains) — never a crash, never silence.
    private fun systemSectionView(sectionId: String): View {
        val col = column()
        val title = when (sectionId) {
            "connectivity" -> "Connectivity"
            "display" -> "Display"
            "sound" -> "Sound"
            else -> "Device"
        }
        col.addView(TextView(this).apply { text = title; textSize = 26f; setTextColor(C_TEXT); setPadding(dp(4), dp(8), dp(4), dp(16)) })
        // Shizuku not running: Glenn opted in, but Shizuku is not
        // running right now — the Shizuku controls stay hidden and this
        // notice says so, at the top of this section. No notice at all
        // if he never opted in; the feature is just off. Sound and
        // Device hold no Shizuku controls, so they never show it.
        if (store.shizukuAllowed && !isShizukuRunning() && sectionId in setOf("connectivity", "display")) {
            col.addView(TextView(this).apply { text = "Shizuku not running, not all settings can be configured here"; textSize = 14f; setTextColor(C_SUB); setPadding(dp(4), dp(4), dp(4), dp(8)) })
        }
        val showShizuku = shizukuControlsVisible()
        when (sectionId) {
            "connectivity" -> {
                col.addView(wifiRow())
                bluetoothRow()?.let { col.addView(it) }
                if (showShizuku) {
                    col.addView(mobileDataRow())
                    col.addView(airplaneModeRow())
                    col.addView(hotspotRow())
                }
            }
            "display" -> {
                col.addView(brightnessRow())
                col.addView(autoRotateRow())
                if (showShizuku) col.addView(darkModeRow())
            }
            "sound" -> {
                col.addView(volumeRow())
                col.addView(dndRow())
            }
            else -> {
                col.addView(flashlightRow())
                col.addView(screenTimeoutRow())
            }
        }
        return bottomScroll(col)
    }

    private fun favoritesView(): View {
        val col = column()
        col.addView(TextView(this).apply { text = "Favorites"; textSize = 26f; setTextColor(C_TEXT); setPadding(dp(4), dp(8), dp(4), dp(4)) })
        col.addView(TextView(this).apply { text = "Up to 5 favorite actions or apps. Add actions below; star apps from the app list."; textSize = 14f; setTextColor(C_SUB); setPadding(dp(4), dp(4), dp(4), dp(16)) })
        if (store.favorites.isEmpty()) {
            col.addView(TextView(this).apply { text = "No favorites yet."; textSize = 16f; setTextColor(C_SUB) })
        } else {
            val shown = store.favorites.take(5)
            val dups = shown.map { favLabel(it) }.groupingBy { it }.eachCount().filter { it.value > 1 }.keys
            for (f in shown) {
                val label = favLabel(f)
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(4), dp(itemDp(6)), dp(4), dp(itemDp(6))) }
                val nameCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setPadding(0, dp(itemDp(8)), 0, dp(itemDp(8)))
                    setOnClickListener { openFav(f) }
                }
                nameCol.addView(TextView(this).apply { text = label; textSize = itemSp(20f); setTextColor(C_TEXT) })
                if (f.type == "app" && label in dups) nameCol.addView(TextView(this).apply { text = f.ref; textSize = itemSp(14f); setTextColor(C_SUB) })
                val rm = Button(this).apply {
                    text = "✕"
                    setOnClickListener { store.favorites.remove(f); store.favoritesSet = true; store.save(); refresh() }
                }
                row.addView(nameCol)
                // Same arrow rule as Home: an action favorite opens a menu,
                // an app favorite launches directly.
                if (f.type == "action") row.addView(TextView(this).apply { text = "→"; textSize = itemSp(20f); setTextColor(C_TEXT); setPadding(0, dp(itemDp(8)), dp(8), dp(itemDp(8))) })
                row.addView(rm)
                col.addView(row)
            }
        }
        col.addView(divider())
        col.addView(row("Add a favorite", showArrow = true) { show(Screen.FavoritePicker) })
        col.addView(row("All actions A–Z", showArrow = true) { show(Screen.ActionsAZ) })
        return bottomScroll(col)
    }

    // Picker for adding an action as a favorite. Home no longer has star
    // buttons (the mockup is plain text rows), so this is the add path for
    // actions; apps are still starred from the All Apps list.
    private fun favoritePickerView(): View {
        val col = column()
        col.addView(TextView(this).apply { text = "Add a favorite"; textSize = 26f; setTextColor(C_TEXT); setPadding(dp(4), dp(8), dp(4), dp(4)) })
        col.addView(TextView(this).apply { text = "Tap an action to star it. Up to 5 favorites."; textSize = 14f; setTextColor(C_SUB); setPadding(dp(4), dp(4), dp(4), dp(16)) })
        val actions = store.actions
            .filter { it.kind == "normal" || it.kind == "fake" }
            .filter { !(it.kind == "fake" && store.hideFakeActions) }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title })
        for (a in actions) {
            val starred = store.favorites.any { it.type == "action" && it.ref == a.id }
            col.addView(row(if (starred) "${a.title} ★" else a.title) { toggleFav("action", a.id, a.title) })
        }
        return bottomScroll(col)
    }

    // Picker for the vacation favorites: the five apps or actions the
    // plane button on Home swaps in. Tap to add or remove, up to 5.
    // Separate from the normal favorites, which Manage Favorites owns.
    private fun vacationFavoritesView(): View {
        val col = column()
        col.addView(TextView(this).apply { text = "Vacation favorites"; textSize = 26f; setTextColor(C_TEXT); setPadding(dp(4), dp(8), dp(4), dp(4)) })
        col.addView(TextView(this).apply { text = "Tap to add or remove. Up to 5. These replace your favorites when you tap the plane on Home."; textSize = 14f; setTextColor(C_SUB); setPadding(dp(4), dp(4), dp(4), dp(16)) })
        col.addView(header("Actions"))
        val actions = store.actions
            .filter { it.kind == "normal" || it.kind == "fake" }
            .filter { !(it.kind == "fake" && store.hideFakeActions) }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title })
        for (a in actions) {
            val picked = store.vacationFavorites.any { it.type == "action" && it.ref == a.id }
            col.addView(row(if (picked) "${a.title} ★" else a.title) { toggleVacationFav("action", a.id, a.title) })
        }
        col.addView(header("Apps"))
        val appDups = duplicateLabels(loadApps())
        for (app in loadApps()) {
            val picked = store.vacationFavorites.any { it.type == "app" && it.ref == app.pkg }
            col.addView(row(if (picked) "${app.label} ★" else app.label, if (app.label in appDups) app.pkg else null) { toggleVacationFav("app", app.pkg, app.label) })
        }
        return bottomScroll(col)
    }

    private fun toggleVacationFav(type: String, ref: String, label: String) {
        val existing = store.vacationFavorites.firstOrNull { it.type == type && it.ref == ref }
        if (existing != null) {
            store.vacationFavorites.remove(existing); store.save(); toast("Removed $label from vacation favorites")
        } else {
            if (store.vacationFavorites.size >= 5) { toast("Vacation favorites is full (5 max)"); return }
            store.vacationFavorites.add(Fav(type, ref)); store.save(); toast("Added $label to vacation favorites")
        }
        refresh()
    }

    private fun breathingView(): View {
        val col = column()
        val big = TextView(this).apply { text = "Breathe in…"; textSize = 30f; setTextColor(C_TEXT); gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, dp(60), 0, dp(16)) }
        val small = TextView(this).apply { text = "10"; textSize = 20f; gravity = Gravity.CENTER_HORIZONTAL; setTextColor(C_SUB) }
        col.addView(big); col.addView(small)
        var left = 10
        var inhale = true
        val step = object : Runnable {
            override fun run() {
                if (left <= 0) { if (stack.size > 1) { stack.removeLast(); refresh() }; return }
                left--
                inhale = !inhale
                big.text = if (inhale) "Breathe in…" else "Breathe out…"
                small.text = "$left"
                handler.postDelayed(this, 1000)
            }
        }
        // Stop the countdown if the user leaves the screen early, or it would
        // keep popping the back stack after they navigated away.
        col.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) { handler.removeCallbacks(step) }
        })
        handler.postDelayed(step, 1000)
        return scroll(col)
    }
}
