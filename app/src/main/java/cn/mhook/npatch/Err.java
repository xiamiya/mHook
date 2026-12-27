package cn.mhook.npatch;

/**
 * 错误脱敏：对外（界面/日志）只给笼统提示，不暴露类名、包名、模块结构、路径、堆栈。
 * 完整异常只写 logcat（需要 adb/root 才能看到），便于自己排查。
 */
public final class Err {

    private Err() {
    }

    /** 界面用：笼统一句话；细节只进 logcat。 */
    public static String brief(Throwable t) {
        log(t);
        return "发生错误，任务已中止";
    }

    /** 界面用：带场景前缀的笼统提示。 */
    public static String brief(String scene, Throwable t) {
        log(t);
        return scene + "失败，任务已中止";
    }

    /** 仅 logcat 记录完整异常（对外不可见）。 */
    public static void log(Throwable t) {
        if (t == null) {
            return;
        }
        try {
            android.util.Log.e("mhook.internal", String.valueOf(t), t);
        } catch (Throwable ignored) {
        }
    }
}
