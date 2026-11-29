package com.nutomic.syncthingandroid.activities;

import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.util.Log;
import android.widget.Button;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.onboarding.OnboardingActivity;
import com.nutomic.syncthingandroid.service.SyncthingService;
import com.nutomic.syncthingandroid.util.PermissionUtil;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * "码传" home screen: the simple send/receive entry point shown on app
 * launch. The full Syncthing folder-sync UI stays available behind the
 * "advanced mode" entry for power users.
 *
 * This activity also carries a lightweight crash reporter: any uncaught
 * exception in the app process is appended to Download/qrdrop_crash.txt so
 * startup problems can be diagnosed on real devices.
 */
public class PickupHomeActivity extends ThemedAppCompatActivity {

    private static final String TAG = "PickupHomeActivity";
    private static final String CRASH_FILE_NAME = "qrdrop_crash.txt";

    private static String sLastCrash = null;
    private static boolean sCrashDialogShown = false;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        installCrashHandler();
        super.onCreate(savedInstanceState);
        try {
            setContentView(R.layout.activity_pickup_home);

            Button btnSend = findViewById(R.id.btn_send);
            Button btnReceive = findViewById(R.id.btn_receive);
            TextView btnAdvanced = findViewById(R.id.btn_advanced);

            btnSend.setOnClickListener(v -> startActivity(new Intent(this, SendPickupActivity.class)));
            btnReceive.setOnClickListener(v -> startActivity(new Intent(this, ReceivePickupActivity.class)));
            btnAdvanced.setOnClickListener(v -> startActivity(new Intent(this, MainActivity.class)));
        } catch (Throwable t) {
            handleThrowable(t);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        try {
            // Same guard as MainActivity: route to onboarding when storage
            // access is missing (first run or permission revoked).
            if (!PermissionUtil.haveStoragePermission(this)) {
                startActivity(new Intent(this, OnboardingActivity.class));
                finish();
                return;
            }
            startSyncService();
            showPendingCrashIfAny();
        } catch (Throwable t) {
            handleThrowable(t);
        }
    }

    @Override
    protected void onDestroy() {
        // Reset the handler so it never dangles past this process component.
        Thread.setDefaultUncaughtExceptionHandler(null);
        super.onDestroy();
    }

    /**
     * Mirror of MainActivity: make sure the sync service is running so the
     * pickup pages can bind to it. Uses plain startService (the bound
     * service is what the pickup pages need; this avoids the
     * startForegroundService 5-second call contract entirely).
     */
    private void startSyncService() {
        Intent serviceIntent = new Intent(this, SyncthingService.class);
        startService(serviceIntent);
    }

    private void installCrashHandler() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                saveCrashLog("UNCAUGHT: " + Log.getStackTraceString(throwable));
            } catch (Throwable ignored) {
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable);
            }
        });
    }

    private void handleThrowable(Throwable t) {
        String text = "CAUGHT in " + TAG + ": " + Log.getStackTraceString(t);
        saveCrashLog(text);
        sLastCrash = text;
        if (!isFinishing()) {
            showCrashDialog(text);
        }
    }

    private void saveCrashLog(String text) {
        String timestamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(new Date());
        String entry = "---- " + timestamp + " ----\n" + text + "\n\n";
        File[] candidates = new File[]{
                new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS), CRASH_FILE_NAME),
                new File(getExternalFilesDir(null), CRASH_FILE_NAME)
        };
        for (File f : candidates) {
            try {
                FileWriter writer = new FileWriter(f, true);
                writer.write(entry);
                writer.close();
                return;
            } catch (Throwable ignored) {
                // Try the next candidate.
            }
        }
    }

    private String readPendingCrash() {
        if (sLastCrash != null) {
            return sLastCrash;
        }
        File f = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), CRASH_FILE_NAME);
        try {
            if (f.isFile() && f.length() > 0) {
                java.util.Scanner scanner = new java.util.Scanner(f, "UTF-8")
                        .useDelimiter("\\A");
                return scanner.hasNext() ? scanner.next() : null;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void showPendingCrashIfAny() {
        if (sCrashDialogShown) {
            return;
        }
        String pending = readPendingCrash();
        if (pending != null && !pending.isEmpty()) {
            sCrashDialogShown = true;
            showCrashDialog(pending);
        }
    }

    private void showCrashDialog(String text) {
        try {
            AlertDialog dialog = new AlertDialog.Builder(this)
                    .setTitle("启动出错")
                    .setMessage(text)
                    .setPositiveButton("分享错误", (d, w) -> {
                        Intent send = new Intent(Intent.ACTION_SEND);
                        send.setType("text/plain");
                        send.putExtra(Intent.EXTRA_TEXT, text);
                        startActivity(Intent.createChooser(send, "分享错误信息"));
                    })
                    .setNeutralButton("清除记录", (d, w) -> {
                        try {
                            File f = new File(Environment.getExternalStoragePublicDirectory(
                                    Environment.DIRECTORY_DOWNLOADS), CRASH_FILE_NAME);
                            if (f.isFile()) {
                                f.delete();
                            }
                        } catch (Throwable ignored) {
                        }
                        sLastCrash = null;
                    })
                    .setNegativeButton("关闭", null)
                    .create();
            dialog.show();
        } catch (Throwable ignored) {
        }
    }
}
