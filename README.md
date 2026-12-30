# SkyVoice 🎙️

A voice-controlled Android assistant. Speak a command and SkyVoice uses free
AI (Google Gemini) to understand it and act on your phone:

- **Open apps** — "Open YouTube"
- **Type messages** — "Type hello everyone" (inserts into the focused text field of any app)
- **Download files** — "Download https://example.com/file.pdf"
- **Answer questions** — spoken back with text-to-speech

## Setup (on the phone)

1. Install the APK.
2. Get a **free Gemini API key** at <https://aistudio.google.com> → "Get API key".
3. Open SkyVoice → ⚙ Settings → paste the key → Save.
4. (For typing into other apps) Android **Settings → Accessibility → SkyVoice → Enable**.
   Then open the target app, tap its text field, and tell SkyVoice what to type.
5. Grant microphone permission when asked.

## Building

The APK is built automatically by GitHub Actions on every push to `main`
(see `.github/workflows/build.yml`). Download `skyvoice-debug-apk` from the
workflow run's artifacts page.

Or build locally with Android Studio / `./gradlew assembleDebug`.

## Notes

- The debug APK is signed with the debug key — Android will ask you to allow
  "install unknown apps" for the source you download it from.
- The API key is stored only on your device (app private storage).
- Voice recognition uses Android's built-in speech recognizer (works offline
  for basic recognition; the AI step needs internet).
