package com.nutomic.syncthingandroid.activities;

import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.IBinder;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.preference.PreferenceManager;

import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.model.Device;
import com.nutomic.syncthingandroid.model.Folder;
import com.nutomic.syncthingandroid.onboarding.OnboardingActivity;
import com.nutomic.syncthingandroid.service.Constants;
import com.nutomic.syncthingandroid.service.RestApi;
import com.nutomic.syncthingandroid.service.SyncthingService;
import com.nutomic.syncthingandroid.util.PermissionUtil;
import com.nutomic.syncthingandroid.util.PickupUtil;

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
 * Also carries a lightweight crash reporter plus an orphan sweep: leftover
 * temporary pickup folders/devices from crashed or cancelled sessions are
 * removed on every launch once the engine is active.
 */
public class PickupHomeActivity extends SyncthingActivity
        implements SyncthingService.OnServiceStateChangeListener {

    private static final String TAG = "PickupHomeActivity";
    private static final String CRASH_FILE_NAME = "qrdrop_crash.txt";

    private static String sLastCrash = null;
    private static boolean sCrashDialogShown = false;
    private static boolean sOrphanSweepDone = false;
    private int mTitleTaps = 0;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        installCrashHandler();
        super.onCreate(savedInstanceState);
        try {
            setContentView(R.layout.activity_pickup_home);

            // 码传's core use case is remote transfer over mobile data. The
            // upstream defaults are "WiFi only" + "no metered WiFi" + "respect
            // battery saver", which make the engine sleep on hotspots/power
            // saving. 码传 needs the engine ready on ANY network.
            SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(this);
            sp.edit()
                    .putBoolean(Constants.PREF_RUN_ON_WIFI, true)
                    .putBoolean(Constants.PREF_RUN_ON_MOBILE_DATA, true)
                    .putBoolean(Constants.PREF_RUN_ON_METERED_WIFI, true)
                    .putBoolean(Constants.PREF_RUN_ON_ROAMING, true)
                    .putBoolean(Constants.PREF_RUN_IN_FLIGHT_MODE, true)
                    .putBoolean(Constants.PREF_RESPECT_BATTERY_SAVING, false)
                    .putString(Constants.PREF_POWER_SOURCE, Constants.PowerSource.CHARGER_BATTERY)
                    .apply();

            Button btnSend = findViewById(R.id.btn_send);
            Button btnReceive = findViewById(R.id.btn_receive);
            TextView btnAdvanced = findViewById(R.id.btn_advanced);

            btnSend.setOnClickListener(v -> startActivity(new Intent(this, SendPickupActivity.class)));
            btnReceive.setOnClickListener(v -> startActivity(new Intent(this, ReceivePickupActivity.class)));
            btnAdvanced.setOnClickListener(v -> startActivity(new Intent(this, MainActivity.class)));

            // 彩蛋:连点 5 下标题,显示高级模式入口(平时隐藏)。
            TextView tvTitle = findViewById(R.id.tv_title);
            tvTitle.setOnClickListener(v -> {
                mTitleTaps++;
                if (mTitleTaps >= 5) {
                    mTitleTaps = 0;
                    TextView advanced = findViewById(R.id.btn_advanced);
                    advanced.setVisibility(View.VISIBLE);
                }
            });
        } catch (Throwable t) {
            handleThrowable(t);
        }
    }

    @Override
    public void onServiceConnected(ComponentName componentName, IBinder iBinder) {
        super.onServiceConnected(componentName, iBinder);
        getService().registerOnServiceStateChangeListener(this);
    }

    @Override
    public void onServiceDisconnected(ComponentName componentName) {
        if (getService() != null) {
            getService().unregisterOnServiceStateChangeListener(this);
        }
        super.onServiceDisconnected(componentName);
    }

    @Override
    public void onServiceStateChange(SyncthingService.State currentState) {
        if (currentState == SyncthingService.State.ACTIVE) {
            sweepOrphans();
        }
    }

    /**
     * Removes leftover temporary pickup folders/devices from crashed or
     * cancelled sessions. Only touches folders with the "pickup-" id prefix
     * and devices named "码传*", so user-created sync folders are safe.
     */
    private void sweepOrphans() {
        if (sOrphanSweepDone) {
            return;
        }
        sOrphanSweepDone = true;
        new Thread(() -> {
            try {
                RestApi api = getApi();
                if (api == null) {
                    return;
                }
                String brand = "码传";
                for (Folder f : api.getFolders()) {
                    if (f.id != null && f.id.startsWith("pickup-")) {
                        api.removeFolder(f.id);
                    }
                }
                for (Device d : api.getDevices(false)) {
                    if (d.name != null && d.name.startsWith(brand)) {
                        api.removeDevice(d.deviceID);
                    }
                }
                PickupUtil.clearDirectory(PickupUtil.getOutboxDir(this));
                Log.i(TAG, "Orphan sweep completed");
            } catch (Throwable t) {
                Log.w(TAG, "Orphan sweep failed: " + t);
            }
        }).start();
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
        Thread.setDefaultUncaughtExceptionHandler(null);
        super.onDestroy();
    }

    /**
     * Mirror of MainActivity: make sure the sync service is running so the
     * pickup pages can bind to it.
     */
    private void startSyncService() {
        Intent serviceIntent = new Intent(this, SyncthingService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(serviceIntent);
        } else {
            startService(serviceIntent);
        }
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
