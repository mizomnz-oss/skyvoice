# SkyVoice v2 🎙️

A voice-controlled Android assistant that works in the foreground or background, inspired by projects like [Mika](https://github.com/wangzan101/Mika) with a bring-your-own-key multi-provider AI backend.

## What's New in v2.0

- **Modern Material 3 Chat UI** — conversation bubbles (light & dark mode), live speech transcript bar, status indicator, and 1-tap permission setup banner.
- **Continuous Talk Mode** — hands-free voice loop: speaks the reply with TTS and automatically starts listening again until you tap Stop or say *"stop listening"*.
- **Background Mode & Floating Capsule** — foreground service with persistent notification controls (`Talk`, `Loop: ON/OFF`, `Exit`) plus a draggable floating capsule overlay you can tap from any app.
- **Multi-Provider AI Support** — choose between:
  - **Google Gemini** (`gemini-2.5-flash` by default)
  - **NVIDIA NIM** (`https://integrate.api.nvidia.com/v1`, e.g. `meta/llama-3.3-70b-instruct`)
  - **OpenAI-Compatible / Custom** (OpenAI, Groq, OpenRouter, Ollama, LM Studio, DeepSeek, etc.)
- **Screen-Aware Phone Actions** (via Android Accessibility Service):
  - **Read screen context** — ask *"What's on my screen?"* or *"How should I reply?"* from another app (password fields are automatically skipped).
  - **Open apps** — *"Open YouTube"*
  - **Type text** — *"Type hello everyone"*
  - **Tap UI elements** — *"Tap Search"* / *"Click Subscribe"*
  - **Scroll & Navigate** — *"Scroll down"*, *"Go back"*, *"Go home"*
  - **Download files** — *"Download https://example.com/file.pdf"*

## Setup (on the phone)

1. Install `app-debug.apk` (if upgrading from v1, uninstall v1 first if the CI debug key differs).
2. Open SkyVoice → **⚙ Settings**:
   - Pick your AI provider (**Gemini**, **NVIDIA**, or **Custom**), paste your API key, and optionally customize the model or base URL.
3. *(Optional, for screen reading & typing/tapping in other apps)* Enable **SkyVoice** in **Android Settings → Accessibility**.
4. *(Optional, for the floating capsule)* Grant **Display over other apps** when toggling **Floating Capsule**.
5. Grant Microphone (and Notification on Android 13+) permission when prompted.

## Building

GitHub Actions builds the debug APK automatically on every push to `main` (`.github/workflows/build.yml`). Or build locally:

```bash
./gradlew assembleDebug
```
