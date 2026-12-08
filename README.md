# Free Walkie — Native Android 1.2

Native Java Android client for the supplied Free Walkie v1.2 Cloudflare/BabalHost project. There is no embedded browser, WebView, account system, or second server. The UI uses the original cream, forest-green and lime palette and launcher logo.

## Build status

The source was created and statically checked; Android compilation, signing and device tests have NOT been performed in the originating environment (Android SDK, Gradle and dependency downloads unavailable). The original Node.js backend's 9 tests passed; that does not certify the Android client. The workflow below is provided to compile, lint, sign with the debug key and verify the APK on GitHub Actions. Do not distribute it as production-tested until the device checklist passes.

## Build an installable APK (GitHub Actions)

1. Extract the ZIP. Create a new private GitHub repository and upload the **contents** of the extracted `FreeWalkie-Android` directory, including the hidden `.github` folder. If using Git on Windows, from that directory run `git init`, `git add .`, `git commit -m "Free Walkie Android"`, `git branch -M main`, `git remote add origin <your-new-repository-url>`, and `git push -u origin main`.
2. Open the repository's **Actions** tab, choose **Build Android APK**, and select **Run workflow**. A push to main or master also starts a build. Enable Actions if disabled by repository settings.
3. After a successful run, open its **Artifacts** section and download `FreeWalkie-Android-APK`. Extract the artifact to obtain `FreeWalkie-v1.2-debug.apk` and `SHA256.txt`.
4. Transfer the APK to your Android phone and open it. Enable installation from the source you use only if Android prompts you. Turn that setting off again afterwards. This is a debug-signed test APK, not a Play Store release. GitHub-hosted runners may generate different debug signing keys on separate runs; uninstall a previous debug build if Android reports an incompatible signature (this clears local app data).

## Build on a Windows PC using Android Studio

- Open the `FreeWalkie-Android` folder in Android Studio as a Gradle project.
- Use JDK 17, Android SDK Platform 35, Android SDK Build Tools 35.0.0, and Gradle 8.9 (Android Gradle plugin 8.7.3). An internet connection is required to obtain dependencies. This archive does not include the Gradle wrapper binary; configure Android Studio to use a locally installed Gradle 8.9 distribution, or install Gradle 8.9 and run `gradle wrapper --gradle-version 8.9` in the project directory first.
- Once sync succeeds, select **Build > Generate App Bundles or APKs > Generate APKs** (older Studio: **Build > Build Bundle(s) / APK(s) > Build APK(s)**).
- Alternatively, run `gradle :app:assembleDebug :app:lintDebug` with Gradle 8.9 on PATH. APK: `app/build/outputs/apk/debug/app-debug.apk`.
- For production, use Android Studio's **Generate Signed App Bundle or APK** option and a private release keystore that you control. Never commit the key or passwords. The default release is not signed; Google Play distribution generally uses a signed AAB and has additional policy requirements.

## Backend configuration

Default origin: `https://freewalkie.agrakur.com` (from the supplied project's `.env.example`). It is compiled into `app/build.gradle` as `BuildConfig.SERVER`. If you deployed on another HTTPS hostname, edit that value (no trailing slash), and rebuild. Your server's `PUBLIC_ORIGIN` must exactly match. No modifications to the supplied Node server should be needed. Do not put Cloudflare TURN keys or the TURN shared secret into the Android app. It receives temporary TURN credentials from `/api/enter` just like the existing website.

The native client uses `/api/enter`, `/api/events` (SSE), `/api/action`, and `/api/signal`, matching the server's role, session, and epoch protocol. It uses audio-only native WebRTC Unified Plan with one audio transceiver per peer, matching offerer selection and relay settings. Bearer tokens are held only in memory, and HTTP is blocked. There is no recording or analytics feature. Server operators still receive connection metadata, and peer identities are not independently authenticated; this is not a claim of absolute anonymity or independently verified end-to-end identity security.

## Background behavior and permissions

Minimum Android 8.0 (API 26); target Android 15 (API 35). The app starts a foreground service while the activity is visible. Android may ask for microphone and notification permissions. If microphone permission is denied, the room can still be entered for listening; grant the permission from the foreground activity before speaking. A persistent notification offers Leave and, while speaking, Mute. No auto-start on boot. A partial CPU wake lock is held only for an active room (bounded at 12 hours). Android may still suspend networking or kill the process due to OEM battery policies, force stop, or system conditions; the app does not silently rejoin or reopen its microphone after reconnecting. The existing backend expires disconnected sessions after approximately 45 seconds and rooms after 12 hours. If the server restarts or the owner leaves with no co-host, the room can end. Network reconnect is attempted only while the original token remains valid.

## Device acceptance checklist (not yet executed)

- Create a room on Android and join from the existing website using the room code; reverse the direction. Confirm two-way audio after host promotion; test both Wi-Fi and mobile data with relay-only mode enabled.
- Add multiple listeners and a co-host, test request/cancel, promotion, demotion, mute, remove, lock/unlock, owner transfer and end room.
- Verify the mic is off initially; tap/hold/release and cancel/scroll/home during hold must mute. Test Android's microphone privacy switch and denied permissions.
- Minimize, lock the screen, and wait several minutes on two phones; test receiving and an already-active tap-mode microphone. Test notification mute/leave and battery saver behavior.
- Change network from Wi-Fi to cellular, test SSE reconnect and that the microphone remains off afterward. Test expired tokens, server restart and TURN failure.
- Test volume, echo, speaker routing, audio interruptions and wired/Bluetooth devices (dedicated Bluetooth routing UI not implemented). Check small and large screen sizes and font scaling.
- Test on Android 8, 12, 14, 15 and a recent 16 device before public release. Build and run Android lint, review dependencies, verify the APK signature, and validate release signing before distribution.
