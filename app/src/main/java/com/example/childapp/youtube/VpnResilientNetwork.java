package com.example.childapp.youtube;

import android.content.Context;
import androidx.annotation.NonNull;

import com.bumptech.glide.Glide;
import com.bumptech.glide.integration.okhttp3.OkHttpUrlLoader;
import com.bumptech.glide.load.model.GlideUrl;

import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.ConnectionPool;
import okhttp3.Dns;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;

public final class VpnResilientNetwork {

    public static final String USER_AGENT = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
    private static volatile OkHttpClient sharedClient;

    private VpnResilientNetwork() {}

    // IPv4-First DNS Resolver: Prevents VPN IPv6 blackhole timeouts
    private static final Dns IPV4_FIRST_DNS = new Dns() {
        @NonNull
        @Override
        public List<InetAddress> lookup(@NonNull String hostname) throws UnknownHostException {
            InetAddress[] all = InetAddress.getAllByName(hostname);
            List<InetAddress> ipv4 = new ArrayList<>();
            List<InetAddress> ipv6 = new ArrayList<>();
            for (InetAddress addr : all) {
                if (addr instanceof Inet4Address) {
                    ipv4.add(addr);
                } else {
                    ipv6.add(addr);
                }
            }
            List<InetAddress> ordered = new ArrayList<>(ipv4.size() + ipv6.size());
            ordered.addAll(ipv4);
            ordered.addAll(ipv6);
            return ordered.isEmpty() ? Arrays.asList(all) : ordered;
        }
    };

    // VPN Anti-Block & Retry Interceptor
    private static final Interceptor VPN_BYPASS_INTERCEPTOR = chain -> {
        Request orig = chain.request();
        String url = orig.url().toString();
        Request.Builder builder = orig.newBuilder()
                .header("Accept-Language", "en-US,en;q=0.9,bn;q=0.8")
                .header("Cache-Control", "no-cache");

        if (orig.header("User-Agent") == null) {
            if (url.contains("googlevideo.com")) {
                builder.header("User-Agent", "com.google.android.youtube/19.44.38 (Linux; U; Android 14) gzip");
            } else {
                builder.header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36");
            }
        }

                try {
            String ytCookie = android.webkit.CookieManager.getInstance().getCookie("https://www.youtube.com");
            if (ytCookie != null && !ytCookie.isEmpty()) {
                builder.header("Cookie", ytCookie);
            }
        } catch (Throwable ignored) {}
        Request req = builder.build();
        Response resp = null;
        Exception lastEx = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                if (resp != null) resp.close();
                resp = chain.proceed(req);
                if (resp.isSuccessful() || (resp.code() != 403 && resp.code() != 429 && resp.code() < 500)) {
                    return resp;
                }
                // Rotate User-Agent if VPN IP triggers 403/429
                req = req.newBuilder()
                        .header("User-Agent", attempt == 0
                                ? "com.google.android.youtube/19.44.38 (Linux; U; Android 14) gzip"
                                : "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
                        .build();
            } catch (Exception e) {
                lastEx = e;
                try { Thread.sleep(250L * (attempt + 1)); } catch (InterruptedException ignored) {}
            }
        }
        if (resp != null) return resp;
        throw (lastEx instanceof java.io.IOException)
                ? (java.io.IOException) lastEx
                : new java.io.IOException("VPN network retry failed", lastEx);
    };

    public static OkHttpClient getSharedClient() {
        if (sharedClient == null) {
            synchronized (VpnResilientNetwork.class) {
                if (sharedClient == null) {
                    sharedClient = new OkHttpClient.Builder()
                            .dns(IPV4_FIRST_DNS)
                            .protocols(Arrays.asList(Protocol.HTTP_2, Protocol.HTTP_1_1))
                            .connectionPool(new ConnectionPool(8, 2, TimeUnit.MINUTES))
                            .connectTimeout(20, TimeUnit.SECONDS)
                            .readTimeout(25, TimeUnit.SECONDS)
                            .writeTimeout(20, TimeUnit.SECONDS)
                            .retryOnConnectionFailure(true)
                            .followRedirects(true)
                            .followSslRedirects(true)
                            .addInterceptor(VPN_BYPASS_INTERCEPTOR)
                            .build();
                }
            }
        }
        return sharedClient;
    }

    public static void resetClientOnVpnChange() {
        synchronized (VpnResilientNetwork.class) {
            if (sharedClient != null) {
                try {
                    sharedClient.connectionPool().evictAll();
                } catch (Throwable ignored) {}
            }
        }
    }

    public static void initGlide(@NonNull Context context) {
        try {
            Glide.get(context.getApplicationContext()).getRegistry().replace(
                    GlideUrl.class,
                    InputStream.class,
                    new OkHttpUrlLoader.Factory(getSharedClient())
            );
        } catch (Throwable ignored) {}
    }
}
