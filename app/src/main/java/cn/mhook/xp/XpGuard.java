package cn.mhook.xp;

/**
 * Xposed 模块激活检测。
 *
 * <p>关键：LSPosed / EdXposed 不允许把模块自身加入作用域，模块自己的进程永远不会被注入，
 * 因此不能用「本进程里能否找到 XposedBridge / 能否加载 HookLoader」判断模块是否启用 ——
 * 那样要么永远不通过，要么因为 XposedBridge 是框架全局类而永远通过，都不可靠。
 *
 * <p>改由 HookLoader.initZygote() 在模块被框架加载时写入进程级标记，
 * Zygote fork 出的应用进程继承该属性；App 侧读这个标记即可判断模块是否真的启用。
 * 模块被停用或设备重启后标记自然消失。
 *
 * <p>该检测只用于决定「是否显示未激活提示条」，不拦截功能页。
 */
public final class XpGuard {

    /** HookLoader.initZygote() 写入的模块加载标记。 */
    public static final String PROP_ACTIVE = "mhook.xp.active";

    private static Boolean cached;

    private XpGuard() {
    }

    /** 模块已被 LSPosed / EdXposed 加载启用。 */
    public static boolean available() {
        if (cached != null) {
            return cached;
        }
        boolean ok = false;
        try {
            ok = "1".equals(System.getProperty(PROP_ACTIVE));
        } catch (Throwable ignored) {
        }
        cached = ok;
        return ok;
    }

    /** 重新检测（从提示页点「重新检测」时用）。 */
    public static boolean recheck() {
        cached = null;
        return available();
    }

    /** Xposed 框架是否安装。只用于提示文案，不能代表模块已启用。 */
    public static boolean frameworkPresent() {
        try {
            Class.forName("de.robv.android.xposed.XposedBridge");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
