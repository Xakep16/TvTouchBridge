[Русский](README.md) | **English**

# TV Touch Bridge

A universal Android app (**single APK** for both TV and phone) that turns your smartphone into a full touchscreen or touchpad for controlling touch-only apps on Android TV.

## Features

- **Single APK with remembered role**: on first launch you choose either **TV (Server)** or **Phone (Client)** — the choice is saved and opened automatically on subsequent launches. You can reset/change the role at any time: on TV via the **Default mode on launch** card, and on phone via the **Switch role** button. Android TV Leanback launcher is supported.
- **Two control modes on the phone**:
  - **TV Screen (Video + Touch)**: hardware-accelerated TV screen mirroring (`MediaProjection` + `VirtualDisplay` + `MediaCodec H.264`) with proper aspect-ratio preservation (automatic `fit-center` letterbox/pillarbox without stretching across the phone screen) and accurate touch mapping. Supports taps, long presses, swipes, dragging, and multi-touch.
  - **Touchpad (Cursor)**: relative cursor control without needing a video stream. 1 finger — move cursor, tap — click, hold in place — long click (fires immediately while holding), 2 fingers — smooth 2D scrolling (up/down and left/right) with gentle axis locking. Works with both **Shizuku** and **AccessibilityService**.
- **Live TV-to-phone audio streaming**: separate audio stream (`AudioPlaybackCaptureConfiguration`, 48 kHz PCM 16-bit stereo with mono fallback) on port `45203`. Toggled via the **`🔇 Звук` / `🔊 Звук`** button on the bottom toolbar (off by default to prevent echo when next to the TV).
- **Collapsible bottom toolbar**: **`Скрыть ▾`** hides the bottom toolbar for unobstructed viewing, and a translucent **`◀ Панель`** button on the right edge brings it back.
- **Favorite / trusted phones (PIN-less reconnect)**: add a connected phone to favorites in 1 click using the **`☆ В избранное`** button right next to the PIN code on the TV screen. Trusted devices (identified by a persistent `deviceId`) connect without a PIN even after the PIN is regenerated.
- **TV auto-start and auto-stream**:
  - `BootReceiver` automatically starts the TV server in the background on boot (**Auto-start with TV** toggle).
  - The **Auto-stream when phone connects** card automatically requests screen capture as soon as a phone connects.
  - When **Shizuku** is available, a 1-click card grants `PROJECT_MEDIA allow` (for starting capture without the system dialog on supported firmwares).
- **Two touch-injection backends on TV**:
  - **Shizuku** (recommended for Android TV, via `UserService` + `IInputInjector.aidl`): native `MotionEvent` injection (including smooth interpolated swipes and `longPress`) via `InputManager.injectInputEvent`, with `input tap/swipe/keyevent` fallback.
  - **AccessibilityService** (no root or ADB required): `dispatchGesture()` for taps, real-time long presses, swipes, and multi-touch gestures, global actions (`Back`, `Home`, `Recents`), and floating cursor overlay.
  - **Auto** mode strictly uses one active backend (Shizuku → Accessibility) without mixing gestures or triggering phantom clicks. Input runs on a dedicated single-thread `inputExecutor` so `PING/PONG` never stalls.
- **Local network auto-discovery**: `NsdManager` (mDNS `_tvtouchbridge._tcp.`, supporting `ServiceInfoCallback` and `hostAddresses` on Android 14+ with legacy fallback) plus manual IP entry.
- **Camera cutout support**: handles `systemBars() | displayCutout()` insets properly for enforced edge-to-edge on Android 15+.
- **Extra tools**: keyboard/text input forwarding to TV, `Back`, `Home`, `Recents` (`KEYCODE_APP_SWITCH` / `GLOBAL_ACTION_RECENTS`), `Vol −/+`, ping and active backend indicator.

## Building in Android Studio

1. Open the `TvTouchBridge` folder in **Android Studio** (**JDK 21**, **Gradle 9.9.3**, **AGP 9.5.3**, built-in Kotlin, `compileSdk = 37`, `targetSdk = 37`, `minSdk = 26`).
2. Wait for Gradle Sync to finish.
3. Build the APK: **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
4. Install the same APK on both your **Android TV** and **smartphone** (must be on the same Wi-Fi / LAN network).

## TV Setup

1. Launch **TV Touch Bridge** → select **TV (Server)** (the choice will be remembered).
2. Press **Start server** (opens TCP ports `45201` control, `45202` video, `45203` audio, and mDNS advertisement).
3. **Recommended (Shizuku):** start **Shizuku** on the TV, tap the **Shizuku** card in the app, and grant permission. Optionally tap **Screen capture without dialog (Shizuku PROJECT_MEDIA)**. *(When using Shizuku, it is recommended to leave the Accessibility Service disabled.)*
4. **Alternative without root/ADB (AccessibilityService):** open the **AccessibilityService** card and enable **TV Touch Bridge — Touch Input**.
5. Press **Enable screen streaming (H.264)** (and grant `RECORD_AUDIO` if prompted to enable internal audio streaming).

## Phone Connection

1. Launch **TV Touch Bridge** → select **Phone (Client)** (the choice will be remembered).
2. Tap your TV in the mDNS discovery list (or enter the IP address shown on the TV screen).
3. Enter the 4-digit PIN displayed on the TV. To skip the PIN in the future, tap **`☆ В избранное`** on the TV.
4. Switch between **TV Screen** and **Touchpad**, toggle **Audio** when needed, and collapse the bottom toolbar with **`Скрыть ▾`**.

## Known Android Limitations

- **DRM-protected streaming apps** (Kinopoisk, Netflix, Wink, Okko, Ivi, etc.) protect their video layer with `FLAG_SECURE` / Widevine — `MediaProjection` captures a black screen instead of video (while UI overlays remain visible). The same apps often block audio capture (`ALLOW_CAPTURE_BY_NONE`). This is enforced by Android and cannot be bypassed by regular apps (including Shizuku).
- **`AccessibilityService` on some Android TV firmwares** can introduce launcher lag and trigger false long-presses on the physical remote even without subscribing to events. `accessibility_service_config.xml` is stripped down to the bare minimum (`canRetrieveWindowContent="false"`, empty `eventTypes`), and leaving it disabled when using Shizuku is recommended.
- On Android 14+, the system requires confirming the `MediaProjection` consent dialog for each new streaming session.

## Project Structure

```text
app/src/main/
├── aidl/com/tvtouchbridge/shizuku/IInputInjector.aidl
├── java/com/tvtouchbridge/
│   ├── TvTouchApp.kt
│   ├── MainActivity.kt
│   ├── protocol/Protocol.kt
│   ├── network/
│   │   ├── NetworkUtils.kt
│   │   └── NsdHelper.kt
│   ├── shizuku/InputInjectorUserService.kt
│   ├── server/
│   │   ├── BootReceiver.kt
│   │   ├── TvServerActivity.kt
│   │   ├── TvServerService.kt
│   │   ├── ScreenCaptureEncoder.kt
│   │   ├── AudioCaptureStreamer.kt
│   │   ├── TouchAccessibilityService.kt
│   │   ├── ShizukuInputController.kt
│   │   └── InputDispatcher.kt
│   └── client/
│       ├── PhoneClientActivity.kt
│       ├── RemoteControlActivity.kt
│       ├── H264VideoDecoder.kt
│       └── PcmAudioPlayer.kt
└── res/
```

## Changelog

- Upgraded build setup to **Gradle 9.9.3**, **AGP 9.5.3**, built-in Kotlin, and `compileSdk`/`targetSdk = 37`.
- Fixed `IInputInjector.aidl` compilation error by adding explicit transaction IDs (`= 1..7`, `destroy = 16777114`).
- Updated `NsdHelper` for API 34+ (`ServiceInfoCallback` and `hostAddresses`, with legacy fallback and zero deprecation warnings).
- Fixed single tap vs long press in `TouchAccessibilityService` (replaced the `16 ms continuing stroke` timeout) and added a real-time long-press timer in touchpad mode.
- Overhauled two-finger touchpad scrolling: added horizontal scrolling (`scrollX`), smooth accumulated swipe chunks, and scaling for TV resolutions (including 4K).
- Fixed input lag, phantom clicks, and high ping: stopped mixing Shizuku and AccessibilityService on the same gesture, moved input injection to a dedicated `inputExecutor`, switched Shizuku `injectSwipe` to native `InputManager`, stripped `accessibility_service_config.xml`, and throttled cursor overlay updates.
- Enabled touchpad mode to work with Shizuku alone (including native `longPress`).
- Added aspect-ratio preservation (`fit-center`) for the video stream on the phone.
- Added collapsible bottom toolbar (`Скрыть ▾`) and floating side restore button (`◀ Панель`).
- Fixed text overlapping the punch-hole camera cutout in `PhoneClientActivity` and `MainActivity` (`systemBars() | displayCutout()`).
- Added TV server auto-start on boot (`BootReceiver`), automatic screen-capture request on phone connect, and 1-click `PROJECT_MEDIA allow` grant via Shizuku.
- Added favorite/trusted phones (PIN-less reconnect even after PIN rotation) with a quick **`☆ В избранное`** button at the top of the TV screen.
- Added live TV-to-phone audio streaming (`AudioCaptureStreamer` + `PcmAudioPlayer`, port `45203`).
- Added remembered default role (`tv` / `phone`) after first launch with a reset option on both TV and phone screens.

## Security Notes

- Connections are protected by a **4-digit PIN code** (displayed on the TV screen; can be regenerated via **New PIN**).
- Trusted devices authenticate via a persistent `deviceId` (UUID); the favorites list is managed on the TV screen.
- After authentication, the TV issues a one-time `sessionToken` verified on both the video (`45202`) and audio (`45203`) channels.
- Intended for use on a **trusted home LAN**. Video, audio, and control packets are sent without TLS encryption to minimize latency.
