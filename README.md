# IGRIS Android Starter (Kotlin Accessibility + Embedded OS v4 HUD)

Ye complete Android project hai jisme:
- **IGRIS OS v4 HUD** (`app/src/main/assets/index.html`) WebView mein load hota hai
- **`IgrisAccessibilityService.kt`** real Android screen reading, tap-by-text, Home/Back global actions karta hai
- **`MainActivity.kt`** `window.IgrisNative` bridge deta hai (torch control, Accessibility settings, tapText, STOP)
- **`.github/workflows/build-apk.yml`** bina Android Studio install kiye **GitHub Actions** par free `.apk` compile karta hai!

## Option A — Bina Android Studio ke Cloud APK Build (2 minute)
1. GitHub par ek naya repository banao (e.g. `igris-android`).
2. Is zip ke saare files upload/push karo (`main` branch par).
3. GitHub repo mein **Actions** tab kholo → **Build IGRIS Android APK** automatic chalega.
4. Build complete hone ke baad **`igris-debug-apk`** download karo aur unzip karke `app-debug.apk` apne **Nothing Phone (3a)** par install karo.

## Option B — Local Android Studio Build
1. Android Studio mein `igris_android_starter/` folder open karo.
2. Gradle sync hone do.
3. **Build → Build Bundle(s) / APK(s) → Build APK(s)** click karo.
4. Output APK: `app/build/outputs/apk/debug/app-debug.apk`

## Install ke baad
- **Settings → Accessibility → IGRIS** ON karo real screen control ke liye.
- Google Play Protect warning aaye toh sideloading ke liye temporarily allow karke wapas ON kar dena.

## Call Attend / Reject Feature
- `IgrisCallReceiver.kt` incoming call (`RINGING`) detect karta hai.
- `MainActivity.kt` mein `window.IgrisNative.answerCall()` (`TelecomManager.acceptRingingCall()` Android 8+) aur `rejectCall()` (`endCall()` Android 9+) wired hai.
- Agar permission ya API fallback chahiye ho toh `IgrisAccessibilityService.kt` automatically screen par `"Answer"` / `"Accept"` ya `"Decline"` / `"Reject"` button tap karta hai.
- Commands: `"Igris, answer call"`, `"call uthao"`, `"reject call"`, `"call kaat do"`.
