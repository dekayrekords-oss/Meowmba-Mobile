package com.meow.projects.runtime;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.util.concurrent.TimeUnit;

/** Keeps a user-started local project job alive independently of its WebView. */
public final class ProjectWorkService extends Service {
    private static final String CHANNEL = "meow_project_work";
    private static final int NOTICE = 0x4d50;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean workActive;
    private static ProjectWorkService running;
    private int startId;
    private PowerManager.WakeLock cpu;

    public static void setWorkActive(Context context, boolean active) {
        workActive = active;
        if (active) {
            try {
                context.startForegroundService(new Intent(context, ProjectWorkService.class));
            } catch (IllegalStateException | SecurityException error) {
                Log.w("MeowProjects", "Android did not allow background project work", error);
            }
        } else {
            MAIN.post(() -> {
                if (!workActive && running != null) running.stopSelfResult(running.startId);
            });
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int id) {
        startId = id;
        promote();
        running = this;
        if (!workActive) {
            stopSelfResult(id);
            return START_NOT_STICKY;
        }
        if (cpu == null) {
            cpu = getSystemService(PowerManager.class)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MeowProjects:localWork");
            cpu.setReferenceCounted(false);
        }
        if (!cpu.isHeld()) cpu.acquire(TimeUnit.MINUTES.toMillis(25));
        return START_NOT_STICKY;
    }

    private void promote() {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Project work", NotificationManager.IMPORTANCE_LOW));
        Notification.Builder notice = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_popup_sync)
                .setContentTitle("Meow is working on a project")
                .setContentText("Open Meow to check progress.")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        Intent open = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (open != null) {
            notice.setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE));
        }
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTICE, notice.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTICE, notice.build());
        }
    }

    @Override
    public void onDestroy() {
        if (running == this) running = null;
        if (cpu != null && cpu.isHeld()) cpu.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
