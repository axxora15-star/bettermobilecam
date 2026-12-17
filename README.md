# AstroCam

One repo, two apps:

- `phone-app/` – Android app (builds an APK)
- `pc-link/`   – Windows PC Link (builds an EXE)

## Build both from GitHub
1. Open the **Actions** tab → **Build AstroCam (EXE + APK)**
2. Click **Run workflow**, tick/untick *Build Windows EXE* and *Build Android APK*, press the green button
3. When finished, open the run and download from **Artifacts**:
   - `AstroCam-debug-apk` → the APK
   - `AstroCam-PC-Link-exe` → the EXE
   - `AstroCam-PC-Link-html` → standalone HTML version

It also builds automatically every time you push/upload files.

See `phone-app/README.md` and `pc-link/README.md` for app details.
