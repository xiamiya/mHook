package cn.mhook.update;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 检查更新：优先读取仓库里的静态元数据（raw / CDN，不受 GitHub API 限流影响），
 * 其次回退到 GitHub Releases API。
 *
 * 背景：api.github.com 未认证请求只有 60 次/小时/IP，很多人共用一个出口 IP 时会直接 403。
 */
public class UpdateChecker {

    /** 仓库根目录的更新元数据（每次发版同步更新）。 */
    private static final String META_RAW =
            "https://raw.githubusercontent.com/xiamiya/mHook/main/update.json";
    private static final String META_CDN =
            "https://cdn.jsdelivr.net/gh/xiamiya/mHook@main/update.json";
    private static final String API =
            "https://api.github.com/repos/xiamiya/mHook/releases/latest";

    public static class ReleaseInfo {
        public String tagName;
        public String name;
        public String body;
        public String apkUrl;
        public long size;
        public String publishedAt;
    }

    private static class HttpError extends Exception {
        final int code;

        HttpError(int code) {
            super("HTTP " + code);
            this.code = code;
        }
    }

    public static ReleaseInfo fetchLatest() throws Exception {
        // 1) 静态元数据（raw → CDN），无 API 限流
        String[] metas = {META_RAW, META_CDN};
        for (String u : metas) {
            try {
                ReleaseInfo info = parseMeta(JSONObject.parseObject(
                        new String(get(u), StandardCharsets.UTF_8)));
                if (info != null) return info;
            } catch (Throwable ignored) {
                // 继续尝试下一个来源
            }
        }
        // 2) 回退 GitHub API
        try {
            return parseApi(JSONObject.parseObject(
                    new String(get(API), StandardCharsets.UTF_8)));
        } catch (HttpError e) {
            if (e.code == 403) {
                throw new Exception("更新服务繁忙（GitHub 接口限流），请稍后再试");
            }
            if (e.code == 404) {
                throw new Exception("尚未发布任何版本");
            }
            throw new Exception(e.getMessage());
        }
    }

    /** 解析 update.json：{version, notes, url, size, page, published_at}。 */
    private static ReleaseInfo parseMeta(JSONObject o) {
        if (o == null) return null;
        String ver = o.getString("version");
        String url = o.getString("url");
        if (ver == null || ver.isEmpty() || url == null || url.isEmpty()) return null;
        ReleaseInfo info = new ReleaseInfo();
        info.tagName = ver.startsWith("v") || ver.startsWith("V") ? ver : "v" + ver;
        info.name = o.getString("name");
        if (info.name == null || info.name.isEmpty()) info.name = info.tagName;
        info.body = o.getString("notes");
        info.apkUrl = url;
        info.size = o.getLongValue("size");
        info.publishedAt = o.getString("published_at");
        return info;
    }

    private static ReleaseInfo parseApi(JSONObject o) throws Exception {
        if (o == null) throw new Exception("返回数据为空");
        ReleaseInfo info = new ReleaseInfo();
        info.tagName = o.getString("tag_name");
        info.name = o.getString("name");
        info.body = o.getString("body");
        info.publishedAt = o.getString("published_at");
        JSONArray assets = o.getJSONArray("assets");
        if (assets != null) {
            for (Object a : assets) {
                JSONObject asset = (JSONObject) a;
                String n = asset.getString("name");
                if (n != null && n.endsWith(".apk")) {
                    info.apkUrl = asset.getString("browser_download_url");
                    info.size = asset.getLongValue("size");
                    break;
                }
            }
        }
        if (info.tagName == null || info.tagName.isEmpty()) throw new Exception("版本信息缺失");
        return info;
    }

    private static byte[] get(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(15000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "mHook-Android");
        conn.setRequestProperty("Accept", "application/json, text/plain, */*");
        conn.setRequestProperty("Cache-Control", "no-cache");
        int code = conn.getResponseCode();
        if (code != 200) {
            conn.disconnect();
            throw new HttpError(code);
        }
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        try (InputStream in = conn.getInputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        }
        conn.disconnect();
        // 一次性按 UTF-8 解码：分块解码会把跨 read 边界的多字节汉字截断，导致更新日志乱码
        return bos.toByteArray();
    }

    /** 返回 >0 表示 v1 较新，=0 相同，<0 表示 v2 较新。 */
    public static int compareVersion(String v1, String v2) {
        int[] a = parseSegments(v1), b = parseSegments(v2);
        int n = Math.max(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = i < a.length ? a[i] : 0;
            int y = i < b.length ? b[i] : 0;
            if (x != y) return Integer.compare(x, y);
        }
        return 0;
    }

    private static int[] parseSegments(String v) {
        if (v == null) v = "";
        v = v.trim();
        if (v.startsWith("v") || v.startsWith("V")) v = v.substring(1);
        String[] parts = v.split("[^0-9]+");
        int[] r = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                r[i] = Integer.parseInt(parts[i]);
            } catch (Throwable t) {
                r[i] = 0;
            }
        }
        return r;
    }
}
