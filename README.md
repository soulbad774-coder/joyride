# J.A.R.V.I.S.

**App developer and maintainer:** Ruhullah Hussain.

J.A.R.V.I.S. is an independent derivative Android assistant project. The original Joyride/Skydive source is distributed under the MIT License; its original copyright and license notice are retained in `LICENSE`. Ruhullah Hussain's changes cover the J.A.R.V.I.S. branding, Gemini integration, Android packaging, and project maintenance. This project is not affiliated with the original Joyride authors, Google, or OpenAI.

An Android voice-first computer assistant powered by **Google Gemini Live**. Jarvis keeps the original Android interface, orb artwork, animations, Accessibility controls, screen capture, gestures, Quick Settings tile, and home-screen widget while using Gemini for live voice and computer-use reasoning.

## Requirements

- ARM64 Android phone running Android 13 or later.
- A Gemini API key from [Google AI Studio](https://aistudio.google.com/apikey).
- Microphone, screen-capture, and J.A.R.V.I.S. Controls (Accessibility) permissions.

During setup, paste your Gemini API key into Jarvis. It is encrypted at rest using Android Keystore and is not bundled into the APK. The app creates a short-lived Gemini Live session token for each connection. **Important:** a key stored on a client device is not as secure as keeping it on a trusted backend; use a private token-broker backend for a public production release. Never commit an API key to this repository.

## How to use

1. Install Jarvis and open it.
2. Choose **Connect Gemini**, create a key in Google AI Studio, and paste it into Jarvis.
3. Tap **Enable app access**, then enable **Jarvis Controls** in Android Accessibility settings.
4. Return to J.A.R.V.I.S. and tap **Start**. Grant microphone and screen-sharing permissions when Android asks.
5. Speak naturally. J.A.R.V.I.S. can inspect the shared screen and use supported Android taps, swipes, typing, keyboard, scrolling, and drawing actions.
6. Return to J.A.R.V.I.S. and tap **Stop** to end the session.

To launch from Quick Settings, open the **•••** menu, choose **Add to Quick Settings**, and confirm. To add the home-screen widget, open the **•••** menu and choose **Add Widget to Home**.

Screen and microphone input are sent to Google Gemini Live during an active session. Live Interactions are created with `store: false`. Screen sharing is limited to one frame per second for Gemini Live compatibility.

## Developer

Ruhullah Hussain — J.A.R.V.I.S. app developer and maintainer.

## Build

Use JDK 21, Android SDK 36, Android Build Tools 36.0.0, and the Gradle wrapper included in this repository.

For a debug APK:

```sh
./gradlew --no-daemon assembleDebug testDebugUnitTest
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. GitHub Actions also builds the debug APK on the `jarvis-conversion` branch and uploads it as a workflow artifact when the build passes.

## Privacy and safety

- The Gemini API key is encrypted with Android Keystore and can be cleared from J.A.R.V.I.S. using **Remove Gemini API key**.
- Gemini Live sessions are created with storage disabled.
- Screen sharing and microphone access are started only after Android permissions are granted.
- Jarvis asks for confirmation before purchases, payments, sending messages, deleting data, or other consequential actions.

This project is an independent Android app and is not affiliated with Google or OpenAI.

---

[MIT License](LICENSE).
