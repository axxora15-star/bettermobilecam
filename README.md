# AstroCam Dual-Mode APK (Real Night-Sky Exposure + Classic Frame-Blend)

## Two Switchable Capture Engines Inside One App
Right below the top header, you can tap between two engines anytime:
1. **🌌 Real Night-Sky (Hardware):**
   - Uses Android's native **Camera2 API** (`SENSOR_EXPOSURE_TIME`, `SENSOR_SENSITIVITY`, `LENS_FOCUS_DISTANCE = 0.0f`) with 32-bit linear light accumulation, dark-sky haze subtraction, and starlight gain for real astrophotography.
   - Compiles frames into an H.264 `.mp4` via Android's `MediaCodec` + `MediaMuxer`.
2. **⚡ Classic Frame-Blend (Fast):**
   - Uses the original real-time video stream averaging + peak trail blend mode from earlier versions, upgraded so both single frames and compiled videos save directly into your selected Android folder.

## Startup Setup & Direct Folder Saving
- On launch, the setup screen prompts you to **Select Save Folder** (via Android's native folder picker) and **Allow Camera Access**.
- Both engines save `.jpg` frames and compiled video files directly into your chosen folder.

## How to Build the APK on GitHub
1. Extract this ZIP file.
2. Upload all extracted files and folders (including `.github/workflows/build-apk.yml`) to a GitHub repository.
3. Go to the **Actions** tab, wait for **Build AstroCam Dual-Mode APK** to finish, and download **AstroCam-DualExp-Debug-APK** from **Artifacts**.
