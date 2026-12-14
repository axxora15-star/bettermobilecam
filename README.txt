AstroCam APK project (Capacitor)

BUILD WITHOUT A PC SETUP (GitHub):
 1. Make a free GitHub account, create a new repository.
 2. Upload ALL files from this folder (including the hidden .github folder).
 3. Open the "Actions" tab -> "Build APK" -> wait ~5-8 min.
 4. Open the finished run -> Artifacts -> AstroCam-debug-apk -> unzip -> app-debug.apk.
 5. Copy to phone, tap to install (allow "install unknown apps").

BUILD WITH ANDROID STUDIO:
 npm install && npx cap sync android && npx cap open android
 then Build > Build APK(s).

Edit the app UI in www/index.html, then re-run "npx cap sync android".
Photos save to Pictures/AstroCam, videos to Movies/AstroCam.
