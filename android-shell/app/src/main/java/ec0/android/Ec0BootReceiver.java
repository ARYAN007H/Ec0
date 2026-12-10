package ec0.android;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class Ec0BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        String storeDir = context.getFilesDir().getAbsolutePath() + "/ec0";
        if (RustBridge.shouldAutoStartOnBoot(storeDir)) {
            context.startForegroundService(new Intent(context, Ec0CompanionService.class));
        }
    }
}
