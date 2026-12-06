package app.poof
import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private val mediaPermissionRequest = 4104
    private val trashRequest = 4105
    private var pendingTrashKeys = JSONArray()

    @Suppress("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.allowFileAccess = true
        webView.settings.allowContentAccess = true
        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(PoofBridge(), "PoofAndroid")
        setContentView(webView)
        webView.loadUrl("file:///android_asset/POOF.html")
    }

    private inner class PoofBridge {
        @JavascriptInterface fun loadGallery() { runOnUiThread { loadGalleryWithPermission() } }
        @JavascriptInterface fun requestTrash(keysJson: String) { runOnUiThread { requestTrashInternal(keysJson) } }
    }

    private fun requestedMediaPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )
        Build.VERSION.SDK_INT >= 33 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO
        )
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun hasAnyMediaPermission() = requestedMediaPermissions().any {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    private fun loadGalleryWithPermission() {
        if (!hasAnyMediaPermission()) requestPermissions(requestedMediaPermissions(), mediaPermissionRequest)
        else sendGalleryToWebView()
    }

    @Suppress("DEPRECATION")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == mediaPermissionRequest) {
            if (hasAnyMediaPermission()) sendGalleryToWebView()
            else callJs("window.onNativeGalleryError && window.onNativeGalleryError('Accesso alla galleria non autorizzato.')")
        }
    }

    private fun canReadImages() = if (Build.VERSION.SDK_INT >= 33) {
        checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
            (Build.VERSION.SDK_INT >= 34 && checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED)
    } else checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun canReadVideos() = if (Build.VERSION.SDK_INT >= 33) {
        checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED ||
            (Build.VERSION.SDK_INT >= 34 && checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED)
    } else checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun sendGalleryToWebView() {
        val items = JSONArray()
        try {
            if (canReadImages()) readMediaCollection(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false, items)
            if (canReadVideos()) readMediaCollection(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, items)
            callJs("window.onNativeGalleryLoaded && window.onNativeGalleryLoaded($items)")
        } catch (_: SecurityException) {
            callJs("window.onNativeGalleryError && window.onNativeGalleryError('Android non ha concesso accesso a tutti i contenuti selezionati.')")
        } catch (_: Exception) {
            callJs("window.onNativeGalleryError && window.onNativeGalleryError('Impossibile leggere la galleria. Riprova.')")
        }
    }

    private fun readMediaCollection(collection: Uri, isVideo: Boolean, output: JSONArray) {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            "bucket_display_name"
        )
        contentResolver.query(collection, projection, null, null, MediaStore.MediaColumns.DATE_MODIFIED + " DESC")?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val dateColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val albumColumn = cursor.getColumnIndex("bucket_display_name")
            while (cursor.moveToNext()) {
                val uri = ContentUris.withAppendedId(collection, cursor.getLong(idColumn))
                val item = JSONObject()
                item.put("key", uri.toString())
                item.put("name", cursor.getString(nameColumn) ?: if (isVideo) "Video" else "Photo")
                item.put("size", cursor.getLong(sizeColumn).coerceAtLeast(0L))
                item.put("t", cursor.getLong(dateColumn) * 1000L)
                item.put("url", uri.toString())
                item.put("v", isVideo)
                val album = if (albumColumn >= 0) cursor.getString(albumColumn) else null
                item.put("a", album ?: if (isVideo) "Videos" else "Images")
                output.put(item)
            }
        }
    }

    private fun requestTrashInternal(keysJson: String) {
        if (Build.VERSION.SDK_INT < 30) {
            callJs("window.onNativeTrashResult && window.onNativeTrashResult(false, [])")
            callJs("window.onNativeGalleryError && window.onNativeGalleryError('Il cestino Android richiede Android 11 o successivo.')")
            return
        }
        try {
            val keys = JSONArray(keysJson)
            val uris = ArrayList<Uri>()
            val acceptedKeys = JSONArray()
            for (i in 0 until keys.length()) {
                val value = keys.optString(i)
                val uri = Uri.parse(value)
                if (uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY) {
                    uris.add(uri)
                    acceptedKeys.put(value)
                }
            }
            if (uris.isEmpty()) {
                callJs("window.onNativeTrashResult && window.onNativeTrashResult(false, [])")
                return
            }
            pendingTrashKeys = acceptedKeys
            val pendingIntent = MediaStore.createTrashRequest(contentResolver, uris, true)
            startIntentSenderForResult(pendingIntent.intentSender, trashRequest, null, 0, 0, 0)
        } catch (_: Exception) {
            pendingTrashKeys = JSONArray()
            callJs("window.onNativeTrashResult && window.onNativeTrashResult(false, [])")
            callJs("window.onNativeGalleryError && window.onNativeGalleryError('Android non è riuscito ad aprire la conferma del cestino.')")
        }
    }

    @Deprecated("Handled for MediaStore trash confirmation")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == trashRequest) {
            val approved = resultCode == RESULT_OK
            val keys = if (approved) pendingTrashKeys.toString() else "[]"
            callJs("window.onNativeTrashResult && window.onNativeTrashResult($approved, $keys)")
            pendingTrashKeys = JSONArray()
        }
    }

    private fun callJs(script: String) {
        if (::webView.isInitialized) webView.post { webView.evaluateJavascript(script, null) }
    }

    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }
}