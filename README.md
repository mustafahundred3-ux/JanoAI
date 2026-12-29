# Jano AI (Android)

An all-in-one Android AI Screen Agent powered by **Gemini API** + **AccessibilityService**:
- Automatically taps, swipes, types, presses Back/Home/Recents, and opens apps.
- Built-in **Screen Reader (TTS)** supporting Urdu and English.
- **Voice Input** command button.
- Draggable **Floating Overlay Bar** (`App` / `Read` / `Stop`).
- **GitHub Actions** workflow builds `app-debug.apk` automatically in the cloud.

## How to Build APK using GitHub Actions (No Termux needed)
1. Unzip `JanoAI.zip`.
2. Create a new repository on [GitHub](https://github.com) (e.g., `JanoAI`).
3. Upload all extracted files **including the `.github/workflows/build.yml` folder** to the repository (`main` branch).
4. Open the **Actions** tab on GitHub and wait ~2 minutes for **Build Debug APK** to turn green.
5. Open the completed run and download **`JanoAI-debug-apk`** to get `app-debug.apk`.

## Setup on Phone
1. Install `app-debug.apk` and open **Jano AI**.
2. Tap **Accessibility** and turn ON **Jano AI**.
3. Tap **Floating Btn** and allow Display Over Other Apps.
4. Paste your **Gemini API Key** (`AIza...` from Google AI Studio) and tap **Save API Key & Model**.
5. Type or speak a command (e.g. `Open YouTube and search Surah Rahman`) and tap **Start Agent**.
