package com.journadex.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

public class MainActivity extends AppCompatActivity {
    private WebView webView;
    private ValueCallback<Uri[]> filePathCallback;

    private final ActivityResultLauncher<Intent> fileChooserLauncher =
        registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            if (filePathCallback == null) return;
            Uri[] results = null;
            if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                Intent data = result.getData();
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) {
                        results[i] = data.getClipData().getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
        });

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        webView = new WebView(this);
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");
        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView vw, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = cb;
                Intent intent = params.createIntent();
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    fileChooserLauncher.launch(intent);
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
                return true;
            }
        });

        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            String guessedName = URLUtil.guessFileName(url, contentDisposition, mimeType);
            String safeMime = (mimeType != null && !mimeType.isEmpty()) ? mimeType : "application/octet-stream";
            if (url != null && url.startsWith("blob:")) {
                String escapedUrl = url.replace("'", "\\'");
                String escapedName = guessedName.replace("'", "\\'");
                String escapedMime = safeMime.replace("'", "\\'");
                String js = "fetch('" + escapedUrl + "').then(r=>r.blob()).then(b=>{const fr=new FileReader();fr.onload=()=>{AndroidBridge.saveFile(fr.result,'" + escapedName + "','" + escapedMime + "');};fr.readAsDataURL(b);});";
                webView.evaluateJavascript(js, null);
            } else if (url != null && url.startsWith("data:")) {
                saveDataUrl(url, guessedName, safeMime);
            }
        });

        webView.loadUrl("file:///android_asset/www/index.html");
    }

    private String sanitizeFilename(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "journadex_file_" + System.currentTimeMillis();
        }
        return name.trim().replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    private String extractMimeFromDataUrl(String header, String fallbackMime) {
        if (fallbackMime != null && !fallbackMime.trim().isEmpty() && !fallbackMime.equals("application/octet-stream")) {
            return fallbackMime.trim();
        }
        if (header != null && header.startsWith("data:")) {
            int semi = header.indexOf(';');
            int colon = header.indexOf(':');
            if (colon >= 0 && semi > colon + 1) {
                return header.substring(colon + 1, semi);
            }
        }
        return (fallbackMime != null && !fallbackMime.trim().isEmpty()) ? fallbackMime.trim() : "application/octet-stream";
    }

    private void saveDataUrl(String dataUrl, String filename, String mimeType) {
        new Thread(() -> {
            try {
                if (dataUrl == null || !dataUrl.contains(",")) {
                    runOnUiThread(() -> Toast.makeText(this, "Download failed: invalid file data", Toast.LENGTH_SHORT).show());
                    return;
                }
                String[] parts = dataUrl.split(",", 2);
                byte[] bytes = Base64.decode(parts[1], Base64.DEFAULT);
                String safeName = sanitizeFilename(filename);
                String resolvedMime = extractMimeFromDataUrl(parts[0], mimeType);

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentResolver resolver = getContentResolver();
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.DISPLAY_NAME, safeName);
                    values.put(MediaStore.Downloads.MIME_TYPE, resolvedMime);
                    values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                    values.put(MediaStore.Downloads.IS_PENDING, 1);

                    Uri itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (itemUri == null) {
                        throw new RuntimeException("Unable to create Downloads entry");
                    }
                    try (OutputStream os = resolver.openOutputStream(itemUri)) {
                        if (os == null) throw new RuntimeException("Unable to open output stream");
                        os.write(bytes);
                        os.flush();
                    }
                    values.clear();
                    values.put(MediaStore.Downloads.IS_PENDING, 0);
                    resolver.update(itemUri, values, null, null);

                    runOnUiThread(() -> Toast.makeText(this, "Saved to Downloads: " + safeName, Toast.LENGTH_LONG).show());
                } else {
                    File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    if (!dir.exists()) dir.mkdirs();
                    File outFile = new File(dir, safeName);
                    if (outFile.exists()) {
                        int dot = safeName.lastIndexOf('.');
                        String stem = dot > 0 ? safeName.substring(0, dot) : safeName;
                        String ext = dot > 0 ? safeName.substring(dot) : "";
                        outFile = new File(dir, stem + "_" + System.currentTimeMillis() + ext);
                    }
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        fos.write(bytes);
                        fos.flush();
                    }
                    MediaScannerConnection.scanFile(this, new String[]{outFile.getAbsolutePath()}, new String[]{resolvedMime}, null);
                    String finalName = outFile.getName();
                    runOnUiThread(() -> Toast.makeText(this, "Saved to Downloads: " + finalName, Toast.LENGTH_LONG).show());
                }
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, "Download failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    public class AndroidBridge {
        @JavascriptInterface
        public void saveFile(String dataUrl, String filename, String mimeType) {
            saveDataUrl(dataUrl, filename, mimeType);
        }

        @JavascriptInterface
        public void saveBase64File(String dataUrl, String baseName) {
            saveDataUrl(dataUrl, baseName, "application/octet-stream");
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }
}
