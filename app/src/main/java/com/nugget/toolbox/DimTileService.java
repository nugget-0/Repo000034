package com.nugget.toolbox;

import android.content.SharedPreferences;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Quick settings tile: pull down the notification shade and tap to turn Extra dim on or off. */
public class DimTileService extends TileService {
    private SharedPreferences prefs() { return getSharedPreferences(BatteryService.PREFS, MODE_PRIVATE); }

    @Override
    public void onStartListening() { update(); }

    @Override
    public void onClick() {
        if (BatteryService.instance == null) { update(); return; }
        boolean on = !prefs().getBoolean("w_dim_on", false);
        prefs().edit().putBoolean("w_dim_on", on).apply();
        update();
    }

    private void update() {
        Tile t = getQsTile();
        if (t == null) return;
        if (BatteryService.instance == null) {
            t.setState(Tile.STATE_UNAVAILABLE);
            if (android.os.Build.VERSION.SDK_INT >= 29) t.setSubtitle("Turn on in Nugget Toolbox");
        } else {
            boolean on = prefs().getBoolean("w_dim_on", false);
            t.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
            if (android.os.Build.VERSION.SDK_INT >= 29)
                t.setSubtitle(on ? Math.round(prefs().getFloat("w_dim_level", 50f)) + "%" : "Off");
        }
        t.updateTile();
    }
}
