# Fire TV Mini Browser

A lightweight Chromium `WebView`-based browser app for Amazon Fire TV Stick (Fire OS) and Android TV.

## Features
- **In-app multi-tab browsing:** Links with `target="_blank"` or `window.open()` open as a **new tab inside this app** (in the top tab bar) instead of opening an external browser.
- **Customizable Shortcuts dropdown (`Shortcuts ▾`):** Quickly jump to your saved sites, add new shortcuts, bookmark the current page, or remove shortcuts directly from the app.
- **D-pad virtual cursor (`Cursor`):** Move an on-screen pointer with the Fire TV remote D-pad, press OK to click, scroll at the top/bottom edges, and press Back to exit cursor mode.
- **Floating overlay mode (`Overlay`):** Open the current page in a floating window over other apps (`SYSTEM_ALERT_WINDOW`), with buttons to expand back to full-screen (`↗`) or close (`✕`). Links that try to open a new tab stay inside the overlay.

## Customizing Shortcuts
- **Inside the app:** Click **`Shortcuts ▾`** → **`+ Add shortcut...`** (or **`★ Bookmark current page`**). Saved shortcuts persist on your Fire TV Stick.
- **Before building:** Edit `defaultShortcuts` in `app/src/main/java/com/local/firetvbrowser/ShortcutStore.kt`.

## Build the APK
This machine currently has **Java 21** installed, but not the Android SDK or ADB.

1. Install **Android Studio** (includes the Android SDK, Gradle, and `adb`).
2. Open this folder (`FireTVMiniBrowser`) in Android Studio and let Gradle sync.
3. Build via **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
   - Output APK: `app/build/outputs/apk/debug/app-debug.apk`

## Sideload to Fire TV Stick
1. On your Fire TV Stick: **Settings → My Fire TV → Developer Options → ADB debugging → ON**.
   *(If Developer Options is hidden, click **My Fire TV → About → [your Fire TV Stick name]** 7 times.)*
2. Note your Fire TV Stick IP from **Settings → My Fire TV → About → Network**.
3. From your computer (using `adb` from Android SDK `platform-tools`):

```powershell
adb connect <FIRE_TV_IP>:5555
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell appops set com.local.firetvbrowser SYSTEM_ALERT_WINDOW allow
```

4. Launch **Mini Browser** from your Fire TV Apps list.
