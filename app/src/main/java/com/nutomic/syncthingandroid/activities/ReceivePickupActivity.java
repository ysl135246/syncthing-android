package com.nutomic.syncthingandroid.activities;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import com.google.common.collect.ImmutableMap;
import com.google.gson.Gson;
import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.http.GetRequest;
import com.nutomic.syncthingandroid.model.Device;
import com.nutomic.syncthingandroid.model.Folder;
import com.nutomic.syncthingandroid.model.FolderStatus;
import com.nutomic.syncthingandroid.service.Constants;
import com.nutomic.syncthingandroid.service.RestApi;
import com.nutomic.syncthingandroid.service.SyncthingService;
import com.nutomic.syncthingandroid.util.PickupUtil;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;

/**
 * "码传" receiver page: scan the sender's pickup QR code, automatically
 * accept the sender as device and the offered folder, receive the files
 * into Download/QRDrop and clean up the temporary config afterwards.
 *
 * Scanning starts immediately without waiting for the sync engine. If the
 * engine is still starting when the QR code was scanned, the pairing is
 * retried as soon as the engine becomes available.
 */
public class ReceivePickupActivity extends SyncthingActivity
        implements SyncthingService.OnServiceStateChangeListener {

    private static final String TAG = "ReceivePickupActivity";

    private static final int REQ_SCAN = 9101;
    private static final long POLL_INTERVAL_MS = 3000;

    private enum Phase { IDLE, SCANNING, CONNECTING, TRANSFERRING, DONE }

    private Phase mPhase = Phase.IDLE;
    private boolean mPendingPickup = false;
    private long mEngineWaitStart = 0;
    private PickupUtil.PickupPayload mPayload;
    private String mSenderDeviceId;
    private long mLastPollAt = 0;
    private long mLastPollBytes = 0;

    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private TextView mTvStatus;
    private TextView mTvDetail;
    private ProgressBar mProgressBar;
    private Button mBtnDone;
    private Button mBtnRescan;

    private final Runnable mPollTask = new Runnable() {
        @Override
        public void run() {
            pollTick();
        }
    };

    private final Runnable mEngineTick = new Runnable() {
        @Override
        public void run() {
            if (mPhase != Phase.CONNECTING || !mPendingPickup) {
                return;
            }
            long secs = (SystemClock.elapsedRealtime() - mEngineWaitStart) / 1000;
            String stateName = (getService() != null)
                    ? getService().getCurrentState().toString() : "UNKNOWN";
            mTvStatus.setText(getString(R.string.pickup_engine_starting_elapsed, secs, stateName));
            startPickup();
            mHandler.postDelayed(this, 1000);
        }
    };

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_pickup_receive);

        mTvStatus = findViewById(R.id.tv_status);
        mTvDetail = findViewById(R.id.tv_detail);
        mProgressBar = findViewById(R.id.progress_bar);
        mBtnDone = findViewById(R.id.btn_done);
        mBtnRescan = findViewById(R.id.btn_rescan);

        mBtnDone.setOnClickListener(v -> cleanupConfig());
        mBtnRescan.setOnClickListener(v -> startScanner());

        // Scanning does not need the sync engine - start right away.
        startScanner();
    }

    private void kickEngineWaitTicker() {
        if (mEngineWaitStart == 0) {
            mEngineWaitStart = SystemClock.elapsedRealtime();
            mTvStatus.setText(R.string.pickup_engine_starting);
            mProgressBar.setIndeterminate(true);
        }
        mHandler.removeCallbacks(mEngineTick);
        mHandler.postDelayed(mEngineTick, 1000);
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
        if (currentState == SyncthingService.State.ACTIVE && mPendingPickup) {
            mPendingPickup = false;
            startPickup();
        }
    }

    @Override
    protected void onDestroy() {
        mHandler.removeCallbacks(mPollTask);
        mHandler.removeCallbacks(mEngineTick);
        // Transfers keep running in the service even if this page is closed.
        if (getService() != null) {
            getService().unregisterOnServiceStateChangeListener(this);
        }
        super.onDestroy();
    }

    private void startScanner() {
        mPhase = Phase.SCANNING;
        mBtnRescan.setVisibility(View.GONE);
        mTvStatus.setText(R.string.pickup_receive_title_scan);
        startActivityForResult(QRScannerActivity.intent(this), REQ_SCAN);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_SCAN) {
            return;
        }
        if (resultCode != Activity.RESULT_OK || data == null) {
            // User closed the scanner.
            finish();
            return;
        }
        String payload = data.getStringExtra(QRScannerActivity.QR_RESULT_ARG);
        PickupUtil.PickupPayload parsed = PickupUtil.parseQrPayload(payload);
        if (parsed == null) {
            mTvStatus.setText(R.string.pickup_receive_invalid_code);
            mBtnRescan.setVisibility(View.VISIBLE);
            return;
        }
        mPayload = parsed;
        startPickup();
    }

    private boolean hasStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return ContextCompat.checkSelfPermission(this,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void startPickup() {
        if (mPayload == null || mPhase == Phase.TRANSFERRING || mPhase == Phase.DONE) {
            return;
        }
        if (!hasStoragePermission()) {
            mTvStatus.setText(R.string.pickup_receive_storage_needed);
            mBtnRescan.setVisibility(View.VISIBLE);
            return;
        }
        RestApi api = getApi();
        if (api == null) {
            // Engine is still starting - retry every second until it is up.
            mPendingPickup = true;
            mPhase = Phase.CONNECTING;
            kickEngineWaitTicker();
            return;
        }
        try {
            if (mPayload.senderDeviceId.equals(api.getLocalDevice().deviceID)) {
                // Scanned our own QR code.
                mTvStatus.setText(R.string.pickup_receive_invalid_code);
                mBtnRescan.setVisibility(View.VISIBLE);
                return;
            }
        } catch (Exception e) {
            mTvStatus.setText(R.string.pickup_error);
            mBtnRescan.setVisibility(View.VISIBLE);
            return;
        }

        mPhase = Phase.CONNECTING;
        mTvStatus.setText(R.string.pickup_receive_connecting);
        mProgressBar.setIndeterminate(false);

        mSenderDeviceId = mPayload.senderDeviceId;
        Device sender = new Device();
        sender.deviceID = mSenderDeviceId;
        sender.name = "码传发件人-" + mPayload.pickupCode;
        sender.addresses = new ArrayList<>(Collections.singletonList("dynamic"));
        sender.compression = "metadata";
        api.updateDevice(sender);

        File dir = PickupUtil.getReceiveDir(mPayload.folderId);
        Folder folder = new Folder();
        folder.id = mPayload.folderId;
        folder.label = "码传取件-" + mPayload.pickupCode;
        folder.path = dir.getAbsolutePath();
        folder.type = Constants.FOLDER_TYPE_RECEIVE_ONLY;
        folder.addDevice(sender);
        if (api.getFolderByID(folder.id) != null) {
            api.updateFolder(folder);
        } else {
            api.addFolder(folder);
        }

        mPhase = Phase.TRANSFERRING;
        mTvStatus.setText(R.string.pickup_receive_transferring_wait);
        mHandler.removeCallbacks(mPollTask);
        mHandler.postDelayed(mPollTask, POLL_INTERVAL_MS);
    }

    private void pollTick() {
        if (mPhase != Phase.TRANSFERRING) {
            return;
        }
        final RestApi api = getApi();
        if (api == null || mPayload == null) {
            mHandler.postDelayed(mPollTask, POLL_INTERVAL_MS);
            return;
        }
        new GetRequest(this, api.getUrl(), GetRequest.URI_DB_STATUS, api.getApiKey(),
                ImmutableMap.of("folder", mPayload.folderId),
                result -> {
                    if (mPhase != Phase.TRANSFERRING) {
                        return;
                    }
                    try {
                        FolderStatus status = new Gson().fromJson(result, FolderStatus.class);
                        if (status == null) {
                            return;
                        }
                        if (status.globalBytes > 0) {
                            int percent = (int) Math.min(100,
                                    status.inSyncBytes * 100 / status.globalBytes);
                            long now = SystemClock.elapsedRealtime();
                            String speedText = "--";
                            if (mLastPollAt > 0 && now > mLastPollAt) {
                                double secs = (now - mLastPollAt) / 1000.0;
                                long delta = status.inSyncBytes - mLastPollBytes;
                                if (delta > 0) {
                                    speedText = PickupUtil.formatBytes((long) (delta / secs)) + "/s";
                                }
                            }
                            mLastPollAt = now;
                            mLastPollBytes = status.inSyncBytes;
                            mProgressBar.setProgress(percent);
                            mTvDetail.setText(getString(R.string.pickup_receive_progress_detail,
                                    PickupUtil.formatBytes(status.inSyncBytes),
                                    PickupUtil.formatBytes(status.globalBytes)));
                            if (status.needBytes == 0 && "idle".equals(status.state)) {
                                onReceived();
                            } else {
                                mTvStatus.setText(getString(R.string.pickup_receive_transferring_speed,
                                        percent, speedText));
                            }
                        }
                    } catch (Exception ignored) {
                        // Malformed answer - retry on next tick.
                    }
                }, error -> { });
        mHandler.postDelayed(mPollTask, POLL_INTERVAL_MS);
    }

    private void onReceived() {
        mPhase = Phase.DONE;
        mHandler.removeCallbacks(mPollTask);
        mProgressBar.setProgress(100);
        int files = PickupUtil.countFiles(PickupUtil.getReceiveDir(mPayload.folderId));
        mTvStatus.setText(getString(R.string.pickup_receive_done, files));
        mTvDetail.setText("");
        mBtnDone.setVisibility(View.VISIBLE);
        mBtnRescan.setVisibility(View.GONE);
    }

    /**
     * Removes the temporary device and folder config. The REST calls can
     * fail while the engine is still starting, so removal is retried on a
     * background thread. The received files stay in Download/QRDrop.
     */
    private void cleanupConfig() {
        final PickupUtil.PickupPayload payload = mPayload;
        final String senderId = mSenderDeviceId;
        final ReceivePickupActivity activity = this;
        new Thread(() -> {
            RestApi api = getApi();
            boolean removed = false;
            for (int i = 0; i < 6 && !removed; i++) {
                if (api != null && payload != null) {
                    try {
                        if (senderId != null) {
                            api.removeDevice(senderId);
                        }
                        api.removeFolder(payload.folderId);
                    } catch (Throwable ignored) {
                    }
                    try {
                        removed = (api.getFolderByID(payload.folderId) == null);
                    } catch (Throwable ignored) {
                    }
                }
                if (!removed) {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException ignored) {
                    }
                    api = getApi();
                }
            }
            if (removed) {
                activity.runOnUiThread(() -> {
                    Toast.makeText(activity, R.string.pickup_receive_cleaned, Toast.LENGTH_LONG).show();
                    activity.finish();
                });
            } else {
                // Anything left over is mopped up by the home orphan sweep.
                activity.runOnUiThread(activity::finish);
            }
        }).start();
    }
}
