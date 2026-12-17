package com.xcluice.geminishell;

import android.app.Application;
import android.content.Context;
import android.content.MutableContextWrapper;
import android.webkit.WebView;

import java.io.File;
import java.net.InetAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Pre-warms OS DNS cache on process start and keeps the loaded WebView
 * alive in memory across Activity recreations for instant reopen.
 */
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

    static WebView cachedWeb;
    static MutableContextWrapper webCtx;
    static boolean webReady;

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
        // Remove the asset copies saved by v1.6
        final File old = new File(getCacheDir(), "webassets");
        pool.execute(() -> {
            File[] files = old.listFiles();
            if (files != null) for (File f : files) f.delete();
            old.delete();
        });
        pool.shutdown();
    }

    static WebView acquireWebView(Context activityCtx) {
        if (cachedWeb != null && webCtx != null) {
            webCtx.setBaseContext(activityCtx);
            return cachedWeb;
        }
        webCtx = new MutableContextWrapper(activityCtx);
        cachedWeb = new WebView(webCtx);
        webReady = false;
        return cachedWeb;
    }

    static void releaseWebView(Context appCtx) {
        if (webCtx != null) {
            webCtx.setBaseContext(appCtx);
        }
    }

    static void dropWebView() {
        cachedWeb = null;
        webCtx = null;
        webReady = false;
    }
}
