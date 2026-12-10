package ec0.android;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

/** Translucent zero-UI trampoline routing Android Share Sheet, PROCESS_TEXT, and Quick Actions directly to Rust. */
public final class Ec0QuickShareActivity extends Activity {
    public static final String ACTION_QUICK_PUSH_CLIPBOARD = "ec0.android.action.QUICK_PUSH_CLIPBOARD";
    public static final String ACTION_QUICK_TOGGLE_FOCUS = "ec0.android.action.QUICK_TOGGLE_FOCUS";

    private boolean pendingClipboardPush = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        String action = intent != null ? intent.getAction() : "";

        if (ACTION_QUICK_PUSH_CLIPBOARD.equals(action)) {
            pendingClipboardPush = true;
            return;
        }
        if (ACTION_QUICK_TOGGLE_FOCUS.equals(action)) {
            boolean enabled = RustBridge.toggleFocusMode();
            Toast.makeText(this, enabled ? "Focus synced ON" : "Focus synced OFF", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        if (Intent.ACTION_PROCESS_TEXT.equals(action)) {
            CharSequence seq = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT);
            if (seq != null && seq.length() > 0) {
                RustBridge.pushClipboardToPc(seq.toString());
                Toast.makeText(this, "Sent selection to PC", Toast.LENGTH_SHORT).show();
            }
            finish();
            return;
        }

        String text = intent != null ? intent.getStringExtra(Intent.EXTRA_TEXT) : "";
        Uri stream = intent != null ? intent.getParcelableExtra(Intent.EXTRA_STREAM) : null;
        String decision = RustBridge.routeQuickShare(true, text != null ? text : "", stream != null ? stream.toString() : "");
        Toast.makeText(this, "ec0: " + decision, Toast.LENGTH_SHORT).show();
        finish();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && pendingClipboardPush) {
            pendingClipboardPush = false;
            ClipboardManager cm = getSystemService(ClipboardManager.class);
            if (cm != null && cm.hasPrimaryClip()) {
                ClipData clip = cm.getPrimaryClip();
                if (clip != null && clip.getItemCount() > 0) {
                    CharSequence txt = clip.getItemAt(0).coerceToText(this);
                    if (txt != null && txt.length() > 0) {
                        RustBridge.pushClipboardToPc(txt.toString());
                        Toast.makeText(this, "Clipboard sent to PC", Toast.LENGTH_SHORT).show();
                    }
                }
            }
            finish();
        }
    }
}
