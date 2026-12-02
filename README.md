# Kairos — phone intelligence for Android

Agentic assistant for Android 10+ (arm64). Brain: Groq `openai/gpt-oss-120b` (tool calling) + Whisper on Groq for speech.

## Build
```
./gradlew :app:assembleRelease      # app/build/outputs/apk/release/app-release.apk
./gradlew :app:testDebugUnitTest    # extractor + rule-time tests
```
Release signing uses `kairos-release.jks` (git-ignored). Keep it: Android only installs updates signed with the same key.

## Layout
- `ai/` Groq client, agent loop, 40+ tools with autonomy policy (USER vs AUTONOMOUS origin), voice record/TTS
- `assist/` default digital assistant (VoiceInteractionService), assist session (screenshot + screen text), Whisper-backed RecognitionService
- `services/` notification listener (triage, extraction, event hub), offline "Hey Kairo" wake word (Vosk), QS tiles
- `intel/` text extractors (OTP, money, bills, deliveries, flights, BCBP boarding passes, scams), on-device OCR/barcodes, Moment engine
- `rules/` automations: Bluetooth, charger, headphones, time, battery, geofence, notification triggers
- `widgets/` six home-screen widgets rendered as bitmaps
- `ui/` Compose app (Now, Ask, Feed, Rules, You) and the assistant overlay with AI select
