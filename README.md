# BridgeTalk Native Android Project

Real-time bidirectional voice interpreter with native Android hardware audio pin-routing:
- Smartphone Built-in Mic -> Russian speech -> Bluetooth Headphones
- Bluetooth Headset Mic (Russian) -> Selected language -> Smartphone Built-in Speaker

Pre-configured backend WebSocket URL:
`wss://localhost:3000/ws/translate`

## Build APK in Android Studio
1. Open the `BridgeTalk-Android` folder in Android Studio (Ladybug or newer).
2. Let Gradle sync, then select **Build -> Build Bundle(s) / APK(s) -> Build APK(s)**.
3. Install `app/build/outputs/apk/debug/app-debug.apk` on your smartphone.

## Or Build Automatically with GitHub Actions
Push this folder to a GitHub repository. The included `.github/workflows/build-apk.yml` workflow compiles `app-debug.apk` and publishes it as a downloadable artifact.
