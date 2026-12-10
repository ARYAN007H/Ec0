package ec0.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

public final class Ec0CompanionService extends Service {
    private static final String CHANNEL_ID = "ec0_quiet_continuity";

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        ensureQuietChannel();
        PendingIntent pushClip = PendingIntent.getActivity(
                this, 101,
                new Intent(this, Ec0QuickShareActivity.class).setAction(Ec0QuickShareActivity.ACTION_QUICK_PUSH_CLIPBOARD),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        PendingIntent toggleFocus = PendingIntent.getActivity(
                this, 102,
                new Intent(this, Ec0QuickShareActivity.class).setAction(Ec0QuickShareActivity.ACTION_QUICK_TOGGLE_FOCUS),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        Notification n = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("ec0 Continuity (Rust)")
                .setContentText("Post-quantum encrypted background link ready")
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Send Clipboard", pushClip).build())
                .addAction(new Notification.Action.Builder(null, "Toggle Focus", toggleFocus).build())
                .build();
        startForeground(1, n);
        return START_STICKY;
    }

    private void ensureQuietChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "ec0 Background Continuity", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
