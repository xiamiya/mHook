package cn.mhook.cloud;

import android.content.Context;
import android.content.SharedPreferences;

import com.alibaba.fastjson.JSONObject;

import cn.mhook.fragment.HomePageBuilder;

/**
 * 远端功能开关：服务端可以开启/关闭任意功能，并给单个功能设置「最低积分」，
 * App 侧据此决定侧边栏条目是否显示、页面是否允许打开。
 *
 * <p>接口：GET /api/features（带登录 Cookie）
 * <pre>
 * {
 *   "ok": true,
 *   "ttl": 1800,                      // 秒，可省略
 *   "features": {
 *     "dump":    {"on": true,  "min": 0},
 *     "ebpf":    {"on": true,  "min": 50},
 *     "sodump":  {"on": false}
 *   }
 * }
 * </pre>
 *
 * <p><b>省流量设计</b>（服务端配合后生效，不配合也能正常工作）：
 * <ol>
 *   <li>默认 TTL 30 分钟，过期才发请求；</li>
 *   <li>带 {@code If-None-Match: <ETag>}，服务端未变更时回 <b>304 空包</b>，只刷时间不重下配置；</li>
 *   <li>拉取失败按 1min → 2 → 4 → … → 15min 退避，离线时不会每次进前台都打接口；</li>
 *   <li>未登录也拉（服务端对匿名请求返回默认配置），保证后台关掉的功能对所有人都不显示；</li>
 *   <li>取不到配置一律放行（fail-open），服务端故障/离线时不会把用户锁死。</li>
 * </ol>
 */
public final class FeatureGate {

    private static final String SP = "mhook_feature_gate";
    private static final String K_CFG = "cfg";
    private static final String K_AT = "at";
    private static final String K_TTL = "ttl";
    private static final String K_ETAG = "etag";
    private static final String K_FAILS = "fails";
    private static final String K_NEXT = "next";

    /** 默认 30 分钟；服务端可用 ttl 覆盖（秒）。 */
    private static final long DEFAULT_TTL_MS = 30 * 60 * 1000L;
    private static final long RETRY_BASE_MS = 60 * 1000L;
    private static final long RETRY_MAX_MS = 15 * 60 * 1000L;

    /**
     * 页面 → 功能 key，用于拦截深链/内部跳转。
     * 注意：控制台和设置页**不在这里**——服务端可以把它们从侧边栏隐藏，
     * 但不能让 App 连入口都没有，否则用户无法自救。
     */
    private static final String[][] PAGE_KEYS = {
            {"PAGE_DUMP", "dump"},
            {"PAGE_SANDBOX", "sandbox"},
            {"PAGE_SANDBOX_EBPF", "ebpf"},
            {"PAGE_SIGN", "sign"},
            {"PAGE_ROOTLESS", "rootless"},
            {"PAGE_SODUMP", "sodump"},
            {"PAGE_HOOK_CFG", "hook"},
            {"PAGE_APPXW", "appxw"},
            {"PAGE_MKFIX", "mkfix"},
            {"PAGE_FORUM", "forum"},
            {"PAGE_WXMD", "wxmd"},
    };

    /** 两次强制拉取的最小间隔，防止抽屉开合动画期间重复请求。 */
    private static final long FORCE_MIN_GAP_MS = 3000L;
    private static long lastAttemptAt;

    /** 需要登录 + 联网的功能：断网时直接隐藏（本地功能照常，离线可用）。 */
    private static final java.util.Set<String> CLOUD_KEYS =
            new java.util.HashSet<>(java.util.Arrays.asList("forum"));

    /** 论坛：配置缺失时必须隐藏（不能像本地功能那样 fail-open，见《论坛对接》§4.5.1）。 */
    private static final String KEY_FORUM = "forum";

    private static JSONObject cfg;
    private static int version;
    private static boolean loading;
    /** 网络状态短缓存，避免每次画抽屉都走一次 ConnectivityManager。 */
    private static boolean netCached;
    private static long netCheckedAt;
    private static boolean netOnline;

    private FeatureGate() {
    }

    /** 配置版本号：每次拿到新配置 +1，界面据此判断要不要重画。 */
    public static int configVersion() {
        return version;
    }

    // ------------------------------------------------------------------ 读取

    private static JSONObject config(Context ctx) {
        if (cfg != null) {
            return cfg;
        }
        try {
            String s = sp(ctx).getString(K_CFG, null);
            if (s != null && !s.isEmpty()) {
                cfg = JSONObject.parseObject(s);
            }
        } catch (Throwable ignored) {
        }
        return cfg;
    }

    private static JSONObject entry(Context ctx, String key) {
        JSONObject c = config(ctx);
        if (c == null) {
            return null;
        }
        JSONObject features = c.getJSONObject("features");
        if (features == null) {
            return null;
        }
        Object v = features.get(key);
        if (v instanceof JSONObject) {
            return (JSONObject) v;
        }
        if (v instanceof Boolean) {
            JSONObject o = new JSONObject();
            o.put("on", v);
            return o;
        }
        return null;
    }

    /** 功能是否被服务端开启（不看积分）。缺配置视为开启。 */
    public static boolean enabled(Context ctx, String key) {
        JSONObject o = entry(ctx, key);
        if (o == null) {
            return true;
        }
        return o.getBooleanValue("on") || "1".equals(o.getString("on"));
    }

    /** 功能要求的最低积分，默认 0。 */
    public static int minCredits(Context ctx, String key) {
        JSONObject o = entry(ctx, key);
        if (o == null) {
            return 0;
        }
        try {
            return o.getIntValue("min");
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 当前是否有可用网络（5 秒短缓存）。 */
    public static boolean online(Context ctx) {
        long now = System.currentTimeMillis();
        if (netCached && now - netCheckedAt < 5000L) {
            return netOnline;
        }
        boolean ok = false;
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    ctx.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                android.net.Network n = cm.getActiveNetwork();
                android.net.NetworkCapabilities caps =
                        n == null ? null : cm.getNetworkCapabilities(n);
                ok = caps != null && caps.hasCapability(
                        android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
            }
        } catch (Throwable ignored) {
        }
        netCached = true;
        netCheckedAt = now;
        netOnline = ok;
        return ok;
    }

    /** 打开抽屉前调用：网络状态可能刚变（开/关飞行模式），丢掉短缓存重新判定。 */
    public static void invalidateNetwork() {
        netCached = false;
    }

    private static boolean isCloud(String key) {
        return key != null && CLOUD_KEYS.contains(key);
    }

    /** 当前是否对该用户可见（云端功能还要求已登录 + 联网）。 */
    public static boolean visible(Context ctx, String key) {
        if (key == null || key.isEmpty()) {
            return true;
        }
        // 需要登录 + 联网的功能（论坛）：未登录或断网都隐藏——进去只能看报错
        if (isCloud(key)) {
            if (!CloudApi.loggedIn(ctx) || !online(ctx)) {
                return false;
            }
        }
        // 论坛没有本地缓存配置时不能放行：全新安装 + 首次就断网 → 拉不到配置 → fail-open
        // 会把入口显示出来，点进去一片报错。服务端明确要求这条按"缺失即隐藏"处理。
        if (KEY_FORUM.equals(key) && config(ctx) == null) {
            return false;
        }
        if (!enabled(ctx, key)) {
            return false;
        }
        int min = minCredits(ctx, key);
        if (min <= 0) {
            return true;
        }
        return CloudApi.credits(ctx) >= min;
    }

    /** 不可见时给用户看的原因；可见则返回 null。 */
    public static String reason(Context ctx, String key) {
        if (key == null || key.isEmpty() || visible(ctx, key)) {
            return null;
        }
        if (isCloud(key)) {
            if (!online(ctx)) {
                return "需要联网后使用";
            }
            if (!CloudApi.loggedIn(ctx)) {
                return "登录后使用";
            }
        }
        if (KEY_FORUM.equals(key) && config(ctx) == null) {
            return "需要联网获取配置后使用";
        }
        if (!enabled(ctx, key)) {
            return "该功能已关闭";
        }
        return "该功能需要 " + minCredits(ctx, key) + " 积分（当前 "
                + CloudApi.credits(ctx) + "）";
    }

    /** 页面常量 → 功能 key；未登记的页面返回 null（不拦）。 */
    public static String keyForPage(int page) {
        for (String[] pair : PAGE_KEYS) {
            if (page == pageConst(pair[0])) {
                return pair[1];
            }
        }
        return null;
    }

    private static int pageConst(String name) {
        try {
            return HomePageBuilder.class.getField(name).getInt(null);
        } catch (Throwable t) {
            return Integer.MIN_VALUE;
        }
    }

    // ------------------------------------------------------------------ 拉取

    /** 是否需要发请求：过期 且 不在退避窗口内。 */
    public static boolean stale(Context ctx) {
        try {
            long next = sp(ctx).getLong(K_NEXT, 0L);
            if (next > 0 && System.currentTimeMillis() < next) {
                return false;
            }
            long at = sp(ctx).getLong(K_AT, 0L);
            long ttl = sp(ctx).getLong(K_TTL, DEFAULT_TTL_MS);
            return System.currentTimeMillis() - at > ttl;
        } catch (Throwable t) {
            return true;
        }
    }

    /** 标记为过期：下次进前台/开抽屉时立刻拉一次（登录、充值、会员变更后调用）。 */
    public static void markStale(Context ctx) {
        try {
            sp(ctx).edit().putLong(K_AT, 0L).putLong(K_NEXT, 0L).putInt(K_FAILS, 0).apply();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 后台拉一次配置。
     *
     * @param force true = 不等 TTL，立即拉（打开抽屉时用）；仍走 ETag，未变更只收 304
     */
    public static void refreshAsync(final Context ctx, final boolean force, final Runnable done) {
        if (loading || ctx == null) {
            return;
        }
        // 未登录也要拉：/api/features 对匿名请求返回默认配置（features 里 on:false 的必须一起隐藏）。
        // 之前这里为了避开 NetGuard 直接跳过，结果未登录时拿不到任何配置 → fail-open → 后台关掉的模块照样可见。
        // 注意：未登录时请求仍会过 NetGuard，开着代理的环境会按既有策略杀进程，这是产品既定行为。
        // 断网时不发请求（拉也拉不到，还会白等超时）
        if (!online(ctx)) {
            if (done != null) {
                done.run();
            }
            return;
        }
        long now = System.currentTimeMillis();
        if (force) {
            // 失败后拉长到 15s，避免服务端挂了/离线时用户反复开抽屉把请求打爆
            long gap = sp(ctx).getInt(K_FAILS, 0) > 0 ? 15000L : FORCE_MIN_GAP_MS;
            if (now - lastAttemptAt < gap) {
                if (done != null) {
                    done.run();
                }
                return;
            }
        } else if (!stale(ctx)) {
            if (done != null) {
                done.run();
            }
            return;
        }
        lastAttemptAt = now;
        loading = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                String etag = null;
                try {
                    etag = sp(ctx).getString(K_ETAG, null);
                } catch (Throwable ignored) {
                }
                CloudApi.Resp r = null;
                try {
                    r = CloudApi.features(ctx, etag);
                } catch (Throwable ignored) {
                }
                final boolean changed;
                if (r != null && r.code == 304) {
                    touch(ctx);          // 未变更：只更新时间，不重下配置
                    clearBackoff(ctx);
                    changed = false;
                } else if (r != null && r.ok && r.json != null) {
                    changed = save(ctx, r.json, r.etag);
                    clearBackoff(ctx);
                } else {
                    backoff(ctx);        // 失败：指数退避，避免离线时反复打接口
                    changed = false;
                }
                loading = false;
                if (done != null) {
                    android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
                    h.post(new Runnable() {
                        @Override
                        public void run() {
                            if (changed) {
                                version++;
                            }
                            done.run();
                        }
                    });
                }
            }
        }).start();
    }

    /** @return 配置是否真的变了（变了才需要重画界面） */
    private static boolean save(Context ctx, JSONObject r, String etag) {
        try {
            long ttl = DEFAULT_TTL_MS;
            if (r.containsKey("ttl")) {
                ttl = Math.max(60, r.getIntValue("ttl")) * 1000L;
            }
            String newStr = r.toJSONString();
            String oldStr = sp(ctx).getString(K_CFG, null);
            boolean changed = oldStr == null || !oldStr.equals(newStr);
            SharedPreferences.Editor e = sp(ctx).edit()
                    .putString(K_CFG, newStr)
                    .putLong(K_AT, System.currentTimeMillis())
                    .putLong(K_TTL, ttl);
            if (etag != null && !etag.isEmpty()) {
                e.putString(K_ETAG, etag);
            }
            e.apply();
            cfg = r;
            return changed;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void touch(Context ctx) {
        try {
            sp(ctx).edit().putLong(K_AT, System.currentTimeMillis()).apply();
        } catch (Throwable ignored) {
        }
    }

    private static void backoff(Context ctx) {
        try {
            int fails = sp(ctx).getInt(K_FAILS, 0) + 1;
            long delay = Math.min(RETRY_MAX_MS, RETRY_BASE_MS << Math.min(fails - 1, 5));
            sp(ctx).edit()
                    .putInt(K_FAILS, fails)
                    .putLong(K_NEXT, System.currentTimeMillis() + delay)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    private static void clearBackoff(Context ctx) {
        try {
            sp(ctx).edit().putInt(K_FAILS, 0).putLong(K_NEXT, 0L).apply();
        } catch (Throwable ignored) {
        }
    }

    /** 退出登录/切账号时清缓存，避免沿用上一个账号的可见性。 */
    public static void invalidate(Context ctx) {
        cfg = null;
        try {
            sp(ctx).edit().clear().apply();
        } catch (Throwable ignored) {
        }
    }

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE);
    }
}
