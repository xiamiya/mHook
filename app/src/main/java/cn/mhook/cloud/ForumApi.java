package cn.mhook.cloud;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import com.alibaba.fastjson.JSONObject;

import cn.mhook.cloud.CloudApi.CloudException;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;


/**
 * 论坛（bbs-go）接入。
 *
 * <p>登录链路：用 App 自己存的 {@code sid} 当 Cookie 请求
 * {@code /oauth/authorize}，从 302 的 Location 里取 code，再 POST 换论坛 token。
 * 全程 3 个 HTTP 请求，没有 WebView。
 *
 * <p>几个必须守住的点：
 * <ul>
 *   <li>{@code setInstanceFollowRedirects(false)}——跟随就会落到 callback 网页，还拿不到 code；</li>
 *   <li>sid 只放 {@code Cookie} 头，<b>不能</b>放 Authorization（工作台的 current_user 只读 Cookie）；</li>
 *   <li>论坛接口用 {@code Authorization: Bearer <bbsgo_token>}；</li>
 *   <li>论坛响应 HTTP 恒 200，成败看 {@code success} 字段；{@code data} / {@code data.results} 可能是 null。</li>
 * </ul>
 */
public final class ForumApi {

    /**
     * 论坛站点基地址。
     * 开源版本不内置线上论坛地址；部署自己的 bbs-go 站点后改成实际地址即可。
     */
    public static final String BASE = "https://forum.example.com";

    private static final String UA = "mHookApp/1.0";

    private static final String SP = "mhook_cloud";
    private static final String K_TOKEN = "forum_token";

    private ForumApi() {
    }

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(SP, Context.MODE_PRIVATE);
    }

    public static String token(Context c) {
        String t = sp(c).getString(K_TOKEN, "");
        return t == null ? "" : t;
    }

    public static boolean hasToken(Context c) {
        return !token(c).isEmpty();
    }

    public static void clearToken(Context c) {
        sp(c).edit().remove(K_TOKEN).apply();
    }

    private static void saveToken(Context c, String t) {
        sp(c).edit().putString(K_TOKEN, t == null ? "" : t).apply();
    }

    // ------------------------------------------------------------------ 登录

    /**
     * 用 XM 会话静默换论坛 token。
     *
     * @return 论坛 user 对象（可能为 null，但 token 已存）
     * @throws CloudException sid 失效 / 服务端拒绝时，message 面向用户可直接展示
     */
    public static JSONObject forumLogin(Context ctx) throws Exception {
        String sid = CloudApi.sid(ctx);
        if (sid == null || sid.isEmpty()) {
            throw new CloudException("请先登录工作台账号");
        }
        guard(ctx);

        // ① 让 bbs-go 生成 authUrl（state/nonce/verifier 由它自己缓存）
        JSONObject cfg = call(ctx, "GET",
                "/api/login/oidc_login_config?provider=xm&redirect=/topics", null,
                false, 15000);
        JSONObject data = cfg.getJSONObject("data");
        if (data == null) {
            throw new CloudException("论坛未返回授权地址");
        }
        String authUrl = data.getString("authUrl");
        if (authUrl == null || authUrl.isEmpty()) {
            throw new CloudException("论坛未返回授权地址");
        }
        String state = Uri.parse(authUrl).getQueryParameter("state");

        // ② 带着 sid Cookie 请求 authorize，手动截 302
        HttpURLConnection c = null;
        String loc;
        int code;
        try {
            c = (HttpURLConnection) new URL(authUrl).openConnection();
            c.setInstanceFollowRedirects(false);   // 关键：不跟随
            c.setRequestProperty("Cookie", "sid=" + sid);
            c.setRequestProperty("User-Agent", UA);
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
            code = c.getResponseCode();
            loc = c.getHeaderField("Location");
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
        if (code != 302) {
            throw new CloudException("论坛授权失败（HTTP " + code + "）");
        }
        if (loc == null || loc.contains("login.html")) {
            throw new CloudException("工作台登录已过期，请重新登录");
        }
        String authCode = Uri.parse(loc).getQueryParameter("code");
        if (authCode == null || authCode.isEmpty()) {
            throw new CloudException("没拿到论坛授权码");
        }

        // ③ code 换 token
        JSONObject body = new JSONObject();
        body.put("code", authCode);
        body.put("state", state);
        JSONObject r = call(ctx, "POST", "/api/login/oidc_login_submit", body, false, 15000);
        JSONObject d = r.getJSONObject("data");
        if (d == null) {
            throw new CloudException("论坛登录失败");
        }
        String t = d.getString("token");
        if (t == null || t.isEmpty()) {
            throw new CloudException("论坛未返回 token");
        }
        saveToken(ctx, t);
        return d.getJSONObject("user");
    }

    /** 已登录工作台就该有论坛 token；没有就换一次。返回是否可用。 */
    public static boolean ensureLogin(Context ctx) {
        if (hasToken(ctx)) {
            return true;
        }
        if (!CloudApi.loggedIn(ctx)) {
            return false;
        }
        try {
            forumLogin(ctx);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------ 读接口

    /** 帖子列表。categoryId: 0=最新 -1=推荐 -2=关注(需登录)；sort: latestPublish 或默认。 */
    public static JSONObject topics(Context ctx, int categoryId, String sort, String cursor)
            throws Exception {
        StringBuilder p = new StringBuilder("/api/topic/topics?categoryId=")
                .append(categoryId)
                .append("&cursor=").append(cursor == null || cursor.isEmpty() ? "0" : cursor);
        if (sort != null && !sort.isEmpty()) {
            p.append("&sort=").append(sort);
        }
        return call(ctx, "GET", p.toString(), null, true, 15000);
    }

    public static JSONObject topic(Context ctx, String id) throws Exception {
        return call(ctx, "GET", "/api/topic/" + Uri.encode(id), null, true, 15000);
    }

    public static JSONObject comments(Context ctx, String topicId, String cursor)
            throws Exception {
        return call(ctx, "GET", "/api/comment/comments?entityType=topic&entityId="
                + Uri.encode(topicId) + "&cursor="
                + (cursor == null || cursor.isEmpty() ? "0" : cursor), null, true, 15000);
    }

    // ------------------------------------------------------------------ 写接口

    /** 发帖（需登录）。App 侧统一按 Markdown 提交，服务端会渲染。 */
    public static JSONObject createTopic(Context ctx, int categoryId, String title, String content)
            throws Exception {
        return createTopic(ctx, categoryId, title, content, "markdown");
    }

    /** 发帖（需登录）。contentType: markdown / html / text。 */
    public static JSONObject createTopic(Context ctx, int categoryId, String title, String content,
                                         String contentType) throws Exception {
        return createTopic(ctx, categoryId, title, content, contentType, "");
    }

    /** 发帖（带隐藏内容）。 */
    public static JSONObject createTopic(Context ctx, int categoryId, String title, String content,
                                         String contentType, String hideContent) throws Exception {
        return createTopic(ctx, categoryId, title, content, contentType, hideContent, null);
    }

    /** 发帖（带标签 + 隐藏内容）。tags 为空时提交空数组。 */
    public static JSONObject createTopic(Context ctx, int categoryId, String title, String content,
                                         String contentType, String hideContent,
                                         java.util.List<String> tags) throws Exception {
        requireToken(ctx);
        JSONObject body = new JSONObject();
        body.put("type", 0);
        body.put("categoryId", categoryId);
        body.put("title", title == null ? "" : title);
        body.put("content", content == null ? "" : content);
        body.put("contentType", contentType == null ? "markdown" : contentType);
        com.alibaba.fastjson.JSONArray arr = new com.alibaba.fastjson.JSONArray();
        if (tags != null) {
            for (String t : tags) {
                if (t != null && !t.trim().isEmpty()) {
                    arr.add(t.trim());
                }
            }
        }
        body.put("tags", arr);
        body.put("imageList", new com.alibaba.fastjson.JSONArray());
        body.put("hideContent", hideContent == null ? "" : hideContent);
        body.put("bountyScore", 0);
        return call(ctx, "POST", "/api/topic/create", body, true, 20000);
    }

    /** 评论（需登录）。注意 imageList 在评论里是「字符串化的 JSON 数组」。 */
    public static JSONObject createComment(Context ctx, String topicId, String content)
            throws Exception {
        requireToken(ctx);
        JSONObject body = new JSONObject();
        body.put("entityType", "topic");
        body.put("entityId", topicId);
        body.put("content", content == null ? "" : content);
        body.put("imageList", "[]");
        body.put("quoteId", 0);
        return call(ctx, "POST", "/api/comment/create", body, true, 20000);
    }

    /** 论坛签到（需登录），积分直接进工作台账本。 */
    public static JSONObject checkin(Context ctx) throws Exception {
        requireToken(ctx);
        return call(ctx, "POST", "/api/checkin/checkin", new JSONObject(), true, 20000);
    }

    /** 今天签到了没（需登录）。 */
    public static JSONObject checkinStatus(Context ctx) throws Exception {
        return call(ctx, "GET", "/api/checkin/checkin", null, true, 15000);
    }

    /** 当前登录用户；未登录/失效返回 null（用于判断缓存 token 还能不能用）。 */
    public static JSONObject currentUser(Context ctx) {
        try {
            JSONObject r = call(ctx, "GET", "/api/user/current", null, true, 15000);
            return r.getJSONObject("data");
        } catch (Throwable t) {
            return null;
        }
    }

    /** 站点配置：里面 enableHideContent 决定发帖页要不要给"隐藏内容"编辑器。 */
    public static JSONObject siteConfig(Context ctx) throws Exception {
        return call(ctx, "GET", "/api/config/configs", null, true, 15000);
    }

    /** 列表/详情页用的分类（裸数组）。 */
    public static JSONObject categories(Context ctx) throws Exception {
        return call(ctx, "GET", "/api/topic/categories", null, true, 15000);
    }

    private static void requireToken(Context ctx) throws Exception {
        if (hasToken(ctx)) {
            return;
        }
        if (!CloudApi.loggedIn(ctx)) {
            throw new CloudException("请先登录工作台账号");
        }
        forumLogin(ctx);
    }

    /** 纯文本包成段落；已经是 HTML 的原样返回。 */
    private static String toHtml(String s) {
        String t = s == null ? "" : s.trim();
        if (t.isEmpty()) {
            return "";
        }
        if (t.contains("<p>") || t.contains("<br") || t.contains("<div")) {
            return t;
        }
        StringBuilder sb = new StringBuilder();
        for (String line : t.split("\\n")) {
            sb.append("<p>").append(line.replace("&", "&amp;")
                    .replace("<", "&lt;").replace(">", "&gt;")).append("</p>");
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ HTTP

    private static void guard(Context ctx) {
        if (NetGuard.detect(ctx) != null) {
            NetGuard.hardKill(ctx);
            throw new IllegalStateException("network blocked");
        }
    }

    /**
     * 调论坛接口并校验 {@code success}。
     *
     * @param withAuth 是否带 Authorization Bearer
     */
    private static JSONObject call(Context ctx, String method, String path, JSONObject body,
                                   boolean withAuth, int timeout) throws Exception {
        guard(ctx);
        byte[] data = body == null ? null
                : body.toJSONString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(path.startsWith("http") ? path : BASE + path)
                    .openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(Math.min(timeout, 15000));
            c.setReadTimeout(timeout);
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("User-Agent", UA);
            if (withAuth) {
                String t = token(ctx);
                if (!t.isEmpty()) {
                    c.setRequestProperty("Authorization", "Bearer " + t);
                }
            }
            if (data != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setFixedLengthStreamingMode(data.length);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(data);
                }
            }
            int httpCode = c.getResponseCode();
            InputStream in = httpCode >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = readAll(in);
            if (text == null || text.isEmpty()) {
                throw new CloudException("论坛无响应（HTTP " + httpCode + "）");
            }
            JSONObject o;
            try {
                o = JSONObject.parseObject(text);
            } catch (Throwable t) {
                throw new CloudException("论坛返回格式异常");
            }
            if (o == null) {
                throw new CloudException("论坛返回为空");
            }
            // 成败看 success，不看 HTTP 状态码
            if (!o.getBooleanValue("success")) {
                String msg = o.getString("message");
                if ("请先登录".equals(msg)) {
                    clearToken(ctx);
                }
                throw new CloudException(msg == null || msg.isEmpty() ? "论坛请求失败" : msg);
            }
            return o;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) {
            return "";
        }
        try (InputStream i = in) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = i.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
