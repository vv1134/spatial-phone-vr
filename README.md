# SpatialPhone VR

Mixed-reality (AR + Stereo VR) spatial workspace for Android phones inside a VR Box with rear-camera passthrough.

## Features
- **Live Camera Passthrough + VR Box Stereo Mode**: Side-by-side stereoscopic 3D view with adjustable eye distance (IPD) and instant toggle to **Mono AR Test Mode**.
- **6DoF World Anchoring (ARCore) + Gyro 3DoF Fallback**: Place windows anywhere in your room — turn away and look back and they remain anchored in space. Works on both ARCore devices and non-ARCore phones (via Camera2 + Rotation Vector gyroscope).
- **Zero-Permission Giant YouTube & Browser Screens**: Uses private `VirtualDisplay` + `Presentation` hardware composition so HTML5 YouTube video plays smoothly inside curved or flat 3D cinema screens up to 4.8m wide.
- **Native Android Apps via Shizuku**: Enable Shizuku to spawn real installed Android apps (WhatsApp, Play Store apps, native YouTube, etc.) onto floating 3D `VirtualDisplay` windows with live touch, scroll, back, and text injection.
- **3 Input Modes**:
  1. **Camera Hand Tracking** (MediaPipe Hands — aim with index finger, pinch thumb + index to click/drag/resize).
  2. **Bluetooth Mouse / Keyboard / VR Remote** (supports Android Pointer Capture in VR Box mode, scroll wheel, right-click back, and full keyboard typing).
  3. **Head Gaze + Hardware Trigger** (`Volume Up` / Cardboard screen touch clicks where you look; `Volume Down` toggles VR Setup overlay).
- **Floating 3D VR Keyboard & Spatial Dock**: Type inside YouTube or native apps directly inside the headset.

## Building the APK with GitHub Actions (No PC / Android Studio needed)
1. Push this project to a GitHub repository (`main` or `master` branch).
2. Open the **Actions** tab in your GitHub repository — the workflow `.github/workflows/build-apk.yml` will automatically:
   - Download Google's `hand_landmarker.task` MediaPipe model into `app/src/main/assets/`.
   - Run unit tests (`gradle testDebugUnitTest`).
   - Build `SpatialPhoneVR-debug.apk` (`gradle assembleDebug`).
3. Download the **`SpatialPhoneVR-debug-apk`** artifact from the completed workflow run and install it on your Android phone.

## Using Shizuku for Native Android Apps
1. Install and start **Shizuku** (via Wireless Debugging on Android 11+).
2. Open **SpatialPhone VR** -> tap **Connect Shizuku** -> allow permission.
3. Open **All Apps** in the floating 3D dock and tap any installed Android app to open it as a floating virtual phone in 3D space.
