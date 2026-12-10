package ec0.android;

import android.content.Intent;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

public final class Ec0TileServices {
    private Ec0TileServices() {}

    public static final class FocusSyncTileService extends TileService {
        @Override
        public void onClick() {
            boolean on = RustBridge.toggleFocusMode();
            Tile t = getQsTile();
            if (t != null) {
                t.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
                t.updateTile();
            }
        }
    }

    public static final class PushClipboardTileService extends TileService {
        @Override
        public void onClick() {
            Intent i = new Intent(this, Ec0QuickShareActivity.class)
                    .setAction(Ec0QuickShareActivity.ACTION_QUICK_PUSH_CLIPBOARD)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivityAndCollapse(i);
        }
    }
}
