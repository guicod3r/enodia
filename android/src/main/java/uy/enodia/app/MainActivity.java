package uy.enodia.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

public final class MainActivity extends Activity {
    private enum Mode { IDLE, BUSY, MAP, GUIDE }

    private static final int LOCATION_PERMISSION = 1;
    private static final String TAG = "Enodia";
    private static final long GUIDE_CACHE_US = 15_000_000;

    private record ScanUpdate(String page, String position, JSONObject snapshot) { }

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final LinkedHashMap<String, JSONObject> journal = new LinkedHashMap<>();
    private Mode mode = Mode.IDLE;
    private Mode deferredMode;
    private String deferredMap;
    private boolean visible;
    private boolean receiving;
    private boolean readingWifi;
    private int scans;
    private int fixes;
    private int networks;
    private String guideStatus;
    private WifiManager wifi;
    private WifiScanner scanner;
    private LocationManager gps;
    private TextView status;
    private TextView radioStatus;
    private TextView association;
    private TextView journalText;
    private Button mapButton;
    private Button guideButton;
    private Button libraryButton;
    private Button journalButton;
    private Button scanSettings;
    private Button stopButton;
    private WebView map;
    private int guidePageNumber;
    private String guideUrl;
    private String pendingGuideUpdate;
    private boolean guidePageReady;
    private String data;
    // The worker owns Python objects. It serializes observations and finalization.
    private PyObject session;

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
        scanner = new WifiScanner(this, wifi, new WifiScanner.Listener() {
            @Override public void results(String payload, long now, long wall, String connection) {
                association.setText(connection);
                receiveScan(payload, now, wall);
            }
            @Override public void status(String text, boolean throttled) {
                if (!text.contentEquals(radioStatus.getText())) radioStatus.setText(text);
                scanSettings.setVisibility(throttled && Build.VERSION.SDK_INT >= 29 ? View.VISIBLE : View.GONE);
            }
            @Override public void failed(Exception error) { MainActivity.this.failed(error); }
        });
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
        guideButton = button("Guiarme", view -> chooseMap(true));
        libraryButton = button("Mapas", view -> chooseMap(false));
        journalButton = button("Redes", view -> showJournal());
        stopButton = button("Terminar", view -> stop());
        buttons.addView(mapButton, new LinearLayout.LayoutParams(0, -2, 1));
        buttons.addView(guideButton, new LinearLayout.LayoutParams(0, -2, 1));
        buttons.addView(libraryButton, new LinearLayout.LayoutParams(0, -2, 1));
        buttons.addView(stopButton, new LinearLayout.LayoutParams(0, -2, 1));
        buttons.addView(journalButton, new LinearLayout.LayoutParams(0, -2, 1));
        layout.addView(buttons);

        status = new TextView(this);
        status.setTextSize(16);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        layout.addView(status);
        radioStatus = new TextView(this);
        layout.addView(radioStatus);
        association = new TextView(this);
        layout.addView(association);
        scanSettings = button("Opciones de escaneo Wi-Fi", view -> showScanSettings());
        layout.addView(scanSettings);

        map = new WebView(this);
        map.getSettings().setJavaScriptEnabled(true); // The bundled map's zoom and pan controls.
        map.getSettings().setAllowFileAccess(false);
        map.getSettings().setAllowContentAccess(false);
        map.getSettings().setBlockNetworkLoads(true);
        map.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                if (mode != Mode.GUIDE || guideUrl == null || !guideUrl.equals(url)) return;
                guidePageReady = true;
                if (pendingGuideUpdate != null) {
                    String update = pendingGuideUpdate;
                    pendingGuideUpdate = null;
                    updateGuidePage(update);
                }
            }
        });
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
        libraryButton.setVisibility(active ? View.GONE : View.VISIBLE);
        stopButton.setVisibility(active ? View.VISIBLE : View.GONE);
        journalButton.setVisibility(active ? View.VISIBLE : View.GONE);
        radioStatus.setVisibility(active ? View.VISIBLE : View.GONE);
        association.setVisibility(active ? View.VISIBLE : View.GONE);
        scanSettings.setVisibility(View.GONE);
        stopButton.setText(next == Mode.MAP ? "Terminar y crear mapa" : "Terminar");
        mapButton.setEnabled(next == Mode.IDLE);
        guideButton.setEnabled(next == Mode.IDLE);
        libraryButton.setEnabled(next == Mode.IDLE);
        status.setText(message);
        radioStatus.setText("");
        if (active) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void chooseWalk() {
        showMode(Mode.BUSY, "Abriendo el registro de recorridos…");
        work(() -> engine("android").callAttr("pending_walk", data) != null, found -> {
            showMode(Mode.IDLE, "");
            if (found) {
                new AlertDialog.Builder(this)
                        .setTitle("Hay un recorrido pendiente")
                        .setItems(new String[]{"Crear mapa del recorrido pendiente", "Mapear un recorrido nuevo"},
                                (dialog, which) -> {
                                    if (which == 0) finishMap(() -> engine("android").callAttr("retry_map", data));
                                    else start(Mode.MAP, null);
                                })
                        .setNegativeButton("Cancelar", null)
                        .show();
            } else {
                start(Mode.MAP, null);
            }
        });
    }

    private void chooseMap(boolean guiding) {
        showMode(Mode.BUSY, "Abriendo mapas guardados…");
        work(() -> new JSONArray(engine("android_maps").callAttr("list_maps", data).toString()), maps -> {
            showMode(Mode.IDLE, "Elegí un mapa guardado.");
            if (maps.length() == 0) {
                showMode(Mode.IDLE, "Primero creá un mapa con Mapear.");
                return;
            }
            if (guiding && maps.length() == 1) {
                start(Mode.GUIDE, maps.optJSONObject(0).optString("id"));
                return;
            }
            String[] names = new String[maps.length()];
            for (int i = 0; i < names.length; i++) {
                JSONObject saved = maps.optJSONObject(i);
                names[i] = saved.optString("name");
                if (saved.optInt("walks") > 1) names[i] += " (" + saved.optInt("walks") + " recorridos)";
            }
            var picker = new AlertDialog.Builder(this).setTitle(guiding ? "Guiarme con" : "Mapas guardados")
                    .setItems(names, (dialog, which) -> {
                        String id = maps.optJSONObject(which).optString("id");
                        if (guiding) start(Mode.GUIDE, id);
                        else savedActions(id, names[which]);
                    })
                    .setNegativeButton("Cerrar", null);
            if (!guiding && maps.length() > 1) {
                picker.setNeutralButton("Combinar", (dialog, which) -> chooseCombination(maps, names));
            }
            picker.show();
        });
    }

    private void savedActions(String id, String name) {
        new AlertDialog.Builder(this).setTitle(name)
                .setItems(new String[]{"Abrir mapa", "Guiarme con este mapa", "Ver redes registradas"},
                        (dialog, which) -> {
                            switch (which) {
                                case 0 -> openSaved(id, name);
                                case 1 -> start(Mode.GUIDE, id);
                                case 2 -> savedNetworks(id, name);
                            }
                        })
                .setNegativeButton("Cerrar", null).show();
    }

    private void openSaved(String id, String name) {
        showMode(Mode.BUSY, "Abriendo mapa…");
        work(() -> engine("android_maps").callAttr("open_map", data, id).toString(), html -> {
            showMode(Mode.IDLE, name);
            showPage(html);
        });
    }

    private void chooseCombination(JSONArray maps, String[] names) {
        boolean[] selected = new boolean[names.length];
        new AlertDialog.Builder(this).setTitle("Elegí los mapas a combinar")
                .setMultiChoiceItems(names, selected, (dialog, index, checked) -> selected[index] = checked)
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Continuar", (dialog, which) -> {
                    var ids = new JSONArray();
                    for (int i = 0; i < selected.length; i++) {
                        if (selected[i]) ids.put(maps.optJSONObject(i).optString("id"));
                    }
                    if (ids.length() < 2) {
                        alert("Seleccioná al menos dos mapas.");
                        return;
                    }
                    nameCombination(ids.toString());
                }).show();
    }

    private void nameCombination(String ids) {
        var name = new EditText(this);
        name.setHint("Mapa combinado");
        name.setSingleLine(true);
        new AlertDialog.Builder(this).setTitle("Nombre del mapa combinado")
                .setView(name).setNegativeButton("Cancelar", null)
                .setPositiveButton("Guardar", (dialog, which) -> {
                    String title = name.getText().toString();
                    showMode(Mode.BUSY, "Guardando mapas combinados…");
                    work(() -> engine("android_maps").callAttr("merge_maps", data, ids, title).toString(),
                            id -> openSaved(id, "Mapa combinado guardado."));
                }).show();
    }

    private void savedNetworks(String id, String name) {
        showMode(Mode.BUSY, "Abriendo redes registradas…");
        work(() -> {
            var items = new JSONArray(engine("android_maps").callAttr("map_networks", data, id).toString());
            List<JSONObject> networks = new ArrayList<>();
            for (int i = 0; i < items.length(); i++) networks.add(items.getJSONObject(i));
            return formatNetworks(networks);
        }, result -> {
            showMode(Mode.IDLE, name);
            showNetworkList("Redes registradas", result);
        });
    }

    private void showJournal() {
        var dialog = showNetworkList("Redes detectadas", formatNetworks(journal.values()));
        journalText = (TextView) dialog.findViewById(android.R.id.text1);
        dialog.setOnDismissListener(closed -> journalText = null);
    }

    private AlertDialog showNetworkList(String title, String text) {
        var body = new TextView(this);
        body.setId(android.R.id.text1);
        int padding = Math.round(20 * getResources().getDisplayMetrics().density);
        body.setPadding(padding, padding, padding, padding);
        body.setTextSize(15);
        body.setText(text);
        var scroll = new ScrollView(this);
        scroll.addView(body);
        return new AlertDialog.Builder(this).setTitle(title).setView(scroll)
                .setPositiveButton("Cerrar", null).show();
    }

    private static String formatNetworks(Iterable<JSONObject> networks) {
        var list = new StringBuilder();
        for (JSONObject network : networks) {
            if (list.length() > 0) list.append("\n\n");
            String ssid = network.optString("ssid");
            list.append(ssid.trim().isEmpty() ? "Red oculta" : ssid);
            if (network.optBoolean("connected")) list.append(" · Conexión registrada");
            list.append('\n').append(network.optString("bssid", "BSSID desconocido"));
            if (!network.isNull("signal_dbm")) list.append(" · ").append(network.optInt("signal_dbm")).append(" dBm");
            if (!network.isNull("frequency")) list.append(" · ").append(network.optInt("frequency")).append(" MHz");
        }
        return list.length() == 0 ? "Todavía no hay redes registradas." : list.toString();
    }

    private void showScanSettings() {
        boolean developerOptions = Settings.Global.getInt(
                getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1;
        String path = "Opciones de desarrollador → Redes → Limitación de escaneo de Wi-Fi";
        String instructions = "En Ajustes, entrá en " + path + " y desactivá ese interruptor.";
        if (!developerOptions) {
            instructions += " En un Samsung, primero abrí Acerca del teléfono o de la tablet → "
                    + "Información de software y tocá siete veces Número de compilación.";
        }
        new AlertDialog.Builder(this).setTitle("Límite de escaneo de Android")
                .setMessage("Con la limitación activa, Android admite hasta cuatro solicitudes en dos minutos. "
                        + instructions)
                .setNegativeButton("Cerrar", null)
                .setPositiveButton(developerOptions ? "Abrir opciones" : "Abrir Ajustes", (dialog, which) -> {
                    try {
                        startActivity(new Intent(developerOptions
                                ? Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS : Settings.ACTION_SETTINGS));
                    } catch (ActivityNotFoundException error) {
                        alert("Buscá «Opciones de desarrollador» en Ajustes de Android.");
                    }
                }).show();
    }

    private void start(Mode requested, String mapId) {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            deferredMode = requested;
            deferredMap = mapId;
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
        guideStatus = "Esperando una lectura Wi-Fi";
        journal.clear();
        journalButton.setText("Redes");
        association.setText("");
        long started = elapsedMicros();
        work(() -> {
            PyObject engine = engine("android");
            session = requested == Mode.MAP ? engine.callAttr("Capture", data, started)
                    : engine.callAttr("Guide", data, Math.max(0, started - GUIDE_CACHE_US), mapId);
            return requested == Mode.GUIDE ? session.callAttr("preview") : null;
        }, preview -> {
            showMode(requested, "Esperando datos…");
            if (preview != null) showGuidePage(preview.toString());
            showProgress();
            startSensors();
        });
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != LOCATION_PERMISSION || deferredMode == null) return;
        Mode requested = deferredMode;
        String mapId = deferredMap;
        deferredMode = null;
        deferredMap = null;
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            start(requested, mapId);
        } else {
            alert("Android requiere el permiso de ubicación precisa para entregar los resultados Wi-Fi.");
        }
    }

    private void startSensors() {
        if (!visible || receiving || (mode != Mode.MAP && mode != Mode.GUIDE)) return;
        try {
            receiving = true;
            if (mode == Mode.MAP) gps.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000, 0, positions);
            scanner.start();
        } catch (SecurityException | IllegalArgumentException error) {
            failed(error);
        }
    }

    private void stopSensors() {
        if (receiving) {
            receiving = false;
            scanner.stop();
            gps.removeUpdates(positions);
        }
    }

    private void receiveScan(String payload, long now, long wall) {
        if (!receiving || readingWifi) return;
        readingWifi = true;
        Mode source = mode;
        work(() -> {
            PyObject answer = source == Mode.GUIDE
                    ? session.callAttr("observe", payload, now, wall, true)
                    : session.callAttr("observe", payload, now, wall);
            if (answer == null || source == Mode.MAP && answer.toInt() == 0) return null;
            var snapshot = new JSONObject(session.get("wifi").callAttr("snapshot").toString());
            return source == Mode.GUIDE
                    ? new ScanUpdate(answer.toString(), session.get("status").toString(), snapshot)
                    : new ScanUpdate(null, null, snapshot);
        }, update -> {
            readingWifi = false;
            if (source != mode || update == null) return;
            if (update.page() != null) {
                guideStatus = update.position();
                updateGuidePage(update.page());
            }
            scanner.markReading(update.snapshot().optLong("timestamp"));
            JSONArray seen = update.snapshot().optJSONArray("networks");
            networks = seen.length();
            for (int i = 0; i < networks; i++) {
                JSONObject network = seen.optJSONObject(i);
                journal.put(network.optString("bssid"), network);
            }
            journalButton.setText("Redes · " + journal.size());
            if (journalText != null) journalText.setText(formatNetworks(journal.values()));
            scans++;
            showProgress();
        });
    }

    private void showProgress() {
        if (mode == Mode.MAP) {
            status.setText("Escaneos nuevos: " + scans + " · GPS: " + fixes
                    + " · Redes en el último escaneo: " + networks);
        } else {
            status.setText("Escaneos nuevos: " + scans + "\n" + guideStatus);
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
        guideUrl = null;
        pendingGuideUpdate = null;
        map.setVisibility(View.VISIBLE);
        map.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
    }

    private void showGuidePage(String html) {
        guideUrl = "https://enodia.invalid/guide/" + ++guidePageNumber;
        guidePageReady = false;
        pendingGuideUpdate = null;
        map.setVisibility(View.VISIBLE);
        map.loadDataWithBaseURL(guideUrl, html, "text/html", "UTF-8", guideUrl);
    }

    private void updateGuidePage(String html) {
        if (guidePageReady) {
            String update = "window.enodia.updatePosition(JSON.parse(" + JSONObject.quote(html) + "))";
            map.evaluateJavascript(update, null);
        } else {
            pendingGuideUpdate = html;
        }
    }

    private PyObject engine(String module) {
        if (!Python.isStarted()) Python.start(new AndroidPlatform(getApplicationContext()));
        return Python.getInstance().getModule("enodia." + module);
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
        readingWifi = false;
        stopSensors();
        showMode(Mode.IDLE, "La operación quedó incompleta.");
        alert(error.getMessage() == null ? "No se pudo completar la operación." : error.getMessage());
    }

    private void alert(String text) {
        new AlertDialog.Builder(this).setMessage(text).setPositiveButton("Aceptar", null).show();
    }
}
