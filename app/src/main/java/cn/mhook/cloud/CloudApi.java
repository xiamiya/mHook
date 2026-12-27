package cn.mhook.cloud;

import android.content.Context;
import android.content.SharedPreferences;

import com.alibaba.fastjson.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * mhook 云服务客户端（后台服务）。
 *
 * <p>登录态是服务端下发的 {@code sid} Cookie（HttpOnly，remember=true 时约 7 天）。
 * 这里手动保存并在后续请求里带回，不依赖 WebView / CookieManager。
 *
 * <p>开源版本只保留账号 / 会员 / 公告 / 远端功能开关等基础能力；
 * 云脱壳、云脱修、压力测试相关的任务、上传、下载、压测接口已全部移除。
 *
 * <p>所有方法都是同步阻塞的，调用方必须放在工作线程。
 */
public final class CloudApi {

    /**
     * 后端服务基地址。
     *
     * <p>开源版本不内置线上服务器地址；部署自己的后端后，把这里改成实际地址即可。
     */
    public static String BASE = "https://api.example.com";

    private static final String SP = "mhook_cloud";
    private static final String K_SID = "sid";
    private static final String K_NAME = "name";
    private static final String K_CREDITS = "credits";

    private CloudApi() {
    }

    // ---------------------------------------------------------------- 会话

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE);
    }

    public static String sid(Context ctx) {
        return sp(ctx).getString(K_SID, null);
    }

    public static boolean loggedIn(Context ctx) {
        String s = sid(ctx);
        return s != null && !s.isEmpty();
    }

    public static String userName(Context ctx) {
        return sp(ctx).getString(K_NAME, "");
    }

    public static int credits(Context ctx) {
        return sp(ctx).getInt(K_CREDITS, 0);
    }

    private static void saveSession(Context ctx, String sid, JSONObject user, int credits) {
        SharedPreferences.Editor e = sp(ctx).edit();
        if (sid != null) {
            e.putString(K_SID, sid);
        }
        if (user != null) {
            e.putString(K_NAME, user.getString("name"));
        }
        if (credits >= 0) {
            e.putInt(K_CREDITS, credits);
        }
        e.apply();
        // 顺带刷新 VIP：/api/me 与 /api/vip 的 vip 结构一致
        if (user != null && user.containsKey("vip")) {
            saveVip(ctx, user.getJSONObject("vip"));
        }
    }

    public static void clearSession(Context ctx) {
        sp(ctx).edit().remove(K_SID).remove(K_NAME).remove(K_CREDITS)
                .remove(K_VIP_ON).remove(K_VIP_LABEL).remove(K_VIP_DAYS).remove(K_VIP_FOREVER)
                .apply();
    }

    // ---------------------------------------------------------------- 账号

    /** 登录；失败时抛 CloudException（message 为服务端中文提示）。 */
    public static JSONObject login(Context ctx, String name, String password, boolean remember) throws Exception {
        JSONObject body = new JSONObject();
        body.put("name", name);
        body.put("password", password);
        body.put("remember", remember);
        Resp r = post(ctx, "/api/login", body, 20000);
        if (!r.ok) {
            throw new CloudException(r.error);
        }
        saveSession(ctx, r.sid, r.json.getJSONObject("user"), -1);
        try {
            me(ctx);
        } catch (Exception ignored) {
        }
        return r.json;
    }

    /** 邀请码归一化：去掉空白 / 横杠 / 下划线并转大写（与网页端一致）。 */
    public static String normInvite(String code) {
        return code == null ? "" : code.replaceAll("[\\s\\-_]", "").toUpperCase();
    }

    /** 注册前校验邀请码是否可用（不核销）。 */
    public static JSONObject checkInvite(Context ctx, String code) throws Exception {
        JSONObject body = new JSONObject();
        body.put("code", normInvite(code));
        Resp r = post(ctx, "/api/register/check", body, 15000);
        return r.json != null ? r.json : new JSONObject();
    }

    /** 邀请码注册；成功后服务端会直接下发会话，等于已登录。 */
    public static JSONObject register(Context ctx, String code, String name, String password)
            throws Exception {
        JSONObject body = new JSONObject();
        body.put("code", normInvite(code));
        body.put("name", name);
        body.put("password", password);
        body.put("remember", true);
        Resp r = post(ctx, "/api/register", body, 20000);
        if (!r.ok) {
            throw new CloudException(r.error);
        }
        try {
            me(ctx);
        } catch (Exception ignored) {
        }
        return r.json;
    }

    /** 拉取当前账号信息，同时刷新本地缓存的积分。 */
    public static JSONObject me(Context ctx) throws Exception {
        Resp r = get(ctx, "/api/me", 15000);
        if (!r.ok) {
            if (r.code == 401) {
                clearSession(ctx);
            }
            throw new CloudException(r.error);
        }
        JSONObject user = r.json.getJSONObject("user");
        int credits = r.json.containsKey("credits")
                ? r.json.getIntValue("credits")
                : (user != null ? user.getIntValue("credits") : -1);
        saveSession(ctx, null, user, credits);
        return r.json;
    }

    /**
     * 远端功能开关：GET /api/features。
     * 支持 ETag：带 If-None-Match，服务端未变更时回 304（无响应体，省流量），
     * 此时返回的 Resp.code == 304，调用方沿用本地配置即可。
     */
    public static Resp features(Context ctx, String etag) throws Exception {
        java.util.Map<String, String> h = new java.util.HashMap<>();
        if (etag != null && !etag.isEmpty()) {
            h.put("If-None-Match", etag);
        }
        Resp r = request(ctx, "GET", "/api/features", null, 12000, null, h);
        if (r.code == 304) {
            return r;
        }
        if (!r.ok) {
            throw new CloudException(r.error);
        }
        return r;
    }

    /** 带 Bearer 的请求头（部分接口在 Cookie 认证失败时回退到 Bearer）。 */
    private static java.util.Map<String, String> bearer(Context ctx) {
        java.util.Map<String, String> h = new java.util.HashMap<>();
        String s = sid(ctx);
        if (s != null && !s.isEmpty()) {
            h.put("Authorization", "Bearer " + s);
        }
        return h;
    }

    // ---------------------------------------------------------------- VIP

    private static final String K_VIP_ON = "vip_active";
    private static final String K_VIP_LABEL = "vip_label";
    private static final String K_VIP_DAYS = "vip_days";
    private static final String K_VIP_FOREVER = "vip_forever";

    /** 会员是否有效（服务端算好的结论，客户端不拿本地时间比 until）。 */
    public static boolean vipActive(Context ctx) {
        return sp(ctx).getBoolean(K_VIP_ON, false);
    }

    public static String vipLabel(Context ctx) {
        String s = sp(ctx).getString(K_VIP_LABEL, "");
        return s == null ? "" : s;
    }

    public static int vipDays(Context ctx) {
        return sp(ctx).getInt(K_VIP_DAYS, 0);
    }

    public static boolean vipForever(Context ctx) {
        return sp(ctx).getBoolean(K_VIP_FOREVER, false);
    }

    /** 徽章文案：「季卡 · 剩 120 天」/「永久会员」/ 非会员空串。 */
    public static String vipText(Context ctx) {
        if (!vipActive(ctx)) {
            return "";
        }
        if (vipForever(ctx)) {
            return "永久会员";
        }
        String label = vipLabel(ctx);
        if (label.isEmpty()) {
            label = "会员";
        }
        int days = vipDays(ctx);
        return days > 0 ? (label + " · 剩 " + days + " 天") : label;
    }

    /** 缓存 vip 对象（/api/me 的 user.vip 与 /api/vip 的 vip 结构相同）。 */
    public static void saveVip(Context ctx, JSONObject vip) {
        if (vip == null) {
            return;
        }
        try {
            String label = vip.getString("label");
            sp(ctx).edit()
                    .putBoolean(K_VIP_ON, vip.getBooleanValue("active"))
                    .putString(K_VIP_LABEL, label == null ? "" : label)
                    .putInt(K_VIP_DAYS, vip.getIntValue("days_left"))
                    .putBoolean(K_VIP_FOREVER, vip.getBooleanValue("forever"))
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 我的 VIP 状态 + 卡类型。
     * 注意：走 Cookie 认证（Bearer 存的是 app_tokens 里的 token，不是 sid，打这里会 401）。
     */
    public static JSONObject vipMine(Context ctx) throws Exception {
        Resp r = get(ctx, "/api/vip", 10000);
        if (!r.ok) {
            throw new CloudException(r.error);
        }
        saveVip(ctx, r.json.getJSONObject("vip"));
        return r.json;
    }

    /** 兑换 VIP 卡密；成功响应里直接带最新 vip，不用再拉一次。 */
    public static JSONObject vipRedeem(Context ctx, String code) throws Exception {
        JSONObject body = new JSONObject();
        body.put("code", code == null ? "" : code.trim());
        Resp r = post(ctx, "/api/vip/redeem", body, 15000);
        if (!r.ok) {
            throw new CloudException(r.error);
        }
        saveVip(ctx, r.json.getJSONObject("vip"));
        return r.json;
    }

    public static void logout(Context ctx) {
        try {
            post(ctx, "/api/logout", new JSONObject(), 8000);
        } catch (Exception ignored) {
        }
        clearSession(ctx);
    }

    /** 用兑换码充积分，返回 {credits, balance}。 */
    public static JSONObject redeem(Context ctx, String code) throws Exception {
        JSONObject body = new JSONObject();
        body.put("code", code);
        Resp r = post(ctx, "/api/redeem", body, 15000);
        if (!r.ok) {
            throw new CloudException(r.error);
        }
        int balance = r.json.getIntValue("balance");
        saveSession(ctx, null, null, balance);
        return r.json;
    }

    public static JSONObject changePassword(Context ctx, String oldPw, String newPw) throws Exception {
        JSONObject body = new JSONObject();
        body.put("old", oldPw);
        body.put("new", newPw);
        Resp r = post(ctx, "/api/password", body, 15000);
        if (!r.ok) {
            throw new CloudException(r.error);
        }
        return r.json;
    }

    // ---------------------------------------------------------------- 公告

    /**
     * 弹窗公告。{ok,on,text,version}
     *
     * <p>失败返回 null（不抛异常）——公告是附属信息，拉不到不该打断用户。
     */
    public static JSONObject notice(Context ctx) throws Exception {
        // Cookie 优先：/api/notice 与网页端共用一个 sid；
        // Bearer 走的是 app_tokens 表里的 token，把 sid 当 Bearer 发会 401。
        Resp r = get(ctx, "/api/notice", 10000);
        if (!r.ok && r.code == 401) {
            r = request(ctx, "GET", "/api/notice", null, 10000, null, bearer(ctx));
        }
        if (!r.ok) {
            lastNoticeError = "HTTP " + r.code + " " + (r.error == null ? "" : r.error);
            return null;
        }
        lastNoticeError = null;
        return r.json;
    }

    /** 最近一次拉公告的失败原因（成功或未拉取时为 null），供设置页手动查看时提示。 */
    public static String lastNoticeError;

    // ---------------------------------------------------------------- 底层

    public static final class CloudException extends Exception {
        /** 服务端错误响应体（可能含 need/have/frozen 等字段），无则 null。 */
        public final JSONObject body;
        /** HTTP 状态码（0 = 未知 / 本地异常）。 */
        public final int code;

        CloudException(String msg) {
            this(msg, null, 0);
        }

        CloudException(String msg, JSONObject body) {
            this(msg, body, 0);
        }

        CloudException(String msg, JSONObject body, int code) {
            // 任何异常文案都先抹掉 URL / 域名 / IP，避免后台地址被回显
            super(NetGuard.sanitize(msg == null || msg.isEmpty() ? "请求失败" : msg));
            this.body = body;
            this.code = code;
        }
    }

    public static final class Resp {
        boolean ok;
        String error;
        int code;
        String sid;
        String etag;
        JSONObject json;
    }

    private static Resp post(Context ctx, String path, JSONObject body, int timeout) throws Exception {
        return request(ctx, "POST", path, "application/json", timeout,
                body == null ? new byte[0] : body.toJSONString().getBytes(StandardCharsets.UTF_8));
    }

    private static Resp get(Context ctx, String path, int timeout) throws Exception {
        return request(ctx, "GET", path, null, timeout, null);
    }

    private static Resp request(Context ctx, String method, String path, String contentType,
                                int timeout, Object payload) throws Exception {
        return request(ctx, method, path, contentType, timeout, payload, null);
    }

    private static Resp request(Context ctx, String method, String path, String contentType,
                                int timeout, Object payload,
                                java.util.Map<String, String> extraHeaders) throws Exception {
        // 防抓包：命中代理 / VPN 时静默结束进程（不提示、不落日志）
        if (NetGuard.detect(ctx) != null) {
            NetGuard.hardKill(ctx);
            throw new IllegalStateException("network blocked");
        }
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(path.startsWith("http") ? path : BASE + path).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(Math.min(timeout, 15000));
            c.setReadTimeout(timeout);
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("User-Agent", "mhook-android/1.0");
            String s = sid(ctx);
            if (s != null && !s.isEmpty()) {
                c.setRequestProperty("Cookie", "sid=" + s);
            }
            if (extraHeaders != null) {
                for (java.util.Map.Entry<String, String> e : extraHeaders.entrySet()) {
                    c.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            if (payload != null) {
                c.setDoOutput(true);
                if (contentType != null) {
                    c.setRequestProperty("Content-Type", contentType);
                }
                byte[] data = (byte[]) payload;
                c.setFixedLengthStreamingMode(data.length);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(data);
                }
            }
            Resp r = new Resp();
            r.code = c.getResponseCode();
            String setCookie = c.getHeaderField("Set-Cookie");
            if (setCookie != null) {
                for (String part : setCookie.split(";")) {
                    String p = part.trim();
                    if (p.startsWith("sid=")) {
                        r.sid = p.substring(4);
                    }
                }
            }
            r.etag = c.getHeaderField("ETag");
            if (r.code == 304) {
                // 未变更：服务端不返回体，调用方沿用本地配置
                r.ok = true;
                r.json = new JSONObject();
                return r;
            }
            InputStream is = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = is == null ? "" : read(is);
            try {
                r.json = text.isEmpty() ? new JSONObject() : JSONObject.parseObject(text);
            } catch (Exception e) {
                r.json = new JSONObject();
                r.json.put("ok", false);
                r.json.put("error", "返回格式异常");
            }
            r.ok = r.json.getBooleanValue("ok");
            r.error = r.json.getString("error");
            if (r.ok && r.sid != null) {
                saveSession(ctx, r.sid, null, -1);
            }
            return r;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    private static String read(InputStream is) throws Exception {
        try (InputStream in = is; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
