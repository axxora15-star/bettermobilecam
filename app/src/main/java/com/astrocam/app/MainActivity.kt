package com.astrocam.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Base64
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private lateinit var engine: CameraEngine

    /** null = the UI has not asked for the camera; otherwise true = front, false = back. */
    @Volatile private var wantFront: Boolean? = null
    @Volatile private var pendingStartFront: Boolean? = null
    private var pendingWebRequest: PermissionRequest? = null
    private val previewBusy = AtomicBoolean(false)
    private var openSave: Storage.OpenFile? = null
    private val link by lazy { LinkServer(applicationContext) }

    /** The .acraw the person picked; the output folder is asked for EVERY time before extracting. */
    private var pendingAcraw: android.net.Uri? = null

    private val extractFolderLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { dest ->
            val src = pendingAcraw
            pendingAcraw = null
            if (src == null) return@registerForActivityResult
            if (dest == null) {
                js("window.onExtractDone && window.onExtractDone('CANCEL: No folder chosen.')")
                return@registerForActivityResult
            }
            Thread {
                val msg = try {
                    "OK: " + Acraw.extractTo(applicationContext, src, dest) { done, total ->
                        js("window.onExtractProgress && window.onExtractProgress($done,$total)")
                    }
                } catch (e: Throwable) {
                    "ERROR: " + e.message
                }
                js("window.onExtractDone && window.onExtractDone(" + JSONObject.quote(msg) + ")")
            }.start()
        }

    private val acrawLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                pendingAcraw = uri
                js("window.onExtractStage && window.onExtractStage('folder')")
                extractFolderLauncher.launch(null)
            } else {
                js("window.onExtractDone && window.onExtractDone('CANCEL: No file chosen.')")
            }
        }

    private fun linkInfo(): String =
        JSONObject().put("running", link.running).put("port", link.port).put("pin", link.pin).toString()

    private val camPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            js("window.onCameraPermissionResult && window.onCameraPermissionResult(" + granted + ")")
            val pending = pendingStartFront
            pendingStartFront = null
            if (granted && pending != null) engine.start(pending)
            val web = pendingWebRequest
            pendingWebRequest = null
            if (web != null) {
                if (granted) web.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) else web.deny()
            }
        }

    private val folderLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                } catch (_: Exception) { }
                Storage.saveTreeUri(this, uri)
                val name = Storage.folderName(this) ?: "Selected folder"
                js("window.onAndroidFolderSelected(" + JSONObject.quote(name) + ")")
            }
        }

    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun js(code: String) {
        runOnUiThread { webView.evaluateJavascript(code, null) }
    }

    private val camCallbacks = object : CameraEngine.Callbacks {
        override fun onReady(info: JSONObject) {
            js("window.onNativeCameraReady($info)")
        }

        override fun onError(msg: String) {
            js("window.onNativeCameraError(" + JSONObject.quote(msg) + ")")
        }

        override fun onPreview(b64: String, capture: Boolean) {
            if (!previewBusy.compareAndSet(false, true)) return
            runOnUiThread {
                webView.evaluateJavascript("window.onNativePreviewFrame && window.onNativePreviewFrame('$b64',$capture)") {
                    previewBusy.set(false)
                }
            }
        }

        override fun onExposureStart(totalSec: Double, subSec: Double, n: Int) {
            js("window.onNativeExposureStart && window.onNativeExposureStart($totalSec,$subSec,$n)")
        }

        override fun onSubFrameInfo(realExpSec: Double, iso: Int, idx: Int, total: Int) {
            js("window.onSubFrameHardwareInfo($realExpSec,$iso,$idx,$total)")
        }

        override fun onProgress(b64: String, pct: Int, idx: Int, total: Int) {
            js("window.onNativeExposureProgress('$b64',$pct,$idx,$total)")
        }

        override fun onExposureDone(frameCount: Int, w: Int, h: Int) {
            js("window.onNativeExposureComplete($frameCount,$w,$h)")
        }

        override fun onCancelled() {
            js("window.onNativeExposureCancelled && window.onNativeExposureCancelled()")
        }
    }

    /** The on-phone stacker asks for frames exactly as the PC app does. Runs off the UI thread and may wait. */
    private fun liveResponse(u: android.net.Uri): WebResourceResponse {
        val data = engine.liveFrame(
            u.getQueryParameter("after")?.toIntOrNull() ?: 0,
            u.getQueryParameter("exp")?.toDoubleOrNull() ?: 0.5
        )
        return WebResourceResponse(
            "application/octet-stream", null, if (data == null) 204 else 200, if (data == null) "No Content" else "OK",
            mapOf("Cache-Control" to "no-store"), java.io.ByteArrayInputStream(data ?: ByteArray(0))
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        engine = CameraEngine(applicationContext, camCallbacks)

        webView = WebView(this)
        setContentView(webView)
        WebView.setWebContentsDebuggingEnabled(true)

        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.cacheMode = WebSettings.LOAD_DEFAULT
        webView.setBackgroundColor(0xFF050608.toInt())
        webView.overScrollMode = WebView.OVER_SCROLL_NEVER

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url
                if (u.host == "appassets.androidplatform.net" && u.path == "/live") return liveResponse(u)
                return loader.shouldInterceptRequest(u)
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            // used by the "Classic" engine (getUserMedia inside the WebView)
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val wantsCam = request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                    if (!wantsCam) {
                        request.deny()
                    } else if (hasCameraPermission()) {
                        request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                    } else {
                        pendingWebRequest = request
                        camPermLauncher.launch(Manifest.permission.CAMERA)
                    }
                }
            }
        }
        webView.addJavascriptInterface(Bridge(), "AndroidBridge")
        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html")

        // Ask for the camera as soon as the app opens
        if (!hasCameraPermission()) camPermLauncher.launch(Manifest.permission.CAMERA)
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        val front = wantFront
        if (front != null && hasCameraPermission()) engine.start(front)
    }

    override fun onPause() {
        engine.stop()
        webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        link.stop()
        engine.shutdown()
        webView.destroy()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------------
    // JS <-> native bridge. These methods are called from a WebView background thread.
    // ---------------------------------------------------------------------------------
    inner class Bridge {

        @JavascriptInterface
        fun hasCameraPermission(): Boolean = this@MainActivity.hasCameraPermission()

        @JavascriptInterface
        fun requestCameraPermission() {
            runOnUiThread {
                if (this@MainActivity.hasCameraPermission()) {
                    js("window.onCameraPermissionResult && window.onCameraPermissionResult(true)")
                } else {
                    camPermLauncher.launch(Manifest.permission.CAMERA)
                }
            }
        }

        @JavascriptInterface
        fun startNativeCamera(front: Boolean) {
            wantFront = front
            if (this@MainActivity.hasCameraPermission()) {
                engine.start(front)
            } else {
                pendingStartFront = front
                runOnUiThread { camPermLauncher.launch(Manifest.permission.CAMERA) }
            }
        }

        @JavascriptInterface
        fun openAppSettings() {
            runOnUiThread {
                val i = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                i.data = android.net.Uri.parse("package:" + packageName)
                startActivity(i)
            }
        }

        @JavascriptInterface
        fun stopNativeCamera() {
            wantFront = null
            engine.stop()
        }

        @JavascriptInterface
        fun updateAstroParams(expSec: Double, iso: Double, focus: Double, mode: String, black: Double, stretch: Double) {
            engine.updateParams(expSec, iso.toInt(), focus, mode, black, stretch)
        }

        @JavascriptInterface
        fun setCrop(u0: Double, v0: Double, u1: Double, v1: Double) {
            engine.setCrop(u0.toFloat(), v0.toFloat(), u1.toFloat(), v1.toFloat())
        }

        @JavascriptInterface
        fun captureSingleLongExposure() {
            engine.capturePhoto()
        }

        @JavascriptInterface
        fun setRawFormat(f: String) {
            engine.setRawFormat(f)
        }

        @JavascriptInterface
        fun getLinkInfo(): String = linkInfo()

        @JavascriptInterface
        fun startLink(): String {
            link.liveSource = { after, exp -> engine.liveFrame(after, exp) }
            link.start()
            return linkInfo()
        }

        @JavascriptInterface
        fun stopLink(): String {
            link.stop()
            return linkInfo()
        }

        @JavascriptInterface
        fun pickAcraw() {
            runOnUiThread { acrawLauncher.launch(arrayOf("*/*")) }
        }

        @JavascriptInterface
        fun cancelExposure() {
            engine.cancelExposure()
        }

        @JavascriptInterface
        fun getSavedFolderName(): String = Storage.folderName(this@MainActivity) ?: ""

        @JavascriptInterface
        fun pickFolder() {
            runOnUiThread { folderLauncher.launch(null) }
        }

        @JavascriptInterface
        fun saveLatestPhotoToSaf(filename: String): String {
            engine.latestRawName?.let { return "SAVED:" + it }
            return try {
                val name = Storage.save(this@MainActivity, filename, "image/jpeg", object : Storage.Sink {
                    override fun write(out: OutputStream) {
                        if (!engine.writeLatestJpeg(out)) throw IOException("No exposure captured yet")
                    }
                })
                "SAVED:$name"
            } catch (e: Throwable) {
                "ERROR: " + e.message
            }
        }

        @JavascriptInterface
        fun startAstroVideoRecording() {
            engine.startVideo()
        }

        @JavascriptInterface
        fun stopAndCompileVideo(fps: Double, bitrate: Double) {
            Thread {
                var result = ""
                try {
                  if (engine.rawVideo) {
                    result = engine.stopRawVideo()
                  } else {
                    val frames = engine.stopVideo()
                    if (frames.isEmpty()) {
                        throw IOException("No frames captured. Let at least one exposure finish before stopping.")
                    }
                    val tmp = File(cacheDir, "astro_out.mp4")
                    VideoEncoder.encode(frames, fps.toInt(), bitrate.toInt(), tmp)
                    val fname = "AstroCam_video_" + frames.size + "f_" + fps.toInt() + "fps_" + System.currentTimeMillis() + ".mp4"
                    val name = Storage.save(this@MainActivity, fname, "video/mp4", object : Storage.Sink {
                        override fun write(out: OutputStream) {
                            tmp.inputStream().use { it.copyTo(out) }
                        }
                    })
                    tmp.delete()
                    engine.clearVideoFrames()
                    result = "SAVED:$name"
                  }
                } catch (e: Throwable) {
                    result = "ERROR: " + e.message
                }
                js("window.onNativeVideoCompiled(" + JSONObject.quote(result) + ")")
            }.start()
        }

        // ---- generic saving for files made in the browser engine ----
        @JavascriptInterface
        fun saveFileBase64(filename: String, mime: String, b64: String): String {
            return try {
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                val name = Storage.save(this@MainActivity, filename, mime, object : Storage.Sink {
                    override fun write(out: OutputStream) {
                        out.write(bytes)
                    }
                })
                "SAVED:$name"
            } catch (e: Throwable) {
                "ERROR: " + e.message
            }
        }

        @JavascriptInterface
        @Synchronized
        fun beginSave(filename: String, mime: String): Boolean {
            return try {
                openSave?.let { try { it.out.close() } catch (_: Exception) { } }
                openSave = Storage.open(this@MainActivity, filename, mime)
                true
            } catch (e: Throwable) {
                openSave = null
                false
            }
        }

        @JavascriptInterface
        @Synchronized
        fun appendSave(b64: String): Boolean {
            val f = openSave ?: return false
            return try {
                f.out.write(Base64.decode(b64, Base64.DEFAULT))
                true
            } catch (e: Throwable) {
                false
            }
        }

        @JavascriptInterface
        @Synchronized
        fun finishSave(): String {
            val f = openSave ?: return "ERROR: nothing to save"
            openSave = null
            return try {
                f.out.close()
                f.finish()
                "SAVED:" + f.displayName
            } catch (e: Throwable) {
                "ERROR: " + e.message
            }
        }
    }
}
