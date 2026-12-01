package com.gathin.tvhome;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Log;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Local addition (not upstream): looks for Home Assistant servers on the network by their zeroconf announcement
 * (_home-assistant._tcp), for PowerData when the stored address stops answering. Blocking; worker threads only.
 */
final class HomeAssistantFinder {
    private static final String TAG = "TvHome.Power";
    private static final String TYPE = "_home-assistant._tcp";

    private HomeAssistantFinder() {}

    /** "host:port" of each server announced within the timeout (IPv4 first), possibly empty. */
    @SuppressWarnings("deprecation")   // resolveService: its replacement needs API 34, the launcher runs from 26
    static List<String> find(Context context, long timeoutMs) {
        List<String> found = Collections.synchronizedList(new ArrayList<>());
        NsdManager nsd = (NsdManager) context.getApplicationContext().getSystemService(Context.NSD_SERVICE);
        if (nsd == null) return found;
        CountDownLatch done = new CountDownLatch(1);
        // One resolve at a time: older NsdManager refuses a second resolve while one is running.
        List<NsdServiceInfo> pending = Collections.synchronizedList(new ArrayList<>());
        final boolean[] resolving = {false};
        NsdManager.ResolveListener[] resolver = new NsdManager.ResolveListener[1];
        Runnable next = () -> {
            NsdServiceInfo info;
            synchronized (pending) {
                if (resolving[0] || pending.isEmpty()) return;
                info = pending.remove(0);
                resolving[0] = true;
            }
            try {
                nsd.resolveService(info, resolver[0]);
            } catch (Exception e) {
                synchronized (pending) { resolving[0] = false; }
            }
        };
        resolver[0] = new NsdManager.ResolveListener() {
            @Override
            public void onResolveFailed(NsdServiceInfo info, int error) {
                synchronized (pending) { resolving[0] = false; }
                next.run();
            }

            @Override
            public void onServiceResolved(NsdServiceInfo info) {
                InetAddress host = info.getHost();
                if (host != null && info.getPort() > 0) {
                    String a = host.getHostAddress();
                    String hp = (host instanceof Inet4Address ? a : "[" + a + "]") + ":" + info.getPort();
                    if (host instanceof Inet4Address) found.add(0, hp); else found.add(hp);
                }
                synchronized (pending) { resolving[0] = false; }
                next.run();
            }
        };
        NsdManager.DiscoveryListener discovery = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String type, int error) { done.countDown(); }
            @Override public void onStopDiscoveryFailed(String type, int error) {}
            @Override public void onDiscoveryStarted(String type) {}
            @Override public void onDiscoveryStopped(String type) {}
            @Override public void onServiceLost(NsdServiceInfo info) {}

            @Override
            public void onServiceFound(NsdServiceInfo info) {
                pending.add(info);
                next.run();
            }
        };
        try {
            nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, discovery);
            done.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            Log.w(TAG, "Home Assistant discovery failed: " + e);
        } finally {
            try {
                nsd.stopServiceDiscovery(discovery);
            } catch (Exception ignored) {
                // Discovery never started.
            }
        }
        synchronized (found) {
            return new ArrayList<>(found);
        }
    }
}
