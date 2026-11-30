package com.walkietalkie.app;

import android.Manifest;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.core.content.ContextCompat;
import androidx.webkit.WebViewAssetLoader;

import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;
import com.hoho.android.usbserial.util.SerialInputOutputManager;

import org.json.JSONObject;

import java.util.List;

/**
 * Walkie-talkie web UI inside a WebView (secure https origin => microphone works),
 * with the USB-serial cable handled natively and handed to the page as window.AndroidUsb.
 */
public class MainActivity extends Activity {

    private static final String ACTION_PERM = "com.walkietalkie.app.USB_PERMISSION";
    private static final String START_URL = "https://appassets.androidplatform.net/assets/index.html";

    private WebView webView;
    private WebViewAssetLoader assetLoader;
    private PermissionRequest pendingWebPerm;

    private UsbSerialPort port;
    private SerialInputOutputManager io;
    private final Object writeLock = new Object();
    private int baud = 460800;

    // ------------------------------------------------------------------ life cycle
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        }

        assetLoader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        webView = new WebView(this);
        setContentView(webView);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW); // ws://<device ip> from the https page (Wi-Fi mode)
        s.setAllowFileAccess(false);

        webView.addJavascriptInterface(new Bridge(), "AndroidUsb");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return assetLoader.shouldInterceptRequest(request.getUrl());
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> {
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        request.grant(request.getResources());
                    } else {
                        pendingWebPerm = request;
                        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2);
                    }
                });
            }
        });

        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_PERM);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        ContextCompat.registerReceiver(this, usbReceiver, f, ContextCompat.RECEIVER_NOT_EXPORTED);

        webView.loadUrl(START_URL);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null && UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
            evt("attach", "");
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (pendingWebPerm != null) {
            PermissionRequest r = pendingWebPerm;
            pendingWebPerm = null;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                r.grant(r.getResources());
            } else {
                r.deny();
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(usbReceiver); } catch (Exception ignored) { }
        closePortQuiet();
        if (webView != null) { webView.destroy(); webView = null; }
        super.onDestroy();
    }

    // ------------------------------------------------------------------ helpers
    private void js(final String code) {
        final WebView w = webView;
        if (w != null) w.post(() -> w.evaluateJavascript(code, null));
    }

    private void evt(String type, String msg) {
        js("window.__usbEvt&&window.__usbEvt(" + JSONObject.quote(type) + "," + JSONObject.quote(msg == null ? "" : msg) + ")");
    }

    // ------------------------------------------------------------------ USB serial
    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String a = intent.getAction();
            if (ACTION_PERM.equals(a)) {
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) openFirst();
                else evt("error", "USB permission denied");
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(a)) {
                UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                UsbSerialPort p = port;
                if (p != null && d != null && d.equals(p.getDevice())) {
                    closePortQuiet();
                    evt("close", "detached");
                }
            }
        }
    };

    private final SerialInputOutputManager.Listener ioListener = new SerialInputOutputManager.Listener() {
        @Override
        public void onNewData(byte[] data) {
            String b = Base64.encodeToString(data, Base64.NO_WRAP);
            js("window.__usbRx&&window.__usbRx('" + b + "')");
        }

        @Override
        public void onRunError(Exception e) {
            runOnUiThread(() -> closePortQuiet());
            evt("close", e == null ? "" : String.valueOf(e.getMessage()));
        }
    };

    private void openFirst() {
        UsbManager um = (UsbManager) getSystemService(Context.USB_SERVICE);
        List<UsbSerialDriver> drivers = UsbSerialProber.getDefaultProber().findAllDrivers(um);
        if (drivers.isEmpty()) { evt("error", "no USB serial device found"); return; }
        UsbSerialDriver d = drivers.get(0);
        UsbDevice dev = d.getDevice();
        if (!um.hasPermission(dev)) {
            Intent i = new Intent(ACTION_PERM);
            i.setPackage(getPackageName());
            int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            um.requestPermission(dev, PendingIntent.getBroadcast(this, 0, i, flags));
            return; // continues in usbReceiver when the user answers
        }
        openDriver(d);
    }

    private synchronized void openDriver(UsbSerialDriver d) {
        try {
            UsbManager um = (UsbManager) getSystemService(Context.USB_SERVICE);
            closePortQuiet();
            UsbDeviceConnection c = um.openDevice(d.getDevice());
            if (c == null) { evt("error", "cannot open the USB device"); return; }
            UsbSerialPort p = d.getPorts().get(0);
            p.open(c);
            p.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
            try { p.setDTR(false); p.setRTS(false); } catch (Exception ignored) { }
            port = p;
            io = new SerialInputOutputManager(p, ioListener);
            io.start();
            UsbDevice dev = d.getDevice();
            evt("open", String.format("%04x:%04x", dev.getVendorId(), dev.getProductId()));
        } catch (Exception e) {
            closePortQuiet();
            evt("error", String.valueOf(e.getMessage()));
        }
    }

    private synchronized void closePortQuiet() {
        if (io != null) { io.setListener(null); io.stop(); io = null; }
        if (port != null) { try { port.close(); } catch (Exception ignored) { } port = null; }
    }

    /** Exposed to the page as window.AndroidUsb */
    private class Bridge {
        @JavascriptInterface
        public void connect(final int baudRate) {
            baud = baudRate;
            runOnUiThread(() -> openFirst());
        }

        @JavascriptInterface
        public void write(String b64) {
            UsbSerialPort p = port;
            if (p == null) return;
            try {
                byte[] b = Base64.decode(b64, Base64.NO_WRAP);
                synchronized (writeLock) { p.write(b, 300); }
            } catch (Exception e) {
                evt("error", String.valueOf(e.getMessage()));
            }
        }

        @JavascriptInterface
        public void signals(boolean dtr, boolean rts) {
            UsbSerialPort p = port;
            if (p == null) return;
            try { p.setDTR(dtr); p.setRTS(rts); } catch (Exception ignored) { }
        }

        @JavascriptInterface
        public void close() {
            runOnUiThread(() -> closePortQuiet());
        }
    }
}
