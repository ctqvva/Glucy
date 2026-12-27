package tk.glucodata;

import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.media.AudioManager;
import android.media.ToneGenerator;

import java.lang.ref.WeakReference;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/** Optional phone feedback for a local BLE link, independent of speech and glucose alarms. */
public final class SensorConnectionSound {
    private static final String PREFS = "tk.glucodata_preferences";
    private static final String KEY = "voice_sensor_connection_sound";

    public static boolean isEnabled(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false);
    }

    public static void setEnabled(Context context, boolean enabled) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, enabled).apply();
    }

    // One per driver. A reconnect can reuse the same GATT. Do not retain a closed transport.
    private volatile WeakReference<BluetoothGatt> link;
    private final Executor worker;

    SensorConnectionSound(Executor worker) {
        this.worker = worker;
    }

    synchronized void onStateChange(SuperGattCallback driver, BluetoothGatt gatt, int status, int state) {
        if (Applic.isWearable || gatt == null) return;
        if (state == BluetoothProfile.STATE_DISCONNECTED) {
            if (link != null && link.get() == gatt) link = null;
            return;
        }
        if (state != BluetoothProfile.STATE_CONNECTED || status != BluetoothGatt.GATT_SUCCESS
                || driver.stop || driver.mBluetoothGatt != gatt || (link != null && link.get() == gatt)) return;

        final var connected = new WeakReference<>(gatt);
        link = connected;
        // Keep preferences and audio setup off the Bluetooth callback thread.
        worker.execute(() -> {
            try {
                if (Applic.app != null && isEnabled(Applic.app) && link == connected
                        && !driver.stop && driver.mBluetoothGatt == gatt) {
                    play();
                }
            } catch (RuntimeException e) {
                Log.stack("SensorConnectionSound", "Connection tone unavailable", e);
            }
        });
    }

    private static void play() {
        var tone = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80);
        try {
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 200);
        } finally {
            Applic.scheduler.schedule(tone::release, 300, TimeUnit.MILLISECONDS);
        }
    }
}
