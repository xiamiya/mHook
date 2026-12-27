package cn.mhook.tools.wxmd;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 图片转存：下载文章原图（不带 Referer，避免微信图床防盗链占位图）
 * -> 上传到国内公益图床 -> 返回直链并替换 Markdown 中的图片地址。
 *
 * 纯 Java（HttpURLConnection + org.json），没有 Android 依赖，可在 JVM 上单测。
 * 支持的图床（均为免登录游客上传）：
 *   - picui  : PicUI 图床（picui.cn）
 *   - imgchr : 路过图床（imgchr.com）
 *   - boltp  : 闪电图床（www.boltp.com）
 */
public final class ImageBed {

    private ImageBed() {}

    private static final String UA_BROWSER =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/126.0 Safari/537.36";

    private static final String UA_WX = ArticleConverter.UA;

    private static final Pattern IMG_PATTERN =
            Pattern.compile("!\\[[^\\]]*\\]\\((https?://[^)\\s]+)\\)");

    private static final String[] AUTO_ORDER = {"picui", "imgchr", "boltp"};

    public interface Progress {
        void onProgress(int done, int total);
    }

    public static final class TransferResult {
        public String markdown;
        public int total;
        public int uploaded;
        public int failed;
        public String providerLabel = "";
        public String lastError = "";
    }

    public static String labelOf(String key) {
        if ("picui".equals(key)) return "PicUI 图床";
        if ("imgchr".equals(key)) return "路过图床";
        if ("boltp".equals(key)) return "闪电图床";
        return "自动";
    }

    // ------------------------------------------------------------------
    // 入口
    // ------------------------------------------------------------------

    public static TransferResult transfer(String markdown, String providerChoice, Progress progress) {
        TransferResult tr = new TransferResult();
        tr.markdown = markdown == null ? "" : markdown;
        String md = tr.markdown;

        LinkedHashSet<String> urlSet = new LinkedHashSet<>();
        Matcher m = IMG_PATTERN.matcher(md);
        while (m.find()) {
            urlSet.add(m.group(1));
        }
        List<String> urls = new ArrayList<>(urlSet);
        tr.total = urls.size();
        if (urls.isEmpty()) {
            tr.providerLabel = labelOf(providerChoice);
            return tr;
        }

        boolean auto = providerChoice == null || providerChoice.isEmpty() || "auto".equals(providerChoice);
        List<ImageClient> pool = new ArrayList<>();
        if (auto) {
            for (String key : AUTO_ORDER) {
                pool.add(createClient(key));
            }
        } else {
            pool.add(createClient(providerChoice));
        }

        int start = 0;
        Map<String, String> mapping = new LinkedHashMap<>();
        LinkedHashSet<String> usedLabels = new LinkedHashSet<>();
        int ok = 0;
        int failed = 0;
        String lastError = "";

        for (int i = 0; i < urls.size(); i++) {
            if (progress != null) {
                progress.onProgress(i, urls.size());
            }
            String src = urls.get(i);

            Downloaded d;
            try {
                d = downloadImage(src);
            } catch (Exception e) {
                failed++;
                lastError = "原图下载失败：" + msg(e);
                continue;
            }
            if (d.ext == null) {
                failed++;
                lastError = "不支持的图片格式：" + d.mime;
                continue;
            }

            String filename = "wxmd_" + sha1Hex(d.data).substring(0, 16) + "." + d.ext;
            String link = null;
            String err = null;
            int n = pool.size();
            for (int k = 0; k < n; k++) {
                int idx = auto ? (start + k) % n : k;
                ImageClient c = pool.get(idx);
                try {
                    String got = c.upload(d.data, d.mime, filename);
                    if (got != null && got.startsWith("http")) {
                        link = got;
                        if (auto) {
                            start = idx;
                        }
                        usedLabels.add(c.label());
                        break;
                    }
                    err = "接口未返回有效链接";
                } catch (Exception e) {
                    err = msg(e);
                }
            }
            if (link != null) {
                mapping.put(src, link);
                ok++;
            } else {
                failed++;
                lastError = err == null ? "上传失败" : err;
            }
        }

        if (progress != null) {
            progress.onProgress(urls.size(), urls.size());
        }

        tr.markdown = replaceImageLinks(md, mapping);
        tr.uploaded = ok;
        tr.failed = failed;
        tr.lastError = lastError == null ? "" : lastError;
        StringBuilder labels = new StringBuilder();
        for (String l : usedLabels) {
            if (labels.length() > 0) labels.append(" / ");
            labels.append(l);
        }
        tr.providerLabel = labels.length() > 0 ? labels.toString() : labelOf(providerChoice);
        return tr;
    }

    private static ImageClient createClient(String key) {
        if ("imgchr".equals(key)) return new ImgChrClient();
        if ("boltp".equals(key)) return new BoltpClient();
        return new PicUiClient();
    }

    private static String replaceImageLinks(String md, Map<String, String> mapping) {
        if (mapping.isEmpty()) return md;
        Matcher m = IMG_PATTERN.matcher(md);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String full = m.group(0);
            String src = m.group(1);
            String dst = mapping.get(src);
            if (dst != null) {
                String suffix = "](" + src + ")";
                if (full.endsWith(suffix)) {
                    full = full.substring(0, full.length() - suffix.length()) + "](" + dst + ")";
                }
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(full));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String msg(Exception e) {
        String m = e.getMessage();
        return (m == null || m.trim().isEmpty()) ? e.getClass().getSimpleName() : m.trim();
    }

    // ------------------------------------------------------------------
    // 下载原图
    // ------------------------------------------------------------------

    private static final class Downloaded {
        byte[] data;
        String mime;
        String ext;
    }

    private static Downloaded downloadImage(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(15000);
            c.setReadTimeout(25000);
            c.setUseCaches(false);
            c.setRequestProperty("User-Agent", UA_WX);
            c.setRequestProperty("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8");
            int code = c.getResponseCode();
            if (code != 200) {
                throw new Exception("HTTP " + code);
            }
            String ct = c.getContentType();
            if (ct == null) ct = "";
            int semi = ct.indexOf(';');
            if (semi >= 0) ct = ct.substring(0, semi);
            ct = ct.trim().toLowerCase(Locale.US);
            if (ct.equals("image/jpg") || ct.equals("image/pjpeg")) ct = "image/jpeg";
            if (ct.equals("image/x-png")) ct = "image/png";
            if (!ct.startsWith("image/")) {
                throw new Exception("返回的不是图片（" + (ct.isEmpty() ? "未知类型" : ct) + "）");
            }
            byte[] data = readBody(c, code, 20 * 1024 * 1024);
            if (data.length == 0) {
                throw new Exception("图片内容为空");
            }
            Downloaded d = new Downloaded();
            d.data = data;
            d.mime = ct;
            d.ext = extFor(ct);
            return d;
        } finally {
            c.disconnect();
        }
    }

    private static String extFor(String mime) {
        if (mime.equals("image/jpeg")) return "jpg";
        if (mime.equals("image/png")) return "png";
        if (mime.equals("image/gif")) return "gif";
        if (mime.equals("image/webp")) return "webp";
        if (mime.equals("image/bmp") || mime.equals("image/x-ms-bmp")) return "bmp";
        if (mime.equals("image/svg+xml")) return "svg";
        if (mime.equals("image/avif")) return "avif";
        if (mime.equals("image/tiff")) return "tif";
        return null;
    }

    private static String sha1Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(String.format(Locale.US, "%02x", b & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return Long.toHexString(System.nanoTime());
        }
    }

    // ------------------------------------------------------------------
    // HTTP 基础工具
    // ------------------------------------------------------------------

    private interface ImageClient {
        String label();
        String upload(byte[] data, String mime, String filename) throws Exception;
    }

    private static final class Resp {
        int code;
        String body;
    }

    private static Map<String, String> h(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    /** 带手工 Cookie 罐的小会话，避免依赖全局 CookieHandler。 */
    private static final class HttpSession {
        final Map<String, String> cookies = new LinkedHashMap<>();

        HttpURLConnection open(String url, String method) throws IOException {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(15000);
            c.setReadTimeout(35000);
            c.setRequestMethod(method);
            c.setUseCaches(false);
            if (!cookies.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (Map.Entry<String, String> e : cookies.entrySet()) {
                    if (sb.length() > 0) sb.append("; ");
                    sb.append(e.getKey()).append('=').append(e.getValue());
                }
                c.setRequestProperty("Cookie", sb.toString());
            }
            return c;
        }

        void captureCookies(HttpURLConnection c) {
            Map<String, List<String>> hf = c.getHeaderFields();
            if (hf == null) return;
            for (Map.Entry<String, List<String>> e : hf.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase("Set-Cookie") && e.getValue() != null) {
                    for (String sc : e.getValue()) {
                        if (sc == null) continue;
                        int semi = sc.indexOf(';');
                        String kv = semi >= 0 ? sc.substring(0, semi) : sc;
                        int eq = kv.indexOf('=');
                        if (eq > 0) {
                            cookies.put(kv.substring(0, eq).trim(), kv.substring(eq + 1).trim());
                        }
                    }
                }
            }
        }

        String cookie(String name) {
            return cookies.get(name);
        }
    }

    private static void writeUtf8(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.write(b, 0, b.length);
    }

    private static byte[] readBody(HttpURLConnection c, int code, int limit) throws IOException {
        InputStream in;
        if (code >= 400) {
            in = c.getErrorStream();
        } else {
            try {
                in = c.getInputStream();
            } catch (IOException e) {
                in = c.getErrorStream();
            }
        }
        if (in == null) return new byte[0];
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > limit) {
                    throw new IOException("响应内容过大");
                }
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static Resp httpGet(HttpSession s, String url, Map<String, String> headers, int maxBytes) throws IOException {
        HttpURLConnection c = s.open(url, "GET");
        try {
            c.setRequestProperty("User-Agent", UA_BROWSER);
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    c.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            int code = c.getResponseCode();
            s.captureCookies(c);
            byte[] rb = readBody(c, code, maxBytes);
            Resp r = new Resp();
            r.code = code;
            r.body = new String(rb, StandardCharsets.UTF_8);
            return r;
        } finally {
            c.disconnect();
        }
    }

    private static Resp postMultipart(HttpSession s, String url, Map<String, String> fields,
                                      String fileField, String filename, byte[] data, String mime,
                                      Map<String, String> headers) throws IOException {
        String boundary = "----WxmdFormBoundary" + Long.toHexString(System.nanoTime());
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        if (fields != null) {
            for (Map.Entry<String, String> e : fields.entrySet()) {
                writeUtf8(body, "--" + boundary + "\r\n");
                writeUtf8(body, "Content-Disposition: form-data; name=\"" + e.getKey() + "\"\r\n\r\n");
                writeUtf8(body, e.getValue() == null ? "" : e.getValue());
                writeUtf8(body, "\r\n");
            }
        }
        writeUtf8(body, "--" + boundary + "\r\n");
        writeUtf8(body, "Content-Disposition: form-data; name=\"" + fileField + "\"; filename=\"" + filename + "\"\r\n");
        writeUtf8(body, "Content-Type: " + mime + "\r\n\r\n");
        body.write(data, 0, data.length);
        writeUtf8(body, "\r\n--" + boundary + "--\r\n");
        byte[] payload = body.toByteArray();

        HttpURLConnection c = s.open(url, "POST");
        try {
            c.setDoOutput(true);
            c.setDoInput(true);
            c.setRequestProperty("User-Agent", UA_BROWSER);
            c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            c.setRequestProperty("Content-Length", String.valueOf(payload.length));
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    c.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            OutputStream os = c.getOutputStream();
            try {
                os.write(payload);
                os.flush();
            } finally {
                os.close();
            }
            int code = c.getResponseCode();
            s.captureCookies(c);
            byte[] rb = readBody(c, code, 2 * 1024 * 1024);
            Resp r = new Resp();
            r.code = code;
            r.body = new String(rb, StandardCharsets.UTF_8);
            return r;
        } finally {
            c.disconnect();
        }
    }

    private static JSONObject tryParse(String body) {
        if (body == null) return null;
        try {
            return new JSONObject(body);
        } catch (Exception e) {
            return null;
        }
    }

    private static String snippet(String body) {
        if (body == null) return "";
        String s = body.replaceAll("\\s+", " ").trim();
        return s.length() > 100 ? s.substring(0, 100) + "…" : s;
    }

    private static String jsonMessage(JSONObject j) {
        if (j == null) return "";
        String m = j.optString("message", "");
        if (!m.isEmpty()) return m;
        JSONObject err = j.optJSONObject("error");
        if (err != null) {
            m = err.optString("message", "");
            if (!m.isEmpty()) return m;
        }
        return j.optString("msg", "");
    }

    /** 百分号解码（保留 '+' 原样，Cookie 里的 '+' 是字面值）。 */
    private static String decodePercent(String s) {
        if (s == null) return null;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int n = s.length();
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < n) {
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    bos.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            if (c < 0x80) {
                bos.write(c);
            } else {
                byte[] b = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                bos.write(b, 0, b.length);
            }
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static boolean isDirectImageUrl(String u) {
        if (u == null || !(u.startsWith("http://") || u.startsWith("https://"))) return false;
        String low = u.toLowerCase(Locale.US);
        int q = low.indexOf('?');
        if (q >= 0) low = low.substring(0, q);
        return low.endsWith(".png") || low.endsWith(".jpg") || low.endsWith(".jpeg")
                || low.endsWith(".gif") || low.endsWith(".webp") || low.endsWith(".bmp")
                || low.endsWith(".svg") || low.endsWith(".avif");
    }

    // ------------------------------------------------------------------
    // 图床 1：PicUI（免登录，首页会话 + XSRF 校验）
    // ------------------------------------------------------------------

    private static final class PicUiClient implements ImageClient {
        private final HttpSession session = new HttpSession();
        private String xsrf;

        @Override
        public String label() {
            return "PicUI 图床";
        }

        private void init() throws Exception {
            Resp page = httpGet(session, "https://picui.cn/",
                    h("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"),
                    2 * 1024 * 1024);
            if (page.code != 200) {
                throw new Exception("访问 PicUI 失败（HTTP " + page.code + "）");
            }
            xsrf = decodePercent(session.cookie("XSRF-TOKEN"));
            if (xsrf == null || xsrf.isEmpty()) {
                throw new Exception("PicUI 会话初始化失败");
            }
        }

        @Override
        public String upload(byte[] data, String mime, String filename) throws Exception {
            for (int attempt = 0; attempt < 2; attempt++) {
                if (xsrf == null) {
                    init();
                }
                Map<String, String> headers = h(
                        "Accept", "application/json",
                        "Referer", "https://picui.cn/",
                        "Origin", "https://picui.cn",
                        "X-Requested-With", "XMLHttpRequest",
                        "X-XSRF-TOKEN", xsrf
                );
                Resp r = postMultipart(session, "https://picui.cn/api/v1/upload",
                        new LinkedHashMap<String, String>(), "file", filename, data, mime, headers);
                JSONObject j = tryParse(r.body);
                String msg = j == null ? snippet(r.body) : jsonMessage(j);
                boolean csrf = r.code == 419 || msg.toLowerCase(Locale.US).contains("csrf");
                if (!csrf && j != null && j.optBoolean("status", false)) {
                    JSONObject d = j.optJSONObject("data");
                    JSONObject links = d == null ? null : d.optJSONObject("links");
                    String url = links == null ? "" : links.optString("url", "");
                    if (url.startsWith("http")) {
                        return url;
                    }
                }
                if (csrf && attempt == 0) {
                    xsrf = null;
                    continue;
                }
                throw new Exception(msg.isEmpty() ? "上传失败（HTTP " + r.code + "）" : msg);
            }
            throw new Exception("PicUI 会话校验失败");
        }
    }

    // ------------------------------------------------------------------
    // 图床 2：路过图床（免登录，首页内嵌 auth_token）
    // ------------------------------------------------------------------

    private static final class ImgChrClient implements ImageClient {
        private final HttpSession session = new HttpSession();
        private String authToken;

        @Override
        public String label() {
            return "路过图床";
        }

        private void init() throws Exception {
            Resp page = httpGet(session, "https://imgchr.com/",
                    h("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"),
                    3 * 1024 * 1024);
            if (page.code != 200) {
                throw new Exception("访问路过图床失败（HTTP " + page.code + "）");
            }
            Matcher m = Pattern.compile("auth_token[\"']?\\s*[:=]\\s*[\"']([^\"']+)[\"']").matcher(page.body);
            if (!m.find()) {
                throw new Exception("路过图床会话令牌获取失败");
            }
            authToken = m.group(1);
        }

        private static String pickDirectUrl(JSONObject img, String rawBody, String filename) {
            String[] keys = {"url", "display_url", "image_url", "direct_url"};
            for (String k : keys) {
                String v = img.optString(k, "");
                if (isDirectImageUrl(v)) {
                    return v;
                }
            }
            JSONObject file = img.optJSONObject("file");
            JSONObject res = file == null ? null : file.optJSONObject("resource");
            if (res != null) {
                String v = res.optString("url", "");
                if (isDirectImageUrl(v)) {
                    return v;
                }
            }
            String text = rawBody == null ? "" : rawBody.replace("\\/", "/");
            Matcher m = Pattern.compile(
                    "https?://[^\"\\s<>]+?\\.(?:png|jpe?g|gif|webp|bmp|svg|avif)(?:\\?[^\"\\s<>]*)?")
                    .matcher(text);
            String best = null;
            while (m.find()) {
                String cand = m.group();
                if (cand.contains("imgchr.com/i/")) continue;
                if (!filename.isEmpty() && cand.contains(filename)) {
                    return cand;
                }
                if (best == null) best = cand;
            }
            return best;
        }

        @Override
        public String upload(byte[] data, String mime, String filename) throws Exception {
            for (int attempt = 0; attempt < 2; attempt++) {
                if (authToken == null) {
                    init();
                }
                Map<String, String> fields = new LinkedHashMap<>();
                fields.put("action", "upload");
                fields.put("type", "file");
                fields.put("auth_token", authToken);
                fields.put("nsfw", "0");
                Map<String, String> headers = h(
                        "Accept", "application/json, text/javascript, */*; q=0.01",
                        "Referer", "https://imgchr.com/",
                        "Origin", "https://imgchr.com",
                        "X-Requested-With", "XMLHttpRequest"
                );
                Resp r = postMultipart(session, "https://imgchr.com/json", fields,
                        "source", filename, data, mime, headers);
                JSONObject j = tryParse(r.body);
                String msg = j == null ? snippet(r.body) : jsonMessage(j);
                if (j != null && j.optInt("status_code", r.code) == 200 && j.optJSONObject("success") != null) {
                    JSONObject img = j.optJSONObject("image");
                    if (img != null) {
                        String url = pickDirectUrl(img, r.body, filename);
                        if (url != null) {
                            return url;
                        }
                        msg = "未解析到图片直链";
                    }
                }
                String low = msg.toLowerCase(Locale.US);
                boolean retryable = r.code == 403 || low.contains("token") || low.contains("csrf") || msg.contains("令牌");
                if (attempt == 0 && retryable) {
                    authToken = null;
                    continue;
                }
                throw new Exception(msg.isEmpty() ? "上传失败（HTTP " + r.code + "）" : msg);
            }
            throw new Exception("路过图床上传失败");
        }
    }

    // ------------------------------------------------------------------
    // 图床 3：闪电图床（免登录游客存储，需先取分组里的 storage_id）
    // ------------------------------------------------------------------

    private static final class BoltpClient implements ImageClient {
        private final HttpSession session = new HttpSession();
        private String xsrf;
        private String storageId;

        @Override
        public String label() {
            return "闪电图床";
        }

        private void init() throws Exception {
            Resp r = httpGet(session, "https://www.boltp.com/api/v2/group",
                    h("Accept", "application/json", "Referer", "https://www.boltp.com/"),
                    1024 * 1024);
            if (r.code != 200) {
                throw new Exception("访问闪电图床失败（HTTP " + r.code + "）");
            }
            JSONObject j = tryParse(r.body);
            JSONObject data = j == null ? null : j.optJSONObject("data");
            JSONArray storages = data == null ? null : data.optJSONArray("storages");
            if (storages == null || storages.length() == 0) {
                throw new Exception("闪电图床未返回可用存储");
            }
            JSONObject st = storages.optJSONObject(0);
            storageId = st == null ? "" : st.optString("id", "");
            xsrf = decodePercent(session.cookie("XSRF-TOKEN"));
            if (storageId.isEmpty() || xsrf == null || xsrf.isEmpty()) {
                throw new Exception("闪电图床会话初始化失败");
            }
        }

        @Override
        public String upload(byte[] data, String mime, String filename) throws Exception {
            for (int attempt = 0; attempt < 2; attempt++) {
                if (xsrf == null || storageId == null) {
                    init();
                }
                Map<String, String> fields = new LinkedHashMap<>();
                fields.put("storage_id", storageId);
                fields.put("is_public", "1");
                Map<String, String> headers = h(
                        "Accept", "application/json",
                        "Referer", "https://www.boltp.com/",
                        "Origin", "https://www.boltp.com",
                        "X-XSRF-TOKEN", xsrf
                );
                Resp r = postMultipart(session, "https://www.boltp.com/api/v2/upload", fields,
                        "file", filename, data, mime, headers);
                JSONObject j = tryParse(r.body);
                String msg = j == null ? snippet(r.body) : jsonMessage(j);
                if (j != null && "success".equals(j.optString("status"))) {
                    JSONObject d = j.optJSONObject("data");
                    String url = d == null ? "" : d.optString("public_url", "");
                    if (url.startsWith("http")) {
                        return url;
                    }
                }
                boolean csrf = r.code == 419 || msg.toLowerCase(Locale.US).contains("csrf");
                if (csrf && attempt == 0) {
                    xsrf = null;
                    storageId = null;
                    continue;
                }
                throw new Exception(msg.isEmpty() ? "上传失败（HTTP " + r.code + "）" : msg);
            }
            throw new Exception("闪电图床上传失败");
        }
    }
}
