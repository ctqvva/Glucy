package tk.glucodata;

import static android.bluetooth.BluetoothProfile.STATE_CONNECTED;
import static android.bluetooth.BluetoothProfile.STATE_DISCONNECTED;
import static org.junit.Assert.*;

import android.bluetooth.BluetoothGatt;
import java.util.ArrayDeque;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowToneGenerator;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 32, application = AccuGattCallbackTests.TestApp.class,
        shadows = {AccuGattCallbackTests.NativeStub.class, AccuGattCallbackTests.Radio.class})
public class SensorConnectionSoundTests {
    private final ArrayDeque<Runnable> pending = new ArrayDeque<>();
    private final SensorConnectionSound sound = new SensorConnectionSound(pending::add);
    private SuperGattCallback driver;
    private BluetoothGatt gatt;

    @Before public void setup() {
        Applic.app = (Applic) RuntimeEnvironment.getApplication();
        driver = new SuperGattCallback("SYNTHETIC", 1L, 0) {};
        driver.mBluetoothGatt = gatt = Shadow.newInstanceOf(BluetoothGatt.class);
    }

    private void drain() {
        while (!pending.isEmpty()) pending.remove().run();
    }

    @Test public void optInPlaysOncePerLocalConnectionIncludingReusedGatt() {
        assertFalse(SensorConnectionSound.isEnabled(Applic.app));
        sound.onStateChange(driver, gatt, 0, STATE_CONNECTED);
        drain();
        assertTrue(ShadowToneGenerator.getPlayedTones().isEmpty());

        SensorConnectionSound.setEnabled(Applic.app, true);
        for (int i = 1; i <= 2; i++) {
            sound.onStateChange(driver, gatt, 19, STATE_DISCONNECTED);
            sound.onStateChange(driver, gatt, 0, STATE_CONNECTED);
            sound.onStateChange(driver, gatt, 0, STATE_CONNECTED);
            drain();
            assertEquals(Applic.isWearable ? 0 : i, ShadowToneGenerator.getPlayedTones().size());
        }
    }

    @Test public void failedStoppedReplacedAndDisconnectedLinksStaySilent() {
        SensorConnectionSound.setEnabled(Applic.app, true);
        sound.onStateChange(driver, gatt, 133, STATE_CONNECTED);
        driver.stop = true;
        sound.onStateChange(driver, gatt, 0, STATE_CONNECTED);
        driver.stop = false;
        assertTrue(pending.isEmpty());
        sound.onStateChange(driver, gatt, 0, STATE_CONNECTED);
        var replacement = Shadow.newInstanceOf(BluetoothGatt.class);
        driver.mBluetoothGatt = replacement;
        drain();
        sound.onStateChange(driver, gatt, 0, STATE_CONNECTED);
        assertTrue(pending.isEmpty());
        sound.onStateChange(driver, replacement, 0, STATE_CONNECTED);
        sound.onStateChange(driver, replacement, 0, STATE_DISCONNECTED);
        drain();
        assertTrue(ShadowToneGenerator.getPlayedTones().isEmpty());
    }
}
