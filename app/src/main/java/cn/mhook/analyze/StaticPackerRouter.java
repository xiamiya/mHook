package cn.mhook.analyze;

import android.content.Context;

import java.io.File;

/**
 * 静态还原路由：按加固类型分发到对应的静态还原器（360 / 网易易盾 NIS）。
 *
 * 与沙箱脱壳的约定一致：产出 zip（classes*.dex + real_app.txt + dump_log.txt），
 * 失败抛异常，由调用方决定是否回落到沙箱脱壳。
 */
public final class StaticPackerRouter {

    private StaticPackerRouter() {
    }

    /** 是否有可用的静态还原器。 */
    public static boolean supported(String apkPath) {
        return Static360Unpacker.is360Apk(apkPath) || StaticNisUnpacker.isNisApk(apkPath);
    }

    public static boolean isNis(String apkPath) {
        return StaticNisUnpacker.isNisApk(apkPath);
    }

    public static boolean is360(String apkPath) {
        return Static360Unpacker.is360Apk(apkPath);
    }

    /** 加固名称，用于日志。 */
    public static String name(String apkPath) {
        if (Static360Unpacker.is360Apk(apkPath)) return "360";
        if (StaticNisUnpacker.isNisApk(apkPath)) return "网易易盾";
        return "未知";
    }

    /** 统一入口：产出与沙箱脱壳同构的 zip。 */
    public static File buildSandboxZip(Context ctx, String apkPath, String pkg, StringBuilder log)
            throws Exception {
        if (Static360Unpacker.is360Apk(apkPath)) {
            return Static360Unpacker.buildSandboxZip(ctx, apkPath, pkg, log);
        }
        if (StaticNisUnpacker.isNisApk(apkPath)) {
            return StaticNisUnpacker.buildSandboxZip(ctx, apkPath, pkg, log);
        }
        throw new IllegalStateException("没有匹配的静态还原器");
    }
}
