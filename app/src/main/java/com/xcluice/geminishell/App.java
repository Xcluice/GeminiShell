package com.xcluice.geminishell;

import android.app.Application;

import java.net.InetAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Pre-warms OS DNS cache in parallel as soon as the process starts. */
public final class App extends Application {

    private static final String[] PRECONNECT_HOSTS = {
        "gemini.google.com",
        "www.gstatic.com",
        "fonts.gstatic.com",
        "fonts.googleapis.com",
        "apis.google.com",
        "lh3.googleusercontent.com",
        "accounts.google.com"
    };

    @Override
    public void onCreate() {
        super.onCreate();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        for (final String host : PRECONNECT_HOSTS) {
            pool.execute(() -> {
                try {
                    InetAddress.getAllByName(host);
                } catch (Throwable ignored) { }
            });
        }
        pool.shutdown();
    }
}
