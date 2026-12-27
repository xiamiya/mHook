package cn.mhook.zfart;

import android.app.Application;

/**
 * 独立顶层 Runnable（不用匿名内部类，避免内嵌 dex 的合成类解析问题）。
 */
public final class Worker implements Runnable {

    private final String pkg;

    public Worker(String pkg) {
        this.pkg = pkg;
    }

    @Override
    public void run() {
        Boot.L("Worker.run enter pkg=" + pkg);
        try {
            Thread.sleep(8000);
            Application app = null;
            for (int i = 0; i < 30 && app == null; i++) {
                try {
                    Class<?> at = Class.forName("android.app.ActivityThread");
                    Object thr = at.getMethod("currentActivityThread").invoke(null);
                    if (thr != null) {
                        app = (Application) at.getMethod("getApplication").invoke(thr);
                    }
                } catch (Throwable t) {
                    if (i == 0) Boot.L("ActivityThread 反射失败: " + t);
                }
                if (app == null) Thread.sleep(1000);
            }
            if (app == null) {
                Boot.L("拿不到 Application，退出");
                return;
            }
            Boot.L("拿到 Application: " + app.getPackageName());
            Boot.run(app);
        } catch (Throwable t) {
            Boot.L("Worker FATAL " + android.util.Log.getStackTraceString(t));
        }
    }
}
