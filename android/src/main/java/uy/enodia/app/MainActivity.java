package uy.enodia.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

public final class MainActivity extends Activity {
    private enum Mode { IDLE, BUSY, MAP, GUIDE }

    private static final int LOCATION_PERMISSION = 1;
    private static final int SCAN_INTERVAL_MS = 4_000;
    private static final int MAX_RETRY_MS = 32_000;
    private static final String TAG = "Enodia";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Runnable scanRequest = this::requestScan;
    private Mode mode = Mode.IDLE;
    private Mode deferredMode;
    private boolean visible;
    private boolean receiving;
    private int scanDelay = SCAN_INTERVAL_MS;
    private int scans;
    private int fixes;
    private int networks;
    private long lastScan;
    private WifiManager wifi;
    private LocationManager gps;
    private TextView status;
    private TextView radioStatus;
    private Button mapButton;
    private Button guideButton;
    private Button stopButton;
    private WebView map;
    private String data;
    // The worker owns Python objects. It serializes observations and finalization.
    private PyObject session;

    private final BroadcastReceiver scansAvailable = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (receiving && intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false)) {
                receiveScan();
            }
        }
    };

    private final LocationListener positions = new LocationListener() {
        @Override public void onLocationChanged(Location location) {
            if (!receiving || mode != Mode.MAP) return;
            long fixed = location.getElapsedRealtimeNanos() / 1_000;
            long now = elapsedMicros();
            long wall = System.currentTimeMillis();
            double accuracy = location.hasAccuracy() ? location.getAccuracy() : -1;
            work(() -> session.callAttr("gps", location.getLatitude(), location.getLongitude(),
                    accuracy, fixed, now, wall).toBoolean(), written -> {
                if (written && mode == Mode.MAP) {
                    fixes++;
                    showProgress();
                }
            });
        }

        @Override public void onStatusChanged(String provider, int state, Bundle extras) { }
        @Override public void onProviderEnabled(String provider) { }
        @Override public void onProviderDisabled(String provider) {
            if (mode == Mode.MAP) alert("El GPS se desactivó. Volvé a activarlo para seguir mapeando.");
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        gps = (LocationManager) getSystemService(LOCATION_SERVICE);
        data = getFilesDir().getAbsolutePath();

        var layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(16 * getResources().getDisplayMetrics().density);
        layout.setPadding(padding, padding, padding, padding);
        var title = new TextView(this);
        title.setText("Enodia");
        title.setTextSize(26);
        title.setTypeface(null, Typeface.BOLD);
        layout.addView(title);

        var buttons = new LinearLayout(this);
        mapButton = button("Mapear", view -> chooseWalk());
        guideButton = button("Guiarme", view -> start(Mode.GUIDE));
        stopButton = button("Terminar", view -> stop());
        buttons.addView(mapButton, new LinearLayout.LayoutParams(0, -2, 1));
        buttons.addView(guideButton, new LinearLayout.LayoutParams(0, -2, 1));
        buttons.addView(stopButton, new LinearLayout.LayoutParams(0, -2, 1));
        layout.addView(buttons);

        status = new TextView(this);
        status.setTextSize(16);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        layout.addView(status);
        radioStatus = new TextView(this);
        layout.addView(radioStatus);

        map = new WebView(this);
        map.getSettings().setJavaScriptEnabled(true); // The bundled map's zoom and pan controls.
        map.getSettings().setAllowFileAccess(false);
        map.getSettings().setAllowContentAccess(false);
        map.getSettings().setBlockNetworkLoads(true);
        map.setVisibility(View.GONE);
        layout.addView(map, new LinearLayout.LayoutParams(-1, 0, 1));

        setContentView(layout);
        showMode(Mode.IDLE, "Mapeá un recorrido con GPS y Wi-Fi, o ubicate con el mapa guardado.");
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        startSensors();
    }

    @Override protected void onStop() {
        visible = false;
        stopSensors();
        super.onStop();
    }

    @Override protected void onDestroy() {
        worker.shutdown();
        map.destroy();
        super.onDestroy();
    }

    private Button button(String title, View.OnClickListener click) {
        var button = new Button(this);
        button.setText(title);
        button.setAllCaps(false);
        button.setOnClickListener(click);
        return button;
    }

    private void showMode(Mode next, String message) {
        mode = next;
        boolean active = next == Mode.MAP || next == Mode.GUIDE;
        mapButton.setVisibility(active ? View.GONE : View.VISIBLE);
        guideButton.setVisibility(active ? View.GONE : View.VISIBLE);
        stopButton.setVisibility(active ? View.VISIBLE : View.GONE);
        stopButton.setText(next == Mode.MAP ? "Terminar y crear mapa" : "Terminar");
        mapButton.setEnabled(next == Mode.IDLE);
        guideButton.setEnabled(next == Mode.IDLE);
        status.setText(message);
        radioStatus.setText("");
        if (active) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void chooseWalk() {
        showMode(Mode.BUSY, "Abriendo el registro de recorridos…");
        work(() -> engine().callAttr("pending_walk", data) != null, found -> {
            showMode(Mode.IDLE, "");
            if (found) {
                new AlertDialog.Builder(this)
                        .setTitle("Hay un recorrido pendiente")
                        .setItems(new String[]{"Crear mapa del recorrido pendiente", "Mapear un recorrido nuevo"},
                                (dialog, which) -> {
                                    if (which == 0) finishMap(() -> engine().callAttr("retry_map", data));
                                    else start(Mode.MAP);
                                })
                        .setNegativeButton("Cancelar", null)
                        .show();
            } else {
                start(Mode.MAP);
            }
        });
    }

    private void start(Mode requested) {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            deferredMode = requested;
            requestPermissions(new String[]{Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION}, LOCATION_PERMISSION);
            return;
        }
        boolean locationOn = Build.VERSION.SDK_INT >= 28 ? gps.isLocationEnabled()
                : gps.isProviderEnabled(LocationManager.GPS_PROVIDER)
                    || gps.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
        if (!wifi.isWifiEnabled() || !locationOn) {
            alert("Activá el Wi-Fi y la ubicación de Android para continuar.");
            return;
        }
        if (requested == Mode.MAP && !gps.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            alert("Mapear requiere que la tablet tenga el GPS disponible y activado.");
            return;
        }

        showMode(Mode.BUSY, "Preparando el recorrido…");
        map.setVisibility(View.GONE);
        scans = fixes = networks = 0;
        lastScan = 0;
        long started = elapsedMicros();
        work(() -> {
            session = engine().callAttr(requested == Mode.MAP ? "Capture" : "Guide", data, started);
            return requested == Mode.GUIDE ? session.callAttr("preview") : null;
        }, preview -> {
            showMode(requested, "Esperando datos…");
            if (preview != null) showPage(preview.toString());
            showProgress();
            startSensors();
        });
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != LOCATION_PERMISSION || deferredMode == null) return;
        Mode requested = deferredMode;
        deferredMode = null;
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            start(requested);
        } else {
            alert("Android requiere el permiso de ubicación precisa para entregar los resultados Wi-Fi.");
        }
    }

    private void startSensors() {
        if (!visible || receiving || (mode != Mode.MAP && mode != Mode.GUIDE)) return;
        try {
            var filter = new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(scansAvailable, filter, Context.RECEIVER_EXPORTED);
            else registerReceiver(scansAvailable, filter);
            receiving = true;
            if (mode == Mode.MAP) gps.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000, 0, positions);
            scanDelay = SCAN_INTERVAL_MS;
            requestScan();
        } catch (SecurityException | IllegalArgumentException error) {
            failed(error);
        }
    }

    private void stopSensors() {
        handler.removeCallbacks(scanRequest);
        if (receiving) {
            receiving = false;
            unregisterReceiver(scansAvailable);
            gps.removeUpdates(positions);
        }
    }

    @SuppressWarnings("deprecation")
    private void requestScan() {
        if (!receiving) return;
        try {
            boolean accepted = wifi.startScan();
            scanDelay = accepted ? SCAN_INTERVAL_MS : Math.min(scanDelay * 2, MAX_RETRY_MS);
            if (!wifi.isWifiEnabled()) {
                radioStatus.setText("El Wi-Fi está apagado.");
            } else if (!accepted) {
                radioStatus.setText("Android pospuso el escaneo · Se vuelve a intentar automáticamente.");
            } else if (lastScan == 0 || SystemClock.elapsedRealtime() - lastScan > 15_000) {
                radioStatus.setText("Esperando resultados Wi-Fi nuevos de Android…");
            }
            handler.postDelayed(scanRequest, scanDelay);
        } catch (SecurityException error) {
            failed(error);
        }
    }

    private void receiveScan() {
        try {
            List<ScanResult> results = wifi.getScanResults();
            long now = elapsedMicros();
            long wall = System.currentTimeMillis();
            var rows = new JSONArray();
            for (ScanResult result : results) {
                rows.put(new JSONObject()
                        .put("ssid", result.SSID)
                        .put("bssid", result.BSSID)
                        .put("rssi", result.level)
                        .put("frequency", result.frequency)
                        .put("timestamp", result.timestamp)
                        .put("capabilities", result.capabilities));
            }
            String payload = rows.toString();
            Mode source = mode;
            work(() -> session.callAttr("observe", payload, now, wall), value -> {
                if (source != mode || value == null) return;
                if (source == Mode.MAP) {
                    networks = value.toInt();
                    if (networks == 0) return;
                } else {
                    showPage(value.toString());
                }
                scans++;
                lastScan = now / 1_000;
                radioStatus.setText("");
                showProgress();
            });
        } catch (JSONException | SecurityException error) {
            failed(error);
        }
    }

    private void showProgress() {
        if (mode == Mode.MAP) {
            status.setText("Escaneos nuevos: " + scans + " · GPS: " + fixes
                    + " · Redes en el último escaneo: " + networks);
        } else {
            status.setText("Guiándote por Wi-Fi · Escaneos nuevos: " + scans);
        }
    }

    private void stop() {
        stopSensors();
        if (mode == Mode.MAP) {
            finishMap(() -> session.callAttr("finish"));
        } else {
            showMode(Mode.IDLE, "Localización terminada.");
        }
    }

    private void finishMap(Callable<PyObject> build) {
        showMode(Mode.BUSY, "Buscando calles en OpenStreetMap y armando el mapa…");
        work(build, html -> {
            showMode(Mode.IDLE, "Mapa guardado. Elegí Guiarme para ubicarte con Wi-Fi.");
            showPage(html.toString());
        });
    }

    private void showPage(String html) {
        map.setVisibility(View.VISIBLE);
        map.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
    }

    private PyObject engine() {
        if (!Python.isStarted()) Python.start(new AndroidPlatform(getApplicationContext()));
        return Python.getInstance().getModule("enodia.android");
    }

    private static long elapsedMicros() {
        return SystemClock.elapsedRealtimeNanos() / 1_000;
    }

    private <T> void work(Callable<T> action, Consumer<T> done) {
        worker.execute(() -> {
            try {
                T value = action.call();
                runOnUiThread(() -> {
                    if (!isDestroyed()) done.accept(value);
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (!isDestroyed()) failed(error);
                });
            }
        });
    }

    private void failed(Exception error) {
        Log.w(TAG, "Enodia could not complete the operation", error);
        stopSensors();
        showMode(Mode.IDLE, "La operación quedó incompleta.");
        alert(error.getMessage() == null ? "No se pudo completar la operación." : error.getMessage());
    }

    private void alert(String text) {
        new AlertDialog.Builder(this).setMessage(text).setPositiveButton("Aceptar", null).show();
    }
}
