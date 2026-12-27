package cn.mhook.sodump;

/**
 * dump 过程的进度 / 取消回调（页面注册，核心类里就近调用）。
 */
public final class SoDumpHook {

    public interface Listener {
        void onLog(String line);

        void onProgress(int done, int total);

        boolean isCancelled();
    }

    private static volatile Listener listener;

    private SoDumpHook() {
    }

    public static void set(Listener l) {
        listener = l;
    }

    public static void clear() {
        listener = null;
    }

    public static void log(String line) {
        Listener l = listener;
        if (l != null && line != null) {
            l.onLog(line);
        }
    }

    public static void progress(int done, int total) {
        Listener l = listener;
        if (l != null) {
            l.onProgress(done, total);
        }
    }

    public static boolean cancelled() {
        Listener l = listener;
        return l != null && l.isCancelled();
    }
}
