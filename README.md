# Jarvis

An Android voice-first computer assistant powered by **Google Gemini Live 1**. Jarvis keeps the original Android interface, orb artwork, animations, Accessibility controls, screen capture, gestures, Quick Settings tile, and home-screen widget while using Gemini for live voice and computer-use reasoning.

## Requirements

- ARM64 Android phone running Android 13 or later.
- A Gemini API key from [Google AI Studio](https://aistudio.google.com/apikey).
- Microphone, screen-capture, and Jarvis Controls (Accessibility) permissions.

During setup, paste your Gemini API key into Jarvis. It is encrypted at rest using Android Keystore and is not bundled into the APK. The app creates a short-lived Gemini Live session token for each connection. **Important:** a key stored on a client device is not as secure as keeping it on a trusted backend; use a private token-broker backend for a public production release. Never commit an API key to this repository.

## How to use

1. Install Jarvis and open it.
2. Choose **Connect Gemini**, create a key in Google AI Studio, and paste it into Jarvis.
3. Tap **Enable app access**, then enable **Jarvis Controls** in Android Accessibility settings.
4. Return to Jarvis and tap **Start**. Grant microphone and screen-sharing permissions when Android asks.
5. Speak naturally. Jarvis can inspect the shared screen and use supported Android taps, swipes, typing, keyboard, scrolling, and drawing actions.
6. Return to Jarvis and tap **Stop** to end the session.

To launch from Quick Settings, open the **•••** menu, choose **Add to Quick Settings**, and confirm. To add the home-screen widget, open the **•••** menu and choose **Add Widget to Home**.

Screen and microphone input are sent to Google Gemini Live during an active session. Live Interactions are created with `store: false`. Screen sharing is limited to one frame per second for Gemini Live compatibility.

## Build

Use JDK 21, Android SDK 36, Android Build Tools 36.0.0, and the Gradle wrapper included in this repository.

For a debug APK:

```sh
./gradlew --no-daemon assembleDebug testDebugUnitTest
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. GitHub Actions also builds the debug APK on the `jarvis-conversion` branch and uploads it as a workflow artifact when the build passes.

## Privacy and safety

- The Gemini API key is encrypted with Android Keystore and can be cleared from Jarvis using **Remove Gemini API key**.
- Gemini Live sessions are created with storage disabled.
- Screen sharing and microphone access are started only after Android permissions are granted.
- Jarvis asks for confirmation before purchases, payments, sending messages, deleting data, or other consequential actions.

This project is an independent Android app and is not affiliated with Google or OpenAI.

---

[MIT License](LICENSE).
