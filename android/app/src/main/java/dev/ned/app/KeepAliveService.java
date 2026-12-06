package dev.ned.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/** Foreground service whose only job is to keep the process (and the shells in it) alive in the background. */
public final class KeepAliveService extends Service {
    private static final String CHANNEL = "ned_terminal";

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        Intent open = new Intent(this, TerminalActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Terminal sessions", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("Ned terminal")
                .setContentText("Shell sessions are running")
                .setContentIntent(pi)
                .setOngoing(true);
        startForeground(1, b.build());
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
