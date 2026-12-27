package uy.enodia.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/** Keeps an active Enodia session in Android's foreground-service process tier. */
public final class SessionService extends Service {
    private static final String CHANNEL = "enodia_session";
    private static final int NOTIFICATION = 17;

    static void start(Context context, boolean mapping) {
        Intent intent = new Intent(context, SessionService.class)
                .putExtra("mapping", mapping);
        context.startForegroundService(intent);
    }

    static void stop(Context context) {
        context.stopService(new Intent(context, SessionService.class));
    }

    @Override public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= 26) {
            var channel = new NotificationChannel(CHANNEL, "Sesión de Enodia",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Escaneo Wi-Fi y ubicación durante Mapear o Guiarme");
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        boolean mapping = intent != null && intent.getBooleanExtra("mapping", false);
        String title = mapping ? "Enodia está mapeando" : "Enodia está guiándote";
        String detail = mapping ? "Registrando GPS y redes Wi-Fi" : "Comparando redes Wi-Fi con el mapa";
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        Notification notification = builder.setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle(title).setContentText(detail).setOngoing(true).build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } else {
            startForeground(NOTIFICATION, notification);
        }
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
