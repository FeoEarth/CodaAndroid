package com.whl.quickjs.wrapper;

import com.whl.quickjs.android.QuickJSLoader;
import java.nio.charset.StandardCharsets;

/**
 * Coda's isolated script fork. Values, including the dispatch closure, stay in QuickJS.
 * Only the owner may enter the engine. Cancellation never acquires a lock held
 * during evaluation and cannot race destruction or a recycled native address.
 */
public final class QuickJSContext implements AutoCloseable {
    public interface Bridge {
        String invoke(String operation, String a, String b, String c, String d);
    }

    private final Thread owner = Thread.currentThread();
    private final Bridge bridge;
    private long handle;
    private boolean executing;

    public static QuickJSContext create() { return new QuickJSContext(null); }

    public QuickJSContext(Bridge bridge) {
        this(bridge, false);
    }

    /** A larger quota for the Coda v1 binary bridge. LX keeps its original limits. */
    public static QuickJSContext forPlugin(Bridge bridge) {
        return new QuickJSContext(bridge, true);
    }

    private QuickJSContext(Bridge bridge, boolean plugin) {
        QuickJSLoader.init();
        this.bridge = bridge;
        handle = nativeCreate(plugin);
        if (handle == 0) throw new QuickJSException("QuickJS initialization failed");
    }

    private long checked() {
        if (Thread.currentThread() != owner || executing || handle == 0)
            throw new IllegalStateException("QuickJS context unavailable on this thread");
        return handle;
    }

    public void setExecutionDeadline(long ns) { nativeDeadline(checked(), ns); }

    public synchronized void requestInterrupt() {
        if (handle != 0) nativeInterrupt(handle);
    }

    public void setMemoryLimit(int bytes) {
        if (bytes <= 0 || bytes > 16 * 1024 * 1024) throw new IllegalArgumentException();
        nativeLimit(checked(), bytes);
    }

    public long getMemoryUsedSize() { return nativeMemory(checked()); }

    public String evaluate(String source, String filename) {
        return evaluate(source.getBytes(StandardCharsets.UTF_8), filename);
    }

    public String evaluate(byte[] source, String filename) {
        return run(null, filename, source, null);
    }

    public void setup(String key, String metadata, byte[] source) {
        run(key, "setup", metadata.getBytes(StandardCharsets.UTF_8), source);
    }

    public void dispatch(String key, String action, byte[] payload) {
        run(key, action, payload, null);
    }

    private String run(String key, String action, byte[] data, byte[] source) {
        long pointer = checked();
        executing = true;
        try {
            return nativeRun(pointer, key, action, data, source);
        } finally {
            executing = false;
        }
    }

    // Called synchronously on the owner thread. Only primitive strings cross JNI.
    private String invoke(String op, String a, String b, String c, String d) {
        return bridge == null ? null : bridge.invoke(op, a, b, c, d);
    }

    @Override public synchronized void close() {
        if (handle == 0) return;
        long pointer = checked();
        handle = 0;
        nativeDestroy(pointer);
    }

    public void destroy() { close(); }

    private native long nativeCreate(boolean plugin);
    private native String nativeRun(long handle, String key, String action, byte[] data, byte[] source);
    private static native void nativeInterrupt(long handle);
    private static native void nativeDeadline(long handle, long ns);
    private static native void nativeLimit(long handle, int bytes);
    private static native long nativeMemory(long handle);
    private static native void nativeDestroy(long handle);
}
