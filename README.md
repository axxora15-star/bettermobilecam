# AstroCam

Night-sky camera app: real long exposures (Camera2), star trails, time-lapse video, plus a Classic frame-blend mode.

## Build the APK on GitHub (no Android Studio needed)

1. Push this whole folder to a GitHub repository (the `.github` folder must be included; it is hidden on some systems, so check it uploaded).
2. Open the repo's **Actions** tab. The **Build APK** workflow runs on every push (or press *Run workflow*).
3. When it turns green, open the run and download **AstroCam-debug-apk** under *Artifacts*. Unzip it and install `app-debug.apk` on your phone.

## What the app does

- Asks for **Camera** permission when it opens (and again from the setup screen if you denied it).
- Night sky mode drives the sensor shutter itself, stacks sub-frames and shows a live countdown. Tap the shutter again to cancel.
- Every exposure has a watchdog, so the UI can no longer hang waiting for the camera.
- Photos and videos save to the folder you pick, or to Pictures/AstroCam and Movies/AstroCam if you skip the folder.

## Layout

- `app/src/main/assets/index.html` the whole UI
- `app/src/main/java/com/astrocam/app/CameraEngine.kt` Camera2 long exposure + stacking
- `app/src/main/java/com/astrocam/app/MainActivity.kt` WebView, permissions, JS bridge
- `app/src/main/java/com/astrocam/app/VideoEncoder.kt` JPEG frames to MP4
- `app/src/main/java/com/astrocam/app/Storage.kt` folder / MediaStore saving

## New in this version

- **No gap between video exposures.** The next exposure is queued before the previous one is processed, and stacking/saving runs on a background thread.
- **Raw (DNG).** Shutter chip -> *Raw*: `DNG` saves .dng photos and DNG-folder videos; `DNG video (.acraw)` packs a raw video into one file. Needs a phone whose camera reports RAW capability.
- **Extract DNGs.** Wi-Fi button -> *Extract DNGs from .acraw* splits an .acraw into DNG files inside your save folder.
- **PC link.** Wi-Fi button -> *Start PC link*, then open `astrocam-pc-link.html` on a laptop on the same Wi-Fi. Adds the INTERNET permission (only used while the link is on).
- `app/src/main/java/com/astrocam/app/Link.kt` the .acraw format + the small PC-link server
