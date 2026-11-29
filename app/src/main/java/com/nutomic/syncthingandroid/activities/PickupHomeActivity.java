package com.nutomic.syncthingandroid.activities;

import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.widget.Button;
import android.widget.TextView;

import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.onboarding.OnboardingActivity;
import com.nutomic.syncthingandroid.service.SyncthingService;
import com.nutomic.syncthingandroid.util.PermissionUtil;

/**
 * "码传" home screen: the simple send/receive entry point shown on app
 * launch. The full Syncthing folder-sync UI stays available behind the
 * "advanced mode" entry for power users.
 */
public class PickupHomeActivity extends ThemedAppCompatActivity {

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_pickup_home);

        Button btnSend = findViewById(R.id.btn_send);
        Button btnReceive = findViewById(R.id.btn_receive);
        TextView btnAdvanced = findViewById(R.id.btn_advanced);

        btnSend.setOnClickListener(v -> startActivity(new Intent(this, SendPickupActivity.class)));
        btnReceive.setOnClickListener(v -> startActivity(new Intent(this, ReceivePickupActivity.class)));
        btnAdvanced.setOnClickListener(v -> startActivity(new Intent(this, MainActivity.class)));
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Same guard as MainActivity: route to onboarding when storage access
        // is missing (first run or permission revoked).
        if (!PermissionUtil.haveStoragePermission(this)) {
            startActivity(new Intent(this, OnboardingActivity.class));
            finish();
            return;
        }
        startSyncService();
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
}
