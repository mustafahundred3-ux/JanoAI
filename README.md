# Jano AI (Android)

An all-in-one Android AI Screen Agent powered by **Gemini API** + **AccessibilityService** (`com.assistant.screenagent`):
- Reads on-screen content (UI tree + optional screenshot fallback on Android 11+) and performs **tap**, **long-press**, **swipe**, **scroll**, **type**, **Back/Home/Recents/Notifications**, **open app**, and **open website** actions.
- Built-in **Screen, Book & Website Reader (TTS)** supporting **Urdu** and **English**, with automatic per-paragraph language switching and optional **auto-scroll** for continuous reading.
- **Voice Input** command button (Urdu & English).
- Draggable **Floating Overlay Bar** (`App` / `Read` / `Book` / `Stop`).
- **GitHub Actions** workflow (`.github/workflows/build.yml`) builds and uploads `app-debug.apk` automatically.

## How to Build APK using GitHub Actions
1. Push changes to the `main` branch (or trigger **Build Debug APK** manually from the **Actions** tab).
2. Wait ~2 minutes for **Build Debug APK** to turn green.
3. Open the completed run and download **`JanoAI-debug-apk`** to get `app-debug.apk`.

## Build Locally
```bash
./gradlew assembleDebug
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk`

## Setup on Phone
1. Install `app-debug.apk` and open **Jano AI**.
2. Tap **Accessibility** and turn ON **Jano AI**.
3. Tap **Floating Bar** to show/hide the draggable bar (or allow Display Over Other Apps).
4. Tap **TTS Voices** if Urdu voice data is not installed yet on your phone.
5. Paste your **Gemini API Key** (from Google AI Studio) — default model is `gemini-3.8-flash` (or tap `3.5 Lite` for `gemini-3.5-flash-lite`) — then tap **Save API Key & Model** and **Test Key**.
6. Type or speak a command (e.g. `Open YouTube and search Surah Rahman`) and tap **Start Agent**, or tap **Read Screen** / **Book** to read aloud in Urdu & English.
