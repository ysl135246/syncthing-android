package com.nutomic.syncthingandroid.activities;

import android.content.ComponentName;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import com.google.common.collect.ImmutableMap;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.MultiFormatWriter;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.http.GetRequest;
import com.nutomic.syncthingandroid.model.Device;
import com.nutomic.syncthingandroid.model.Folder;
import com.nutomic.syncthingandroid.service.Constants;
import com.nutomic.syncthingandroid.service.RestApi;
import com.nutomic.syncthingandroid.service.SyncthingService;
import com.nutomic.syncthingandroid.util.PickupUtil;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * "码传" sender page: pick files, generate a temporary send-only folder and
 * show a pickup QR code. The receiver scans the QR code, both devices pair
 * automatically and the temporary folder/device entries are removed once
 * the transfer finished.
 */
public class SendPickupActivity extends SyncthingActivity
        implements SyncthingService.OnServiceStateChangeListener {

    private static final String TAG = "SendPickupActivity";

    private static final int REQ_PICK_FILES = 9001;
    private static final long POLL_INTERVAL_MS = 3000;
    private static final long WAIT_TIMEOUT_MS = 30 * 60 * 1000;

    private enum Phase { IDLE, PREPARING, WAITING, TRANSFERRING, DONE }

    private Phase mPhase = Phase.IDLE;
    private String mFolderId;
    private String mPickupCode;
    private String mSenderDeviceId;
    private String mReceiverDeviceId;
    private boolean mOutboxHasFiles = false;
    private boolean mPendingStart = false;
    private long mEngineWaitStart = 0;
    private long mWaitDeadline = 0;

    private final List<String> mFileNames = new ArrayList<>();
    private final Set<String> mPreExistingPending = new HashSet<>();

    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private TextView mTvStatus;
    private TextView mTvCode;
    private TextView mTvFiles;
    private ImageView mImgQr;
    private Button mBtnPick;
    private Button mBtnCancel;

    private final Runnable mPollTask = new Runnable() {
        @Override
        public void run() {
            pollTick();
        }
    };

    private final Runnable mWaitTimeoutTask = new Runnable() {
        @Override
        public void run() {
            cleanupAndFinish(getString(R.string.pickup_send_timeout));
        }
    };

    private final Runnable mEngineTick = new Runnable() {
        @Override
        public void run() {
            if (mPhase != Phase.PREPARING || !mPendingStart) {
                return;
            }
            long secs = (SystemClock.elapsedRealtime() - mEngineWaitStart) / 1000;
            String stateName = (getService() != null)
                    ? getService().getCurrentState().toString() : "UNKNOWN";
            mTvStatus.setText(getString(R.string.pickup_engine_starting_elapsed, secs, stateName));
            startPickupFolder();
            mHandler.postDelayed(this, 1000);
        }
    };

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_pickup_send);

        mTvStatus = findViewById(R.id.tv_status);
        mTvCode = findViewById(R.id.tv_code);
        mTvFiles = findViewById(R.id.tv_files);
        mImgQr = findViewById(R.id.img_qr);
        mBtnPick = findViewById(R.id.btn_pick);
        mBtnCancel = findViewById(R.id.btn_cancel);

        mBtnPick.setOnClickListener(v -> pickFiles());
        mBtnCancel.setOnClickListener(v -> cleanupAndFinish(getString(R.string.pickup_send_cancelled)));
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
        if (currentState == SyncthingService.State.ACTIVE && mPendingStart) {
            mPendingStart = false;
            startPickupFolder();
        }
    }

    @Override
    protected void onDestroy() {
        mHandler.removeCallbacks(mPollTask);
        mHandler.removeCallbacks(mWaitTimeoutTask);
        mHandler.removeCallbacks(mEngineTick);
        if (mPhase == Phase.WAITING) {
            // Nobody scanned yet, nothing transferred - clean up silently.
            cleanupConfigAndFiles();
        }
        if (getService() != null) {
            getService().unregisterOnServiceStateChangeListener(this);
        }
        super.onDestroy();
    }

    private void pickFiles() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(Intent.createChooser(intent,
                getString(R.string.pickup_send_pick_files)), REQ_PICK_FILES);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_FILES || resultCode != RESULT_OK || data == null) {
            return;
        }
        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                Uri uri = data.getClipData().getItemAt(i).getUri();
                if (uri != null) {
                    uris.add(uri);
                }
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) {
            return;
        }
        mPhase = Phase.PREPARING;
        updateUi();
        mTvStatus.setText(R.string.pickup_send_preparing);
        copyFilesToOutbox(uris);
    }

    private void copyFilesToOutbox(final List<Uri> uris) {
        final File outbox = PickupUtil.getOutboxDir(this);
        if (outbox == null) {
            cleanupAndFinish(getString(R.string.pickup_error));
            return;
        }
        PickupUtil.clearDirectory(outbox);
        mFileNames.clear();
        new Thread(() -> {
            try {
                int index = 0;
                for (Uri uri : uris) {
                    String name = queryDisplayName(uri);
                    if (name == null || name.contains("/") || name.contains("\\")) {
                        name = "file-" + (++index);
                    }
                    File target = new File(outbox, name);
                    // Avoid overwriting a file with the same name.
                    int collision = 1;
                    while (target.exists()) {
                        String nameOnly = name;
                        String extension = "";
                        int dot = name.lastIndexOf('.');
                        if (dot > 0) {
                            nameOnly = name.substring(0, dot);
                            extension = name.substring(dot);
                        }
                        target = new File(outbox, nameOnly + " (" + (collision++) + ")" + extension);
                    }
                    InputStream in = getContentResolver().openInputStream(uri);
                    if (in == null) {
                        continue;
                    }
                    BufferedInputStream bin = new BufferedInputStream(in);
                    BufferedOutputStream bout = new BufferedOutputStream(new FileOutputStream(target));
                    byte[] buffer = new byte[65536];
                    int read;
                    while ((read = bin.read(buffer)) > 0) {
                        bout.write(buffer, 0, read);
                    }
                    bout.flush();
                    bout.close();
                    bin.close();
                    mFileNames.add(name);
                }
            } catch (Exception e) {
                mHandler.post(() -> cleanupAndFinish(getString(R.string.pickup_error)));
                return;
            }
            mHandler.post(this::startPickupFolder);
        }).start();
    }

    private String queryDisplayName(Uri uri) {
        Cursor cursor = getContentResolver().query(uri, null, null, null, null);
        if (cursor == null) {
            return null;
        }
        try {
            int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
            if (idx >= 0 && cursor.moveToFirst()) {
                return cursor.getString(idx);
            }
        } finally {
            cursor.close();
        }
        return null;
    }

    /**
     * Snapshot already-pending devices BEFORE the QR code is shown. The
     * receiver can only learn about us from the QR code, so any device that
     * becomes pending afterwards is guaranteed to be our receiver, while
     * everything in the snapshot predates the pickup and must be ignored.
     */
    private void startPickupFolder() {
        if (mPhase != Phase.PREPARING) {
            return;
        }
        RestApi api = getApi();
        if (api == null) {
            // Engine is still starting - retry every second until it is up.
            mPendingStart = true;
            if (mEngineWaitStart == 0) {
                mEngineWaitStart = SystemClock.elapsedRealtime();
                mTvStatus.setText(R.string.pickup_engine_starting);
            }
            mHandler.removeCallbacks(mEngineTick);
            mHandler.postDelayed(mEngineTick, 1000);
            return;
        }
        mPreExistingPending.clear();
        new GetRequest(this, api.getUrl(), GetRequest.URI_PENDING_DEVICES, api.getApiKey(), null,
                result -> {
                    try {
                        JsonObject json = new JsonParser().parse(result).getAsJsonObject();
                        for (java.util.Map.Entry<String, JsonElement> entry : json.entrySet()) {
                            if (entry.getKey() != null) {
                                mPreExistingPending.add(entry.getKey());
                            }
                        }
                    } catch (Throwable ignored) {
                        // Keep an empty snapshot on malformed answers.
                    }
                    runOnUiThread(this::createFolderAndShowQr);
                }, error -> runOnUiThread(this::createFolderAndShowQr));
    }

    /**
     * Creates the temporary send-only folder and shows the pickup QR code.
     * Called on the main thread once the pending-device snapshot is taken.
     */
    private void createFolderAndShowQr() {
        if (mPhase != Phase.PREPARING) {
            return;
        }
        RestApi api = getApi();
        if (api == null) {
            mPendingStart = true;
            mTvStatus.setText(R.string.pickup_engine_starting);
            return;
        }
        try {
            Device self = api.getLocalDevice();
            mSenderDeviceId = self.deviceID;
            mFolderId = PickupUtil.generateFolderId();
            mPickupCode = PickupUtil.generatePickupCode();

            File outbox = PickupUtil.getOutboxDir(this);
            mOutboxHasFiles = PickupUtil.countFiles(outbox) > 0;

            Folder folder = new Folder();
            folder.id = mFolderId;
            folder.label = "码传-" + mPickupCode;
            folder.path = outbox.getAbsolutePath();
            folder.type = Constants.FOLDER_TYPE_SEND_ONLY;
            folder.addDevice(self);
            api.addFolder(folder);

            String payload = PickupUtil.buildQrPayload(mSenderDeviceId, mFolderId, mPickupCode);
            Bitmap qr = generateQrBitmap(payload, 600);
            if (qr != null) {
                mImgQr.setImageBitmap(qr);
            }
            mTvCode.setText(mPickupCode);
            mTvFiles.setText(getString(R.string.pickup_send_files_label) + "\n"
                    + android.text.TextUtils.join("\n", mFileNames));

            mPhase = Phase.WAITING;
            mWaitDeadline = SystemClock.elapsedRealtime() + WAIT_TIMEOUT_MS;
            mTvStatus.setText(R.string.pickup_send_wait_scan);
            updateUi();
            mHandler.removeCallbacks(mPollTask);
            mHandler.removeCallbacks(mWaitTimeoutTask);
            mHandler.postDelayed(mPollTask, POLL_INTERVAL_MS);
            mHandler.postDelayed(mWaitTimeoutTask, WAIT_TIMEOUT_MS);
        } catch (Exception e) {
            cleanupAndFinish(getString(R.string.pickup_error));
        }
    }

    private void pollTick() {
        if (mPhase == Phase.WAITING) {
            if (SystemClock.elapsedRealtime() > mWaitDeadline) {
                cleanupAndFinish(getString(R.string.pickup_send_timeout));
                return;
            }
            queryPendingDevices();
        } else if (mPhase == Phase.TRANSFERRING) {
            queryReceiverCompletion();
        } else {
            return;
        }
        mHandler.postDelayed(mPollTask, POLL_INTERVAL_MS);
    }

    /**
     * Sender side: the receiver adds us as a device and connects. Until we
     * accept it, it shows up under /rest/cluster/pending/devices. Devices
     * from the pre-QR snapshot are ignored.
     */
    private void queryPendingDevices() {
        final RestApi api = getApi();
        if (api == null || mSenderDeviceId == null) {
            return;
        }
        new GetRequest(this, api.getUrl(), GetRequest.URI_PENDING_DEVICES, api.getApiKey(), null,
                result -> {
                    if (mPhase != Phase.WAITING) {
                        return;
                    }
                    try {
                        JsonObject json = new JsonParser().parse(result).getAsJsonObject();
                        String candidate = null;
                        for (java.util.Map.Entry<String, JsonElement> entry : json.entrySet()) {
                            String deviceId = entry.getKey();
                            if (deviceId == null) {
                                continue;
                            }
                            if (deviceId.equals(mSenderDeviceId) || mPreExistingPending.contains(deviceId)) {
                                continue;
                            }
                            boolean alreadyConfigured = false;
                            for (Device d : api.getDevices(false)) {
                                if (d.deviceID.equals(deviceId)) {
                                    alreadyConfigured = true;
                                    break;
                                }
                            }
                            if (!alreadyConfigured && candidate == null) {
                                candidate = deviceId;
                            }
                        }
                        if (candidate != null) {
                            acceptReceiver(candidate);
                        }
                    } catch (Exception ignored) {
                        // Malformed answer - retry on next tick.
                    }
                }, error -> { });
    }

    private void acceptReceiver(String deviceId) {
        RestApi api = getApi();
        if (api == null) {
            return;
        }
        mReceiverDeviceId = deviceId;
        Device receiver = new Device();
        receiver.deviceID = deviceId;
        receiver.name = "码传收件人-" + mPickupCode;
        receiver.addresses = new ArrayList<>(Collections.singletonList("dynamic"));
        receiver.compression = "metadata";
        api.updateDevice(receiver);

        Folder folder = api.getFolderByID(mFolderId);
        if (folder != null) {
            folder.addDevice(receiver);
            api.updateFolder(folder);
        }

        mPhase = Phase.TRANSFERRING;
        mHandler.removeCallbacks(mWaitTimeoutTask);
        mImgQr.setVisibility(View.INVISIBLE);
        mTvCode.setVisibility(View.GONE);
        mTvStatus.setText(R.string.pickup_send_connecting);
        if (!mOutboxHasFiles) {
            // Nothing to transfer - finish immediately.
            onDelivered();
        }
    }

    /**
     * Sender side: /rest/db/completion tells how much of the folder the
     * receiver already has. 100% means everything was transferred.
     */
    private void queryReceiverCompletion() {
        final RestApi api = getApi();
        if (api == null || mReceiverDeviceId == null) {
            return;
        }
        new GetRequest(this, api.getUrl(), GetRequest.URI_DB_COMPLETION, api.getApiKey(),
                ImmutableMap.of("device", mReceiverDeviceId, "folder", mFolderId),
                result -> {
                    if (mPhase != Phase.TRANSFERRING) {
                        return;
                    }
                    try {
                        JsonObject json = new JsonParser().parse(result).getAsJsonObject();
                        double completion = json.has("completion")
                                ? json.get("completion").getAsDouble() : 0;
                        int percent = (int) Math.min(100, Math.floor(completion));
                        mTvStatus.setText(getString(R.string.pickup_send_transferring, percent));
                        if (percent >= 100) {
                            onDelivered();
                        }
                    } catch (Exception ignored) {
                        // Malformed answer - retry on next tick.
                    }
                }, error -> { });
    }

    private void onDelivered() {
        mPhase = Phase.DONE;
        mHandler.removeCallbacks(mPollTask);
        mHandler.removeCallbacks(mWaitTimeoutTask);
        mTvStatus.setText(R.string.pickup_send_delivered);
        mBtnCancel.setVisibility(View.GONE);
        mHandler.postDelayed(() -> {
            cleanupConfigAndFiles();
            mTvStatus.setText(R.string.pickup_send_clean_done);
            Toast.makeText(this, R.string.pickup_send_clean_done, Toast.LENGTH_LONG).show();
        }, 3000);
    }

    /**
     * Removes the temporary folder and device entries. The REST calls can
     * fail while the engine is still starting (this is exactly what left a
     * stuck 0% folder behind in an earlier build), so removal is retried on
     * a background thread until the folder is confirmed gone. Files are
     * only cleared after a confirmed removal - anything left over is mopped
     * up by the home screen orphan sweep on the next app launch.
     */
    private void cleanupConfigAndFiles() {
        final String folderId = mFolderId;
        final String receiverId = mReceiverDeviceId;
        final SendPickupActivity activity = this;
        new Thread(() -> {
            RestApi api = getApi();
            boolean removed = false;
            for (int i = 0; i < 6 && !removed; i++) {
                if (api != null && folderId != null) {
                    try {
                        api.removeFolder(folderId);
                        if (receiverId != null) {
                            api.removeDevice(receiverId);
                        }
                    } catch (Throwable ignored) {
                    }
                    try {
                        removed = (api.getFolderByID(folderId) == null);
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
                PickupUtil.clearDirectory(PickupUtil.getOutboxDir(activity));
            }
        }).start();
    }

    private void cleanupAndFinish(String toastMessage) {
        mHandler.removeCallbacks(mPollTask);
        mHandler.removeCallbacks(mWaitTimeoutTask);
        cleanupConfigAndFiles();
        Toast.makeText(this, toastMessage, Toast.LENGTH_LONG).show();
        finish();
    }

    private void updateUi() {
        mBtnPick.setEnabled(mPhase == Phase.IDLE);
        mBtnCancel.setVisibility(
                (mPhase == Phase.WAITING || mPhase == Phase.TRANSFERRING) ? View.VISIBLE : View.GONE);
        mImgQr.setVisibility(mPhase == Phase.WAITING ? View.VISIBLE : View.INVISIBLE);
        mTvCode.setVisibility(mPhase == Phase.WAITING ? View.VISIBLE : View.GONE);
    }

    private Bitmap generateQrBitmap(String content, int size) {
        try {
            BitMatrix matrix = new MultiFormatWriter().encode(content, BarcodeFormat.QR_CODE,
                    size, size, ImmutableMap.of(EncodeHintType.MARGIN, 1));
            Bitmap bitmap = Bitmap.createBitmap(matrix.getWidth(), matrix.getHeight(),
                    Bitmap.Config.RGB_565);
            for (int x = 0; x < matrix.getWidth(); x++) {
                for (int y = 0; y < matrix.getHeight(); y++) {
                    bitmap.setPixel(x, y, matrix.get(x, y) ? Color.BLACK : Color.WHITE);
                }
            }
            return bitmap;
        } catch (WriterException e) {
            return null;
        }
    }
}
