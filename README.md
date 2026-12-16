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
