package dev.mhook.sigbypass;

/**
 * JNI bridge to libmhook.so. The native side registers Dobby inline hooks
 * (open/stat redirect) when init() is called.
 */
public final class Mhook {

    static {
        // libmhook already loaded via AgentApp's static block; keep this for
        // direct usage (e.g. from non-Application code paths).
        try {
            System.loadLibrary("mhook");
        } catch (Throwable ignored) {
        }
    }

    private Mhook() {
    }

    /** @param originApk absolute path to the pristine original APK. */
    public static native void init(String originApk);
}
