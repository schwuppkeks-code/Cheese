# CheeseVR — Android Room Scanner & Miniature 3D Explorer

A lightweight, self-contained Android room-scanning and miniature 3D exploration prototype designed to run smoothly on **Samsung Galaxy A17 (4G & 5G)** as well as modern **Android 15–17** devices — **no ARCore certification required** and **no paid API keys required**.

## Features Built for This Dummy Test

1. **Mark Red Exit Gates First**
   - Point at doorways/hallways and drag (or tap 2 endpoints) across an exit to anchor a pulsing crimson **RED exit barrier line** in 3D room space.
   - Anchored using live fused orientation (`ROTATION_VECTOR` → `GAME_ROTATION_VECTOR` → `ACCELEROMETER + MAGNETIC_FIELD` fallback for phones without a gyroscope).

2. **Start Video Scan + Live Blue VR Guardian Lines + 100% Load Bar**
   - Tap **`START VIDEO SCAN`** to begin recording video (via CameraX `VideoCapture` saved to `Movies/CheeseVR`, with graceful automatic fallback to live-analysis mode on devices with strict Camera2 surface limits).
   - Pure-Kotlin real-time Sobel edge & floor-seam analyzer draws electric **BLUE wireframe lines** tracing wall corners, floor baseboards, ceiling seams, and furniture contours, alongside a perspective-projected **VR Guardian safety floor grid**.
   - Top **load bar (`0% -> 100%`)** fills as 36 azimuth sectors × 3 vertical bands (walls, floor, ceiling) are scanned. A translucent corner **2D radar floorplan** shows live predicted shape, red exits, and player cone.

3. **Tap the Room -> AI Room Guess**
   - Once scanning finishes (at 100%, or via `FINISH SCAN` once >= 15% for quick tests), the room opens in interactive **3D Dollhouse Orbit** mode.
   - **Tap the 3D room** to fire a radial scan wave and run the **On-Device AI Room Classifier** (offline, analyzing real keyframe colors, warmth, edge density, detected furniture geometry, window light, area/aspect ratio, and marked exits).
   - Optionally tap the **`AI`** button on the start screen to add a local **Gemini API key** (`gemini-2.5-flash`) for multimodal cloud room naming.

4. **First-Person Miniature Walk + AI Minecraft-Style Predictive Completion**
   - Toggle **`1st Person`** to walk around inside your room with a virtual left thumbstick, drag-to-look, and **`JUMP`** button (you can even hop on top of furniture blocks!).
   - Cycle player scale: **`Human 1.0x`** -> **`Kid 0.5x`** -> **`Toy 0.25x`** -> **`Ant 0.12x`** (tiny eye height `0.19m`!).
   - Toggle **`AI Predict ON/OFF`** to reveal/hide **Minecraft-style translucent voxel blocks** filling unseen wall corners, floor gaps, ceiling gaps, backsides of furniture, and room-type-aware predicted items (updated dynamically after AI guesses the room type!).
   - Toggle visual style: **`Hybrid`** (colored + blue VR lines) / **`VR Wire`** (dark void + glowing grid) / **`Solid`**.

## Quick Test Without Moving Around

Tap **`Demo`** in the top-right corner of the camera screen to immediately jump into a sample bedroom featuring a red exit door, a blind corner filled with AI-predicted Minecraft voxels, furniture blocks, AI room guessing, and tiny first-person walking.

## Build Requirements & Targets

- `minSdk = 26` (Android 8.0+)
- `compileSdk = 35`, `targetSdk = 35` (sideloads and runs cleanly on Android 15, 16, and 17 as well as Galaxy A17 4G/5G)
- Uncompressed native packaging (`useLegacyPackaging = false`) for 16 KB page-size compatibility
- Pure Kotlin + AndroidX CameraX + OpenGL ES 2.0 (lightweight APK)

```bash
gradle testDebugUnitTest assembleDebug
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk`
