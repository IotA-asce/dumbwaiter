package com.iota.phonedrop;

import android.app.*;
import android.app.job.*;

public final class SendJob extends JobService {
    @Override public boolean onStartJob(JobParameters p) {
        App app = (App) getApplication();
        if (p.isUserInitiatedJob()) { // Android asks for a notification while it runs; it shows only if notifications are allowed
            getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel("send", "Sending", NotificationManager.IMPORTANCE_LOW));
            setNotification(p, 1, new Notification.Builder(this, "send").setSmallIcon(R.drawable.arrow).setContentTitle("Sending to your Mac")
                    .setContentIntent(PendingIntent.getActivity(this, 0, new android.content.Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE)).build(),
                    JOB_END_NOTIFICATION_POLICY_REMOVE);
        }
        app.work.execute(() -> {
            try { app.run(p.getJobId(), p.getNetwork()); } finally { jobFinished(p, false); }
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters p) {
        ((App) getApplication()).stop(p.getJobId());
        return false; // the repeating job picks up whatever is left
    }
}
