package cn.mhook.cloud;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.provider.Settings;

import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.util.List;

/**
 * 防抓包 / 防中间人守卫（开源版）。
 *
 * <p>两道关：
 * 1) 环境检测：系统代理属性、全局 http_proxy、VPN 传输；
 * 2) 文案清洗：任何回显给用户 / 写入日志的文本，先抹掉 URL 与主机名。
 *
 * <p>开源版本已移除线上服务器的证书固定（pin）与域名异或常量，
 * 部署自己的后端后如需证书固定，请自行在 {@link #verifyPin} 中补充。
 */
public final class NetGuard {

    private NetGuard() {
    }

    /** 环境不安全时返回原因（仅供内部判断，不要直接展示给用户）。 */
    public static String detect(Context ctx) {
        if (ctx == null) {
            return null;
        }
        try {
            if (hasSystemProxy()) {
                return "proxy";
            }
        } catch (Throwable ignored) {
        }
        try {
            if (hasGlobalProxy(ctx)) {
                return "global_proxy";
            }
        } catch (Throwable ignored) {
        }
        try {
            if (hasVpn(ctx)) {
                return "vpn";
            }
        } catch (Throwable ignored) {
        }
        // 用户安装的 CA 不判定为抓包环境：
        // 公司 MDM、自签内网证书等场景很常见，误杀代价太大。
        return null;
    }

    /**
     * 静默终止：检测到抓包环境时直接结束界面并杀掉进程，不给任何提示。
     *
     * 关键点：必须先 finishAffinity 把任务收掉再杀进程。否则系统会把「前台进程死亡」
     * 当成崩溃而立刻重启，表现为卡在启动页反复弹。
     */
    public static void hardKill(final android.content.Context ctx) {
        try {
            if (ctx instanceof android.app.Activity) {
                final android.app.Activity act = (android.app.Activity) ctx;
                act.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            act.finishAffinity();
                        } catch (Throwable ignored) {
                        }
                        new android.os.Handler(android.os.Looper.getMainLooper())
                                .postDelayed(new Runnable() {
                                    @Override
                                    public void run() {
                                        killNow();
                                    }
                                }, 250);
                    }
                });
                return;
            }
        } catch (Throwable ignored) {
        }
        killNow();
    }

    private static void killNow() {
        try {
            android.os.Process.killProcess(android.os.Process.myPid());
        } catch (Throwable ignored) {
        }
        try {
            System.exit(0);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ 环境检测

    private static boolean hasSystemProxy() {
        String[][] keys = {
                {"http.proxyHost", "http.proxyPort"},
                {"https.proxyHost", "https.proxyPort"},
                {"HTTP_PROXY", "HTTP_PROXY_PORT"}
        };
        for (String[] k : keys) {
            String host = System.getProperty(k[0]);
            if (host != null && !host.trim().isEmpty()) {
                return true;
            }
        }
        try {
            ProxySelector ps = ProxySelector.getDefault();
            if (ps != null) {
                List<Proxy> list = ps.select(new URI("https://example.com"));
                if (list != null) {
                    for (Proxy p : list) {
                        if (p != null && p.type() != Proxy.Type.DIRECT) {
                            return true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean hasGlobalProxy(Context ctx) {
        try {
            String v = Settings.Global.getString(ctx.getContentResolver(), "http_proxy");
            if (v != null) {
                v = v.trim();
                if (!v.isEmpty() && !v.equals(":0") && !v.equals("null")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        if (Build.VERSION.SDK_INT >= 23) {
            try {
                ConnectivityManager cm =
                        (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null && cm.getDefaultProxy() != null) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static boolean hasVpn(Context ctx) {
        if (Build.VERSION.SDK_INT < 23) {
            return false;
        }
        try {
            ConnectivityManager cm =
                    (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return false;
            }
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities cap = cm.getNetworkCapabilities(n);
                if (cap != null && cap.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // ------------------------------------------------------------------ 证书固定（可选）

    /**
     * 证书固定钩子：开源版本默认放行。
     * 需要校验证书链时，在这里比对 {@code conn.getServerCertificates()} 的公钥指纹，
     * 不匹配返回 {@code false} 即可。
     */
    public static boolean verifyPin(javax.net.ssl.HttpsURLConnection conn) {
        return conn != null;
    }

    // ------------------------------------------------------------------ 文案清洗

    /**
     * 抹掉文本里的 URL / IP / 主机名，避免任何后台地址被回显或写进日志。
     */
    public static String sanitize(String msg) {
        if (msg == null) {
            return null;
        }
        String s = msg;
        // http(s)://host/path
        s = s.replaceAll("(?i)https?://[^\\s'\"，。；、）)]+", "[地址已隐藏]");
        // 裸 IP(:port)
        s = s.replaceAll("\\b(?:\\d{1,3}\\.){3}\\d{1,3}(?::\\d+)?\\b", "[地址已隐藏]");
        // 形如 xxx.yyy.tld 的域名
        s = s.replaceAll("(?i)\\b[a-z0-9][a-z0-9-]{0,62}(?:\\.[a-z0-9-]{1,63})+\\b(?:\\.\\w+)?",
                "[地址已隐藏]");
        return s;
    }
}
