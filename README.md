# Stipare

A focus / minimalist Android launcher. The home screen is a plain text list
of things to do, not apps. Tap an action to see the apps linked to it.
Apps with no assigned action sit behind a little friction on purpose.

The whole app is true black mode (`#000000` backgrounds), on every
screen, regardless of the system theme (theme `StipareDark` in
`app/res/values/themes.xml`, dark colors in code in `MainActivity`).

## Build

```sh
./build.sh   # produces ./Stipare.apk (debug-signed)
```

No Gradle, no network: the build uses `aapt2` + `kotlinc` + `d8` directly.
It needs Android SDK platform `android-36` and build-tools `37.0.0` in
`$ANDROID_SDK_ROOT` (or `~/Android/Sdk`), and `kotlinc` in
`.build-tools/kotlinc`. Those were fetched with curl because the JVM cannot
reach the internet through this machine's egress proxy.

Install on a phone with `adb install Stipare.apk`, then pick Stipare as the
default launcher (Settings → Apps → Default apps → Home app).

## How it works

- **Home:** only what Glenn's paper mockup shows — big clock (56sp) at
  top, then the favorites, then a divider, then a "Use phone" button that
  opens the actions list. Nothing else. Laid out for one-handed use: the
  favorites, divider, and button are anchored at the bottom, with
  flexible empty space between the clock and the favorites. Plain text
  rows, no icons, no stars, no badges. A favorited action shows a `→`
  pinned to the right edge (it opens a menu); a favorited app shows no
  arrow (it launches directly).
- **Actions list:** every defined action A–Z, plus Other Apps and
  Settings (the launcher's own settings). Opened from the "Use phone"
  button on Home.
- **Back button:** platform `OnBackInvokedDispatcher` (API 33+, manifest
  `android:enableOnBackInvokedCallback="true"`; the deprecated
  `onBackPressed()` override is only the pre-33 fallback) — back returns
  to the screen it came from (actions list → Home; Settings / Configure /
  link picker / All Apps / favorites manager → their caller). Open
  dialogs and popups, including the Other Apps lock, are dismissed by
  back. On Home back does nothing and never exits the launcher.
- **Tap an action:** 1 linked app launches it directly, 0 shows a message
  with an option to add apps, 2–3 shows the list.
- **Linking:** All Apps (alphabetical, Stipare excluded) → tap an app →
  pick up to 3 actions. Configure Device and Send to other Apps are
  exclusive and can't pair with other actions.
- **Other Apps:** apps with no assigned action, random order, locked behind
  a popup with a random quote, a randomly placed Enter button, and a
  3-second cooldown.
- **Favorites:** max 5, enforced on every add path (adding a 6th shows
  "Favorites is full (5 max)") and trimmed on load, so the list can never
  hold more than 5. On a fresh install (no user data yet) the favorites
  default to Messages, Phone, Use public transit, Maps, Listen to music:
  the SMS app and dialer are resolved from the system defaults, Maps is
  Google Maps, and the two middle ones are the Public Transit and Music
  listening actions. Favorites are always managed in Settings → Manage
  Favorites (add actions there; star apps from the All Apps list). The
  "not linked only" filter in All Apps survives favoriting an app.
- **Configure Device:** launcher settings, a link to system settings,
  link apps, hide fake actions — and the apps linked to Configure Device
  listed right on the page (no link to another page for them).
- **Fake actions:** stubs ("Scroll social media", "Watch videos") that trap
  you and redirect you to something useful instead.
- **List item size:** Small / Medium / Large, picked in Settings. Scales
  the text size and row height of every list in the app; persisted in the
  store (default Medium).
- **One-handed mode:** every list opens at its first item, positioned
  lower on the screen (thumb reach) — short lists sit at the bottom edge,
  long lists start under a fixed top offset and scroll up in normal order
  (A to Z, first item first). Nothing auto-scrolls to the end. Home's
  favorites were already bottom-pinned.
- **List entrance:** Windows Phone (Metro) style — when any list opens,
  its rows slide in slightly from the side and fade in, one after another
  with a short stagger (~35ms apart, ~220ms each). Plain
  ViewPropertyAnimator, no extra dependencies.
- **Arrows:** any row that opens a menu or another screen gets a `→`
  pinned to the right edge; rows that launch something directly get none.
  In the actions list, an action gets an arrow only with 2+ linked apps
  (0 apps shows the no-apps message, 1 launches directly); the system
  screens, the share sheet, Other Apps, and Settings get arrows; fake
  actions don't (they open a trap dialog, not a menu). All Apps rows get
  arrows (they open the link picker); Other Apps and Configure Device
  apps rows don't (they launch directly). Settings rows that open
  sub-screens or pickers get arrows.
- **Modes:** all / vacation / school / work, picked in Settings. Actions
  can be tagged with modes; untagged actions show in every mode. Note:
  modes currently have no visible effect — Home no longer lists actions,
  and the actions list isn't mode-filtered, so the mode setting is stored
  but unused until it's wired into the actions list.
- **Data:** everything lives in one JSON file
  (`stipare-data.json` in internal storage), loaded on start and saved on
  every change. The shipped actions come from
  `app/assets/default_actions.json` — swap that file to change the list.
  The 28 defined actions are Glenn's merged essentials + enhanced lists.
  "View QR websites" is for QR scanning — link a QR scanner app there; it
  opens websites via QR codes.

## Notes

- Package: `com.flench.stipare`. License: GPL-3.0 (see LICENSE).
- No network permission, no ads, no analytics.
- Not built yet: contact search/dialer, notification holder for
  non-action apps, auto-schedule modes, website minter.
