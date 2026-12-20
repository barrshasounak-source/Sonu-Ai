# Sonu AI — Ready-to-Build Android APK Project

This project bundles the exact verified **Sonu AI** Hybrid app (`app/src/main/assets/sonu_ai.html`) inside a lightweight native Kotlin Android shell with:
- **Persistent storage:** Enter your Gemini API key **once** — it stays saved permanently along with your chat history and imported JSON knowledge packs.
- **Native JSON Pack Import:** Tap **Settings & DB → Import JSON Batch** inside the APK to load `.json` knowledge packs directly from your phone storage without ever rebuilding the APK.
- **Hybrid Mode + 100% Offline Fallback:** Uses live Gemini API (with auto model detection, 25s timeout & 503 retry) when online, and falls back to the 32 conversation packs + offline BM25 knowledge DB when offline.
- **Text-only:** Zero microphone or voice permissions.

## Option 1: Build APK in Android Studio (PC/Laptop)
1. Unzip `sonu_ai_android_project.zip` and open the `sonu_ai_android_apk` folder in **Android Studio**.
2. Wait for Gradle sync to finish.
3. Click **Build → Build Bundle(s) / APK(s) → Build APK(s)** to get `app-debug.apk`.

## Option 2: Build APK from Phone (No Laptop Needed — Free GitHub Actions)
1. Create a free repository on GitHub and upload the contents of `sonu_ai_android_apk/`.
2. Open the **Actions** tab → click **Build Sonu AI APK** → **Run workflow**.
3. Wait ~2 minutes and download `SonuAI-debug-apk` (`app-debug.apk`) directly to your phone and install!
