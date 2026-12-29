package com.n2k02.ytmvpn;

import static org.junit.Assert.assertEquals;

import android.content.Context;
import android.content.ContextWrapper;
import android.net.ConnectivityManager;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowConnectivityManager;

import java.util.concurrent.atomic.AtomicInteger;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class NetworkWatchTest {
    private final Context context = RuntimeEnvironment.getApplication();
    private final AtomicInteger changes = new AtomicInteger();

    @Test
    public void tellsTheEngineAboutEveryNewNetwork() {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        ShadowConnectivityManager shadow = Shadow.extract(manager);
        VpnPatch.watchNetwork(context, changes::incrementAndGet);
        assertEquals(1, shadow.getNetworkCallbacks().size());
        ConnectivityManager.NetworkCallback callback = shadow.getNetworkCallbacks().iterator().next();
        int before = changes.get();
        callback.onAvailable(manager.getActiveNetwork());
        callback.onLost(manager.getActiveNetwork());
        callback.onAvailable(manager.getActiveNetwork());
        assertEquals(before + 2, changes.get());
    }

    @Test
    public void worksWithoutThePermission() {
        VpnPatch.watchNetwork(new ContextWrapper(context) {
            @Override
            public Object getSystemService(String name) {
                throw new SecurityException("no permission");
            }
        }, changes::incrementAndGet);
        assertEquals(0, changes.get());
    }
}
