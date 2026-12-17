# AstroCam PC Link

Pulls photos, videos and RAW (.acraw) files from the AstroCam phone app **over a USB cable**.

## Get the Windows EXE and the HTML (no tools needed)
1. Push this whole folder to a GitHub repo (include the hidden `.github` folder).
2. Open the repo's **Actions** tab -> **Build Windows EXE** (runs on every push, or press *Run workflow*).
3. When green, download the artifacts:
   - **AstroCam-PC-Link-exe** -> `AstroCam-PC-Link.exe` (portable, adb is bundled inside)
   - **AstroCam-PC-Link-html** -> `astrocam-pc-link.html`, `usb-connect.bat`, adb files

## Using it
1. Phone: Settings -> Developer options -> **USB debugging** ON. Plug in the cable, accept "Allow USB debugging".
2. Phone: AstroCam -> Wi-Fi button -> **Start PC link** (shows a PIN).
3. PC: open **AstroCam PC Link.exe**, wait for the green "connected by USB" line, type the PIN.
   (HTML version: double-click `usb-connect.bat` first, then open the .html in Chrome/Edge, type the PIN, Connect.)
4. **Extract N DNGs...** asks for the destination folder every time and shows a frame-by-frame progress bar.

The phone only listens on its loopback address, so the link works through the cable and not over Wi-Fi.

## Live stacking (PC only)
1. Connect as above and keep AstroCam open on the phone, on a tripod, camera running.
2. Press **Start live stacking**. The app takes one base image and waits.
3. Tweak it: **Select eyepiece area** (drag from the centre to the edge), set the **Star threshold**, **Mark star** for missed stars, **Eraser** for wrong circles. At least 5 stars are needed.
4. Press **Start stacking**. On the live preview, green circles are base stars that were found and red dashed ones were missed. The log shows what happened to every frame.
5. Save as FITS, XISF, TIFF (16-bit or 32-bit float), all unstretched, or PNG/JPEG as shown on screen.

**New base image** repeats steps 2 to 4 and clears the stack (save first). Changing the exposure does the same. **Reset stack** restarts from the current base image.

Uses the phone's preview stream (up to about 1 MP, 8-bit, sent uncompressed), not full-resolution RAW.
Manual tracking: you can re-aim between frames. The orange box follows the chosen sky; keep it in view. HTML version: keep `live.js` next to the `.html`.

### RAW, pause and recentring
- Frames are linear RAW (2x2 Bayer cell = one pixel) when the phone supports it; the status line shows RAW or preview.
- Exposure slider: 0.4 to 32 s (limited by the phone's sensor; the status line shows the real value).
- Click the preview to mark the DSO. After about 12 s the drift is measured, a blue target shows where to put it, and an alert sounds before it leaves.
- Pause stacking while recentring, then Resume.
