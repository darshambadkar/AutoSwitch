// SPDX-License-Identifier: GPL-3.0-or-later OR Apache-2.0

package io.github.muntashirakon.adb.android;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.StringDef;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Automatic discovery of ADB daemons.
 */
// Copyright 2020 南宫雪珊
// Copyright 2022 Muntashir Al-Islam
// Based on https://android.googlesource.com/platform/packages/modules/adb/+/eddd2d3a386a83f5d1e14f87a318adef4c2f1a9d/adb_mdns.cpp
@RequiresApi(Build.VERSION_CODES.JELLY_BEAN)
public class AdbMdns {
    public static final String SERVICE_TYPE_ADB = "adb";
    public static final String SERVICE_TYPE_TLS_PAIRING = "adb-tls-pairing";
    public static final String SERVICE_TYPE_TLS_CONNECT = "adb-tls-connect";

    @StringDef({
            SERVICE_TYPE_ADB,
            SERVICE_TYPE_TLS_PAIRING,
            SERVICE_TYPE_TLS_CONNECT,
    })
    @Retention(RetentionPolicy.SOURCE)
    public @interface ServiceType {
    }

    public interface OnAdbDaemonDiscoveredListener {
        void onPortChanged(@Nullable InetAddress hostAddress, int port);
    }

    @NonNull
    private final Context mContext;
    @NonNull
    private final String mServiceType;
    @NonNull
    private final OnAdbDaemonDiscoveredListener mAdbDaemonDiscoveredListener;
    private final NsdManager.DiscoveryListener mDiscoveryListener;
    private final NsdManager mNsdManager;

    private boolean mRegistered;
    private boolean mRunning;
    @Nullable
    private String mServiceName;
    // AutoSwitch: everything found so far, so it can be asked about again.
    private final ArrayDeque<NsdServiceInfo> mFound = new ArrayDeque<>();
    @Nullable
    private ResolveListener mResolving;

    public AdbMdns(@NonNull Context context, @ServiceType @NonNull String serviceType,
                   @NonNull OnAdbDaemonDiscoveredListener portChangeListener) {
        mContext = Objects.requireNonNull(context);
        mServiceType = String.format("_%s._tcp", Objects.requireNonNull(serviceType));
        mAdbDaemonDiscoveredListener = Objects.requireNonNull(portChangeListener);
        mNsdManager = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        mDiscoveryListener = new DiscoveryListener(this);
    }

    public void start() {
        if (mRunning) return;
        mRunning = true;
        if (!mRegistered) {
            mNsdManager.discoverServices(mServiceType, NsdManager.PROTOCOL_DNS_SD, mDiscoveryListener);
        }
    }

    public void stop() {
        if (!mRunning) return;
        mRunning = false;
        if (mRegistered) {
            mNsdManager.stopServiceDiscovery(mDiscoveryListener);
        }
    }

    public boolean isRunning() {
        return mRunning;
    }

    private void onDiscoveryStart() {
        mRegistered = true;
    }

    private void onDiscoverStop() {
        mRegistered = false;
    }

    private void onServiceFound(NsdServiceInfo serviceInfo) {
        synchronized (mFound) {
            mFound.removeIf(s -> Objects.equals(s.getServiceName(), serviceInfo.getServiceName()));
            mFound.addFirst(serviceInfo);
        }
        resolveNext();
    }

    /**
     * AutoSwitch: asks about the next service found so far. Android first answers with the port it remembers,
     * which is wrong for up to two minutes after Wireless debugging restarts, and before Android 14 it
     * refuses to look up two services at once. Calling this every so often gets past both.
     */
    public void resolveNext() {
        if (!mRunning) return;
        synchronized (mFound) {
            NsdServiceInfo next = mFound.pollFirst();
            if (next == null) return;
            mFound.addLast(next);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && mResolving != null && !mResolving.mDone) {
                try {
                    mNsdManager.stopServiceResolution(mResolving);
                } catch (IllegalArgumentException ignore) { // it just finished
                }
            }
            mResolving = new ResolveListener(this);
            mNsdManager.resolveService(next, mResolving);
        }
    }

    private void onServiceLost(NsdServiceInfo serviceInfo) {
        synchronized (mFound) {
            mFound.removeIf(s -> Objects.equals(s.getServiceName(), serviceInfo.getServiceName()));
        }
        if (mServiceName != null && mServiceName.equals(serviceInfo.getServiceName())) {
            mAdbDaemonDiscoveredListener.onPortChanged(serviceInfo.getHost(), -1);
        }
    }

    private void onServiceResolved(NsdServiceInfo serviceInfo) {
        if (!mRunning) return;
        // AutoSwitch: the caller checks the port (some phones only listen on the Wi-Fi address).
        List<InetAddress> hosts = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) hosts.addAll(serviceInfo.getHostAddresses());
        if (hosts.isEmpty() && serviceInfo.getHost() != null) hosts.add(serviceInfo.getHost());
        Set<InetAddress> own = ownAddresses();
        for (InetAddress host : hosts) {
            if (host.isLoopbackAddress() || own.contains(host)) {
                mServiceName = serviceInfo.getServiceName();
                mAdbDaemonDiscoveredListener.onPortChanged(host, serviceInfo.getPort());
                return;
            }
        }
    }

    /**
     * AutoSwitch: this phone's addresses, asked in two ways as newer Android versions can leave some out in the
     * background. Addresses are compared without the interface name Android may add to IPv6 ones.
     */
    private Set<InetAddress> ownAddresses() {
        Set<InetAddress> own = new HashSet<>();
        try {
            ConnectivityManager cm = (ConnectivityManager) mContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            for (Network network : cm.getAllNetworks()) {
                LinkProperties link = cm.getLinkProperties(network);
                if (link == null) continue;
                for (LinkAddress address : link.getLinkAddresses()) own.add(address.getAddress());
            }
        } catch (RuntimeException e) {
            Log.w("AdbMdns", "No addresses from ConnectivityManager", e);
        }
        try {
            Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
            while (all != null && all.hasMoreElements()) own.addAll(Collections.list(all.nextElement().getInetAddresses()));
        } catch (SocketException | RuntimeException e) {
            Log.w("AdbMdns", "No addresses from NetworkInterface", e);
        }
        return own;
    }

    private static class DiscoveryListener implements NsdManager.DiscoveryListener {
        @NonNull
        private final AdbMdns mAdbMdns;

        private DiscoveryListener(@NonNull AdbMdns adbMdns) {
            mAdbMdns = adbMdns;
        }

        @Override
        public void onDiscoveryStarted(String serviceType) {
            mAdbMdns.onDiscoveryStart();
        }

        @Override
        public void onStartDiscoveryFailed(String serviceType, int errorCode) {
        }

        @Override
        public void onDiscoveryStopped(String serviceType) {
            mAdbMdns.onDiscoverStop();
        }

        @Override
        public void onStopDiscoveryFailed(String serviceType, int errorCode) {
        }

        @Override
        public void onServiceFound(NsdServiceInfo serviceInfo) {
            mAdbMdns.onServiceFound(serviceInfo);
        }

        @Override
        public void onServiceLost(NsdServiceInfo serviceInfo) {
            mAdbMdns.onServiceLost(serviceInfo);
        }
    }

    private static class ResolveListener implements NsdManager.ResolveListener {
        @NonNull
        private final AdbMdns mAdbMdns;
        private volatile boolean mDone;

        private ResolveListener(@NonNull AdbMdns adbMdns) {
            mAdbMdns = adbMdns;
        }

        @Override
        public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
            mDone = true;
        }

        @Override
        public void onServiceResolved(NsdServiceInfo serviceInfo) {
            mDone = true;
            mAdbMdns.onServiceResolved(serviceInfo);
        }
    }
}
