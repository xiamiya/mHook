package cn.mhook.mhook.xposed;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.text.TextUtils;

import java.io.File;
import java.lang.reflect.Field;

import cn.mhook.mhook.xposed.utils.H;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 签名强度检测：运行时签名校验绕过（融合 NP 管理器 SR方案 / MODEX 的思路）
 *
 * 原理：重打包后 App 的签名变了，服务端/本地校验拿 getPackageInfo(...).signatures
 *       与内置“正版签名”比对就失败。本模块在运行时把 getPackageInfo / getPackageArchiveInfo
 *       返回的签名替换成“正版签名”（由用户提供 hex/base64，或提供原 APK 由本模块自动提取）。
 *
 * 配置（Setting.json，对应 AppSetCfg 界面）：
 *   signBypass         总开关
 *   signBypassSig      正版签名，hex 或 base64
 *   signBypassApk      正版 APK 路径（可选，设置后自动提取其签名）
 *   signBypassLevel    强度 1-4（默认 3）
 *                       1 = 仅本应用 getPackageInfo
 *                       2 = 全部包 getPackageInfo + getPackageArchiveInfo
 *                       3 = + SigningInfo(GET_SIGNING_CERTIFICATES) + 屏蔽安装者
 *                       4 = + 所有签名读取一致性兜底
 */
public class SignBypass {

    private static final int GET_SIGNATURES = 0x40;
    private static final long GET_SIGNING_CERTIFICATES = 0x08000000L;

    private static volatile Signature fakeSig;
    private static volatile boolean inited;

    public static void init() {
        if (inited) return;
        inited = true;
        try {
            int level = Config.getInt("signBypassLevel", 3);
            if (level < 1) level = 1;
            if (level > 4) level = 4;
            log("签名强度检测", "已启用，级别 Lv." + level, "");
            installHooks(level);
        } catch (Throwable t) {
            log("签名强度检测", "初始化失败：" + t, "");
        }
    }

    private static void installHooks(final int level) {
        // 1) 本应用 getPackageInfo
        hookGetPackageInfo(level);
        // 2) 全部包 getPackageArchiveInfo（等级≥2）
        if (level >= 2) {
            hookGetPackageArchiveInfo();
        }
        // 3) SigningInfo + 安装者（等级≥3）
        if (level >= 3) {
            hookSigningInfo();
            hookInstaller();
        }
        // 4) 一致性兜底（等级≥4）
        if (level >= 4) {
            hookSignatureConsistency();
        }
    }

    private static void hookGetPackageInfo(int level) {
        final String selfPkg = H.pkg;
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                Signature fake = ensureFakeSig();
                if (fake == null) return;
                Object r = param.getResult();
                if (!(r instanceof PackageInfo)) return;
                String pkg = argString(param.args[0]);
                if (TextUtils.isEmpty(pkg)) return;
                if (level == 1 && !pkg.equals(selfPkg)) return;
                PackageInfo info = (PackageInfo) r;
                if (param.args.length > 1 && hasFlag(param.args[1], GET_SIGNATURES)) {
                    info.signatures = new Signature[]{fake};
                }
                // signingInfo 的 getter 已单独 hook，这里不重复注入
            }
        };
        try {
            Class<?> apm = XposedHelpers.findClass("android.app.ApplicationPackageManager", null);
            XposedBridge.hookAllMethods(apm, "getPackageInfo", hook);
        } catch (Throwable ignored) {
        }
        // 部分 App 直接走 PackageManager 声明，兜底再挂一次
        try {
            XposedBridge.hookAllMethods(PackageManager.class, "getPackageInfo", hook);
        } catch (Throwable ignored) {
        }
    }

    private static void hookGetPackageArchiveInfo() {
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                Signature fake = ensureFakeSig();
                if (fake == null) return;
                Object r = param.getResult();
                if (!(r instanceof PackageInfo)) return;
                String path = argString(param.args[0]);
                if (TextUtils.isEmpty(path)) return;
                String src = null;
                if (H.loadPackageParam != null && H.loadPackageParam.appInfo != null) {
                    src = H.loadPackageParam.appInfo.sourceDir;
                }
                if (src == null || !new File(path).getAbsolutePath().equals(new File(src).getAbsolutePath())) {
                    return;
                }
                PackageInfo info = (PackageInfo) r;
                if (param.args.length > 1 && hasFlag(param.args[1], GET_SIGNATURES)) {
                    info.signatures = new Signature[]{fake};
                }
            }
        };
        try {
            Class<?> apm = XposedHelpers.findClass("android.app.ApplicationPackageManager", null);
            XposedBridge.hookAllMethods(apm, "getPackageArchiveInfo", hook);
        } catch (Throwable ignored) {
        }
    }

    private static void hookSigningInfo() {
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                Signature fake = ensureFakeSig();
                if (fake == null) return;
                if ("getApkContentsSigners".equals(param.method.getName())
                        || "getSigningCertificateHistory".equals(param.method.getName())) {
                    param.setResult(new Signature[]{fake});
                }
            }
        };
        try {
            XposedBridge.hookAllMethods(SigningInfo.class, "getApkContentsSigners", hook);
            XposedBridge.hookAllMethods(SigningInfo.class, "getSigningCertificateHistory", hook);
        } catch (Throwable ignored) {
        }
    }

    private static void hookInstaller() {
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                String pkg = argString(param.args[0]);
                if (TextUtils.isEmpty(pkg)) return;
                if (pkg.equals(H.pkg)) {
                    param.setResult("");
                }
            }
        };
        try {
            Class<?> apm = XposedHelpers.findClass("android.app.ApplicationPackageManager", null);
            XposedBridge.hookAllMethods(apm, "getInstallerPackageName", hook);
        } catch (Throwable ignored) {
        }
    }

    /** 等级 4：对 Signature 的比对做自洽兜底（不影响其它包校验）。 */
    private static void hookSignatureConsistency() {
        XC_MethodHook eq = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                Object r = param.getResult();
                if (r instanceof Boolean && !((Boolean) r) && fakeSig != null) {
                    Object other = param.args[0];
                    if (other instanceof Signature && fakeSig.equals(other)) {
                        param.setResult(true);
                    }
                }
            }
        };
        try {
            XposedBridge.hookAllMethods(Signature.class, "equals", eq);
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 正版签名获取 ----------------

    private static Signature ensureFakeSig() {
        if (fakeSig != null) return fakeSig;
        synchronized (SignBypass.class) {
            if (fakeSig != null) return fakeSig;
            fakeSig = buildFakeSig();
            return fakeSig;
        }
    }

    private static Signature buildFakeSig() {
        try {
            // 1) 配置里直接给了签名（hex / base64）
            String sig = Config.getString("signBypassSig", "");
            if (!TextUtils.isEmpty(sig)) {
                byte[] b = decodeSig(sig);
                if (b != null && b.length > 0) {
                    Signature s = new Signature(b);
                    log("签名强度检测", "使用配置的正版签名", hex(b));
                    return s;
                }
                log("签名强度检测", "正版签名格式无法解析", sig);
            }
            // 2) 配置里给了原 APK 路径，自动提取
            String apk = Config.getString("signBypassApk", "");
            if (!TextUtils.isEmpty(apk)) {
                Context ctx = H.context != null ? H.context : H.aContext;
                if (ctx != null && new File(apk).exists()) {
                    try {
                        PackageInfo pi = ctx.getPackageManager().getPackageArchiveInfo(apk, GET_SIGNATURES);
                        if (pi != null && pi.signatures != null && pi.signatures.length > 0) {
                            Signature s = pi.signatures[0];
                            log("签名强度检测", "已从原APK提取签名", hex(s.toByteArray()));
                            return s;
                        }
                    } catch (Throwable t) {
                        log("签名强度检测", "提取原APK签名失败：" + t, "");
                    }
                }
            }
            log("签名强度检测", "未配置正版签名(signBypassSig/signBypassApk)，签名强度检测无效", "");
        } catch (Throwable t) {
            log("签名强度检测", "构建签名异常：" + t, "");
        }
        return null;
    }

    private static byte[] decodeSig(String s) {
        byte[] b = null;
        try {
            if (s.matches("(?i)[0-9a-f]{2,}")) {
                int len = s.length();
                b = new byte[len / 2];
                for (int i = 0; i < len; i += 2) {
                    b[i / 2] = (byte) Integer.parseInt(s.substring(i, i + 2), 16);
                }
                return b;
            }
        } catch (Throwable ignored) {
        }
        try {
            return android.util.Base64.decode(s, android.util.Base64.DEFAULT);
        } catch (Throwable ignored) {
        }
        return b;
    }

    // ---------------- 工具 ----------------

    private static boolean hasFlag(Object arg, long flag) {
        try {
            if (arg instanceof Integer) {
                return (((Integer) arg).longValue() & flag) != 0;
            }
            if (arg instanceof Long) {
                return (((Long) arg) & flag) != 0;
            }
            // API 33 PackageInfoFlags：反射读 value 字段
            for (Field f : arg.getClass().getDeclaredFields()) {
                if ("value".equals(f.getName())) {
                    f.setAccessible(true);
                    Object v = f.get(arg);
                    if (v instanceof Long) return (((Long) v) & flag) != 0;
                    if (v instanceof Integer) return (((Integer) v).longValue() & flag) != 0;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static String argString(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static String hex(byte[] b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02X", x));
        return sb.length() > 64 ? sb.substring(0, 64) + "…" : sb.toString();
    }

    private static void log(String type, Object msg, Object other) {
        try {
            H.p(H.msg(type, msg, other));
        } catch (Throwable ignored) {
        }
    }
}