package com.whl.quickjs.android;

/**
 * Created by Harlon Wang on 2022/8/12.
 */
public final class QuickJSLoader {

    private static volatile boolean loaded;

    public static void init() {
        if (loaded) return;
        synchronized (QuickJSLoader.class) {
            if (loaded) return;
            String override = System.getProperty("coda.quickjs.library");
            if (override != null && !override.isEmpty()) System.load(override);
            else System.loadLibrary("quickjs-android-wrapper");
            loaded = true;
        }
    }

}
