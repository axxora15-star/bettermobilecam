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
- **Extract DNGs.** Wi-Fi button -> *Extract DNGs from .acraw*. Pick the .acraw, then pick the destination folder (asked every time). A progress bar shows how many frames are done.
- **PC link (USB cable only).** Wi-Fi button -> *Start PC link*. Connect the phone to the PC with a USB cable (Developer options -> USB debugging on), open **AstroCam PC Link** (the .exe, or the .html) and type the PIN. The phone server only listens on the phone's loopback address, so it is reachable through the cable and not over Wi-Fi. Adds the INTERNET permission (only used while the link is on).
- `app/src/main/java/com/astrocam/app/Link.kt` the .acraw format + the small PC-link server

## Version 1.1 changes

- The idle live preview is locked to a 0.4 s exposure (ISO and focus still apply). While recording or taking a photo the screen shows the real exposure you set.
- RAW photo / RAW video: the preview now comes from the same exposure as the RAW frame, so it no longer freezes or glitches.
- Extracting DNGs asks for the output folder each time and shows frame-by-frame progress.
- PC link works over the USB cable (adb forward) instead of Wi-Fi.

## Version 1.2: Crop mode

- Shutter-row chip **Crop**: Full, Free, 1:1, 4:3, 3:4, 16:9, 9:16. A box appears on the viewfinder: drag it to move, drag a corner to resize.
- Works for photos, stacked video and **RAW**. A cropped DNG / .acraw frame contains only the chosen area (smaller files, faster writing).
- While recording / capturing, the screen shows the cropped area at the exposure you set.
- Crop edges are snapped to the sensor grid (position even, size a multiple of 16) so the Bayer pattern and the video encoder stay happy.
- Cropped RAW frames are written by `CropDng.kt` (Android's DngCreator refuses images smaller than the sensor). They contain the colour matrices, black/white level and white balance, but not the lens-shading map, so a little vignetting may remain. With Crop = Full the normal DngCreator path is used, unchanged.
- Fixes: a RAW frame that is dropped because the phone is busy is now reported instead of silently lost; RAW preview during recording (v1.1) shares the same crop.

## Version 1.6: safer Live stacking

- **Changing mode no longer stops stacking.** Night sky / Classic (and leaving the app) now PAUSE stacking by themselves and keep the stack. Open Live stacking again and press *Resume stacking*.
- **Warnings before anything that would end or erase the stack**: Stop, Start (over an old stack), New base image, Reset stack, changing the exposure, changing "Output selected area only", loading a session, and the Android Back button. If you continue, a FITS backup (`stack_backup_<date>.fits`) is saved to your save folder first.
- **Sessions.** *Save session* stores the stack inside the app; *Sessions…* lists, loads and deletes them, so you can carry on another night. A session is also autosaved when you leave the app/mode and every 10 minutes while stacking, and is offered again if the phone closes the app.
- **Auto-pause on every phone.** Besides the Android "app left" signal, the stacker pauses itself if frames stop arriving for a long time, and a hiccup pauses instead of stopping.
- **More exposures:** 1/1000, 1/500, 1/250, 1/125, 1/100, 1/60, 1/30, 1/15, 1/8, 1/4 s, the old 0.4 to 32 s, plus 60 s and 120 s.
- **DSO guide:** the cyan "PUT DSO HERE" circle is now computed inside the eyepiece circle / rectangle you chose with area select (or the whole view if none), and so are the "time left" and "recentre" warnings.
