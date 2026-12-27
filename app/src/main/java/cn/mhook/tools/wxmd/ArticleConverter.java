package cn.mhook.tools.wxmd;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 微信公众号文章 -> Markdown 转换核心（纯 Java，无 Android 依赖）。
 */
public final class ArticleConverter {

    private ArticleConverter() {}

    public static final String UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 16_6 like Mac OS X) "
                    + "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.6 "
                    + "Mobile/15E148 Safari/604.1";

    private static final int MAX_HTML_BYTES = 20 * 1024 * 1024;

    private static final String[] NOISE_PREFIXES = {
            "往期推荐", "球分享", "点分享", "点击阅读原文", "微信扫一扫",
            "长按识别二维码", "喜欢此内容的人还喜欢", "预览时标签不可点",
            "继续滑动看下一个", "向上滑动看下一个"
    };

    public static class ConvertError extends Exception {
        public ConvertError(String message) {
            super(message);
        }
    }

    public static class FetchResult {
        public String html;
        public String finalUrl;
    }

    public static class Result {
        public String title;
        public String account;
        public String author;
        public String publishTime;
        public String sourceUrl;
        public String markdown;
        public int chars;
        public int lines;
        public int headings;
        public int codeBlocks;
        public int tables;
        public int images;
    }

    // ------------------------------------------------------------------
    // 入口
    // ------------------------------------------------------------------

    public static Result convertUrl(String rawUrl) throws ConvertError {
        String url = normalizeUrl(rawUrl);
        FetchResult fr = fetchHtml(url);
        return parseArticle(fr.html, fr.finalUrl);
    }

    // ------------------------------------------------------------------
    // URL 规范化与抓取
    // ------------------------------------------------------------------

    public static String normalizeUrl(String raw) throws ConvertError {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) {
            throw new ConvertError("请输入微信公众号文章链接");
        }
        s = s.replace("&amp;", "&").replace("\u200b", "").replace("\ufeff", "");
        Matcher m = Pattern.compile("https?://[^\\s]+").matcher(s);
        if (!m.find()) {
            throw new ConvertError("链接格式不正确，请粘贴以 https://mp.weixin.qq.com/s/ 开头的文章链接");
        }
        String url = m.group();
        while (url.length() > 0) {
            char c = url.charAt(url.length() - 1);
            if (c == ')' || c == '}' || c == '>' || c == ']' || c == '.' || c == ',' || c == ';'
                    || c == '\'' || c == '"' || c == '，' || c == '。' || c == '）' || c == '；' || c == '：' || c == '、') {
                url = url.substring(0, url.length() - 1);
            } else {
                break;
            }
        }
        try {
            URL u = new URL(url);
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.US);
            if (!"mp.weixin.qq.com".equals(host)) {
                throw new ConvertError("目前仅支持 mp.weixin.qq.com 的公众号文章链接");
            }
        } catch (MalformedURLException e) {
            throw new ConvertError("链接格式不正确，请检查后重试");
        }
        return url;
    }

    public static FetchResult fetchHtml(String urlStr) throws ConvertError {
        HttpURLConnection conn = null;
        try {
            URL u = new URL(urlStr);
            conn = (HttpURLConnection) u.openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(25000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
            conn.setRequestProperty("Referer", "https://mp.weixin.qq.com/");
            conn.setUseCaches(false);

            int code = conn.getResponseCode();
            if (code != 200) {
                if (code == 404) {
                    throw new ConvertError("文章不存在或已被删除（HTTP 404）");
                }
                throw new ConvertError("抓取失败（HTTP " + code + "），请稍后重试");
            }
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            try {
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_HTML_BYTES) {
                        throw new ConvertError("页面内容过大，暂不支持转换");
                    }
                    bos.write(buf, 0, n);
                }
            } finally {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
            FetchResult r = new FetchResult();
            r.html = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            r.finalUrl = conn.getURL().toString();
            return r;
        } catch (ConvertError e) {
            throw e;
        } catch (SocketTimeoutException e) {
            throw new ConvertError("抓取文章超时，请检查网络后重试");
        } catch (IOException e) {
            throw new ConvertError("无法访问该链接，请确认网络正常后重试");
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    // ------------------------------------------------------------------
    // 文章解析与元信息
    // ------------------------------------------------------------------

    private static String meta(Document soup, String attr, String value) {
        for (Element m : soup.select("meta")) {
            if (value.equals(m.attr(attr))) {
                String c = m.attr("content");
                return c == null ? "" : c.trim();
            }
        }
        return "";
    }

    private static String cleanInline(Element el) {
        return el.text().replace('\u00a0', ' ').replaceAll("\\s+", " ").trim();
    }

    private static String extractPublishTime(String htmlText, Document soup) {
        String raw = "";
        Matcher m = Pattern.compile("var\\s+ct\\s*=\\s*\"(\\d{9,12})\"").matcher(htmlText);
        if (m.find()) {
            raw = m.group(1);
        }
        if (raw.isEmpty()) {
            Element tag = soup.getElementById("publish_time");
            if (tag != null) {
                String t = cleanInline(tag);
                if (!t.isEmpty() && !t.matches("\\d+")) {
                    return t;
                }
            }
        }
        if (raw.isEmpty()) {
            String mt = meta(soup, "property", "article:published_time");
            if (!mt.isEmpty()) {
                raw = mt;
            }
        }
        try {
            long ts = Long.parseLong(raw);
            Date date = new Date(ts * 1000L);
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("GMT+8"));
            String out = f.format(date);
            if (out.endsWith(" 00:00")) {
                return out.substring(0, 10);
            }
            return out;
        } catch (Exception e) {
            return raw;
        }
    }

    public static Result parseArticle(String htmlText, String sourceUrl) throws ConvertError {
        Document soup = Jsoup.parse(htmlText);
        Element content = soup.getElementById("js_content");
        if (content == null) {
            String pageText = soup.text();
            String[][] markers = {
                    {"已被发布者删除", "该文章已被发布者删除"},
                    {"内容因违规无法查看", "该文章因违规无法查看"},
                    {"该公众号已迁移", "该公众号已迁移，文章不可访问"},
                    {"环境异常", "微信提示环境异常，请在微信客户端打开链接后重试"},
                    {"访问过于频繁", "访问过于频繁，请稍后再试"},
                    {"参数错误", "链接参数错误，请确认链接完整"}
            };
            for (String[] mk : markers) {
                if (pageText.contains(mk[0])) {
                    throw new ConvertError(mk[1]);
                }
            }
            throw new ConvertError("未找到文章正文，请确认这是微信公众号文章链接且文章可正常访问");
        }

        String title = "";
        Element titleTag = soup.getElementById("activity-name");
        if (titleTag != null) {
            title = cleanInline(titleTag);
        }
        if (title.isEmpty()) {
            title = meta(soup, "property", "og:title");
        }
        if (title.isEmpty()) {
            title = meta(soup, "name", "twitter:title");
        }
        if (title.isEmpty()) {
            Element t = soup.selectFirst("title");
            if (t != null) {
                title = cleanInline(t);
            }
        }
        title = title.trim();
        if (title.isEmpty()) {
            title = "未命名文章";
        }

        String account = "";
        Element accountTag = soup.getElementById("js_name");
        if (accountTag != null) {
            account = cleanInline(accountTag);
        }
        if (account.isEmpty()) {
            account = meta(soup, "property", "og:article:author");
        }

        String author = "";
        String[] authorIds = {"js_author_name_text", "js_author_name"};
        for (String id : authorIds) {
            Element tag = soup.getElementById(id);
            if (tag != null && !cleanInline(tag).isEmpty()) {
                author = cleanInline(tag);
                break;
            }
        }
        if (author.isEmpty()) {
            Element metaText = soup.selectFirst(".rich_media_meta_text");
            if (metaText != null && !cleanInline(metaText).isEmpty()) {
                author = cleanInline(metaText);
            }
        }
        if (author.isEmpty()) {
            author = meta(soup, "name", "author");
        }
        if (!author.isEmpty() && author.equals(account)) {
            author = "";
        }

        String publishTime = extractPublishTime(htmlText, soup);
        int hash = sourceUrl.indexOf('#');
        if (hash >= 0) {
            sourceUrl = sourceUrl.substring(0, hash);
        }

        pruneNoise(content);
        List<String> blocks = convertContent(content);

        StringBuilder body = new StringBuilder();
        for (String b : blocks) {
            if (b.trim().isEmpty()) {
                continue;
            }
            if (body.length() > 0) {
                body.append("\n\n");
            }
            body.append(b);
        }
        String bodyStr = body.toString().trim();
        if (bodyStr.isEmpty()) {
            throw new ConvertError("文章正文为空，无法转换");
        }

        StringBuilder md = new StringBuilder();
        md.append("# ").append(title).append("\n\n");
        if (!account.isEmpty()) {
            md.append("> **来源**：微信公众号「").append(account).append("」  \n");
        }
        if (!author.isEmpty()) {
            md.append("> **作者**：").append(author).append("  \n");
        }
        if (!publishTime.isEmpty()) {
            md.append("> **发布时间**：").append(publishTime).append("  \n");
        }
        md.append("> **原文链接**：").append(sourceUrl).append("\n\n---\n\n");
        md.append(bodyStr).append("\n");

        Result r = new Result();
        r.title = title;
        r.account = account;
        r.author = author;
        r.publishTime = publishTime;
        r.sourceUrl = sourceUrl;
        r.markdown = md.toString();

        recomputeStats(r);
        return r;
    }

    /** 重新计算统计信息（图片链接被替换后调用）。 */
    public static void recomputeStats(Result r) {
        r.chars = r.markdown.length();
        r.lines = countChar(r.markdown, '\n') + 1;
        r.headings = countMatches(Pattern.compile("^#{1,6}\\s", Pattern.MULTILINE), r.markdown);
        r.codeBlocks = countOccurrences(r.markdown, "```") / 2;
        r.tables = countMatches(Pattern.compile("^\\|\\s*---", Pattern.MULTILINE), r.markdown);
        r.images = countMatches(Pattern.compile("!\\[[^\\]]*\\]\\([^)]+\\)"), r.markdown);
    }

    private static int countChar(String s, char c) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == c) {
                n++;
            }
        }
        return n;
    }

    private static int countMatches(Pattern p, String s) {
        Matcher m = p.matcher(s);
        int n = 0;
        while (m.find()) {
            n++;
        }
        return n;
    }

    private static int countOccurrences(String s, String sub) {
        int n = 0;
        int idx = 0;
        while ((idx = s.indexOf(sub, idx)) >= 0) {
            n++;
            idx += sub.length();
        }
        return n;
    }

    // ------------------------------------------------------------------
    // 去除页面噪声
    // ------------------------------------------------------------------

    private static void pruneNoise(Element content) {
        for (Element e : content.select("script, style, noscript")) {
            e.remove();
        }
        boolean changed = true;
        int guard = 0;
        while (changed && guard++ < 300) {
            changed = false;
            List<Element> candidates = new ArrayList<>(content.select("section, div, p"));
            for (Element el : candidates) {
                if (el.parent() == null) {
                    continue;
                }
                String compact = el.text().replaceAll("\\s+", "");
                if (compact.isEmpty() || compact.length() > 2500) {
                    continue;
                }
                String plain = el.text().trim();
                for (String p : NOISE_PREFIXES) {
                    if (plain.startsWith(p)) {
                        el.remove();
                        changed = true;
                        break;
                    }
                }
                if (changed) {
                    break;
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 行内元素
    // ------------------------------------------------------------------

    private static boolean isHttp(String s) {
        return s != null && (s.startsWith("http://") || s.startsWith("https://"));
    }

    private static boolean isTrackingImg(String src, Element tag) {
        if (src.contains("pic_blank") || src.endsWith(".svg")) {
            return true;
        }
        if (tag != null) {
            String w = tag.attr("data-w");
            if (!w.isEmpty() && w.matches("\\d+") && Integer.parseInt(w) <= 2) {
                return true;
            }
        }
        return false;
    }

    private static String inline(Element node, boolean cell) {
        StringBuilder out = new StringBuilder();
        for (Node n : node.childNodes()) {
            if (n instanceof TextNode) {
                String s = ((TextNode) n).getWholeText().replace('\u00a0', ' ');
                s = s.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ');
                out.append(s);
                continue;
            }
            if (!(n instanceof Element)) {
                continue;
            }
            Element ch = (Element) n;
            String name = ch.tagName();

            if (name.equals("br")) {
                out.append(cell ? " " : "\n");
            } else if (name.equals("strong") || name.equals("b")) {
                String raw = inline(ch, cell);
                String core = raw.trim().replace("**", "");
                if (!core.isEmpty()) {
                    int ls = raw.length() - raw.replaceFirst("^\\s+", "").length();
                    String lead = raw.substring(0, ls);
                    String trail = raw.substring(raw.replaceFirst("\\s+$", "").length());
                    out.append(lead).append("**").append(core).append("**").append(trail);
                }
            } else if (name.equals("em") || name.equals("i")) {
                String raw = inline(ch, cell);
                String core = raw.trim();
                if (!core.isEmpty()) {
                    int ls = raw.length() - raw.replaceFirst("^\\s+", "").length();
                    String lead = raw.substring(0, ls);
                    String trail = raw.substring(raw.replaceFirst("\\s+$", "").length());
                    out.append(lead).append("*").append(core).append("*").append(trail);
                }
            } else if (name.equals("code")) {
                String t = inline(ch, true).replaceAll("\\s+", " ").trim();
                if (!t.isEmpty()) {
                    if (t.contains("`")) {
                        out.append("`` ").append(t).append(" ``");
                    } else {
                        out.append("`").append(t).append("`");
                    }
                }
            } else if (name.equals("a")) {
                String txt = inline(ch, cell).trim();
                String href = ch.attr("href").trim();
                if (isHttp(href) && !txt.isEmpty()) {
                    out.append("[").append(txt).append("](").append(href).append(")");
                } else {
                    out.append(txt);
                }
            } else if (name.equals("img")) {
                String src = ch.attr("data-src");
                if (src.isEmpty()) {
                    src = ch.attr("src");
                }
                if (isHttp(src) && !isTrackingImg(src, ch)) {
                    String alt = ch.attr("alt").replace("]", "").trim();
                    out.append("![").append(alt).append("](").append(src).append(")");
                }
            } else if (name.startsWith("mp-")) {
                // 小程序卡片等，跳过
            } else {
                out.append(inline(ch, cell));
            }
        }
        return out.toString();
    }

    // ------------------------------------------------------------------
    // 块级内容
    // ------------------------------------------------------------------

    private static String cleanPara(String text) {
        text = text.replace("\r", "");
        text = text.replaceAll("[ \\t]+", " ");
        String[] rawLines = text.split("\n", -1);
        String[] lines = new String[rawLines.length];
        for (int i = 0; i < rawLines.length; i++) {
            lines[i] = rawLines[i].trim();
        }
        int a = 0;
        int b = lines.length;
        while (a < b && lines[a].isEmpty()) {
            a++;
        }
        while (b > a && lines[b - 1].isEmpty()) {
            b--;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = a; i < b; i++) {
            if (i > a) {
                sb.append('\n');
            }
            sb.append(lines[i]);
        }
        return sb.toString().trim();
    }

    private static boolean isHeading(String name) {
        return name.length() == 2 && name.charAt(0) == 'h' && name.charAt(1) >= '1' && name.charAt(1) <= '6';
    }

    private static int[] headingMap(Element content) {
        List<Integer> levels = new ArrayList<>();
        for (Element h : content.select("h1, h2, h3, h4, h5, h6")) {
            if (!h.text().trim().isEmpty()) {
                levels.add(h.tagName().charAt(1) - '0');
            }
        }
        int[] map = new int[7];
        if (levels.isEmpty()) {
            for (int i = 1; i <= 6; i++) {
                map[i] = Math.min(i + 1, 6);
            }
            return map;
        }
        if (levels.contains(2)) {
            for (int i = 1; i <= 6; i++) {
                map[i] = i <= 2 ? 2 : i;
            }
            return map;
        }
        boolean has1 = levels.contains(1);
        boolean has3plus = false;
        for (int l : levels) {
            if (l >= 3) {
                has3plus = true;
            }
        }
        if (has1 && has3plus) {
            map[1] = 0;
            for (int i = 2; i <= 6; i++) {
                map[i] = i;
            }
            return map;
        }
        int base = 99;
        for (int l : levels) {
            base = Math.min(base, l);
        }
        for (int i = 1; i <= 6; i++) {
            map[i] = Math.min(2 + Math.max(0, i - base), 6);
        }
        return map;
    }

    private static boolean hasBlockDescendant(Element el) {
        for (Element ch : el.children()) {
            String n = ch.tagName();
            if (n.equals("p") || n.equals("pre") || n.equals("table") || n.equals("ul") || n.equals("ol")
                    || n.equals("blockquote") || n.equals("hr") || n.equals("img") || n.equals("section")
                    || isHeading(n)) {
                return true;
            }
            if (hasBlockDescendant(ch)) {
                return true;
            }
        }
        return false;
    }

    private static void flush(StringBuilder buf, List<String> blocks) {
        if (buf.length() == 0) {
            return;
        }
        String t = cleanPara(buf.toString());
        buf.setLength(0);
        if (!t.isEmpty()) {
            blocks.add(t);
        }
    }

    private static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(s);
        }
        return sb.toString();
    }

    private static String join(List<String> items, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(sep);
            }
            sb.append(items.get(i));
        }
        return sb.toString();
    }

    public static List<String> convertContent(Element content) {
        List<String> blocks = new ArrayList<>();
        int[] hmap = headingMap(content);
        walk(content, blocks, hmap);
        List<String> cleaned = new ArrayList<>();
        for (String b : blocks) {
            if (b.equals("---") && !cleaned.isEmpty() && cleaned.get(cleaned.size() - 1).equals("---")) {
                continue;
            }
            cleaned.add(b);
        }
        return promoteSectionTitles(cleaned);
    }

    private static void walk(Element el, List<String> blocks, int[] hmap) {
        StringBuilder buf = new StringBuilder();
        for (Node node : el.childNodes()) {
            if (node instanceof TextNode) {
                buf.append(((TextNode) node).getWholeText().replace('\u00a0', ' '));
                continue;
            }
            if (!(node instanceof Element)) {
                continue;
            }
            Element ch = (Element) node;
            String name = ch.tagName();

            if (name.equals("p")) {
                flush(buf, blocks);
                String t = cleanPara(inline(ch, false));
                if (!t.isEmpty()) {
                    blocks.add(t);
                }
            } else if (isHeading(name)) {
                flush(buf, blocks);
                String t = cleanPara(inline(ch, false));
                if (!t.isEmpty()) {
                    int level = hmap[name.charAt(1) - '0'];
                    if (level <= 0) {
                        blocks.add(t.contains("**") ? t : "**" + t + "**");
                    } else {
                        blocks.add(repeat("#", level) + " " + t);
                    }
                }
            } else if (name.equals("pre")) {
                flush(buf, blocks);
                String code = renderPre(ch);
                if (!code.isEmpty()) {
                    blocks.add(code);
                }
            } else if (name.equals("blockquote")) {
                flush(buf, blocks);
                List<String> innerBlocks = convertContent(ch);
                String inner = join(innerBlocks, "\n\n");
                if (!inner.trim().isEmpty()) {
                    StringBuilder q = new StringBuilder();
                    String[] lines = inner.split("\n", -1);
                    for (int i = 0; i < lines.length; i++) {
                        if (i > 0) {
                            q.append('\n');
                        }
                        q.append(lines[i].isEmpty() ? ">" : "> " + lines[i]);
                    }
                    blocks.add(q.toString());
                }
            } else if (name.equals("hr")) {
                flush(buf, blocks);
                blocks.add("---");
            } else if (name.equals("ul") || name.equals("ol")) {
                flush(buf, blocks);
                List<String> items = renderList(ch, 0);
                if (!items.isEmpty()) {
                    blocks.add(join(items, "\n"));
                }
            } else if (name.equals("table")) {
                flush(buf, blocks);
                String t = renderTable(ch);
                if (!t.isEmpty()) {
                    blocks.add(t);
                }
            } else if (name.equals("img")) {
                flush(buf, blocks);
                String src = ch.attr("data-src");
                if (src.isEmpty()) {
                    src = ch.attr("src");
                }
                if (isHttp(src) && !isTrackingImg(src, ch)) {
                    blocks.add("![" + ch.attr("alt").trim() + "](" + src + ")");
                }
            } else if (name.startsWith("mp-")) {
                // 跳过
            } else if (name.equals("section") || name.equals("div") || name.equals("figure")
                    || name.equals("article") || name.equals("main") || name.equals("span")) {
                if (hasBlockDescendant(ch)) {
                    flush(buf, blocks);
                    walk(ch, blocks, hmap);
                } else {
                    buf.append(inline(ch, false));
                }
            } else {
                buf.append(inline(ch, false));
            }
        }
        flush(buf, blocks);
    }

    private static List<String> promoteSectionTitles(List<String> blocks) {
        Pattern p = Pattern.compile("^\\d{1,2}\\.\\s+\\S");
        List<String> out = new ArrayList<>();
        for (String block : blocks) {
            if (!block.contains("\n") && block.length() >= 3 && block.length() <= 55
                    && p.matcher(block).find()
                    && !(block.endsWith("。") || block.endsWith("；") || block.endsWith("，")
                    || block.endsWith("：") || block.endsWith(";") || block.endsWith(".")
                    || block.endsWith(","))) {
                block = "## " + block;
            }
            out.add(block);
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 列表 / 表格
    // ------------------------------------------------------------------

    private static List<String> renderList(Element el, int depth) {
        boolean ordered = el.tagName().equals("ol");
        List<String> out = new ArrayList<>();
        int idx = 1;
        for (Element li : el.children()) {
            if (!li.tagName().equals("li")) {
                continue;
            }
            StringBuilder parts = new StringBuilder();
            List<Element> nested = new ArrayList<>();
            for (Node child : li.childNodes()) {
                if (child instanceof Element) {
                    Element ce = (Element) child;
                    if (ce.tagName().equals("ul") || ce.tagName().equals("ol")) {
                        nested.add(ce);
                    } else {
                        parts.append(inline(ce, false));
                    }
                } else if (child instanceof TextNode) {
                    parts.append(((TextNode) child).getWholeText().replace('\u00a0', ' '));
                }
            }
            String text = cleanPara(parts.toString()).replaceAll("\\s+", " ").trim();
            String indent = repeat("  ", depth);
            String marker = ordered ? (idx + ". ") : "- ";
            if (!text.isEmpty()) {
                out.add(indent + marker + text);
            }
            for (Element sub : nested) {
                out.addAll(renderList(sub, depth + 1));
            }
            idx++;
        }
        return out;
    }

    private static String cellText(Element td) {
        String text = cleanPara(inline(td, true)).replace("\n", " ");
        text = text.replaceAll("\\s+", " ").trim();
        return text.replace("|", "\\|");
    }

    private static String renderTable(Element table) {
        List<List<String>> rows = new ArrayList<>();
        for (Element tr : table.select("tr")) {
            List<String> cells = new ArrayList<>();
            for (Element c : tr.children()) {
                if (c.tagName().equals("th") || c.tagName().equals("td")) {
                    cells.add(cellText(c));
                }
            }
            if (!cells.isEmpty()) {
                rows.add(cells);
            }
        }
        if (rows.isEmpty()) {
            return "";
        }
        int width = 0;
        for (List<String> r : rows) {
            width = Math.max(width, r.size());
        }
        StringBuilder sb = new StringBuilder();
        sb.append("| ");
        for (int i = 0; i < width; i++) {
            if (i > 0) {
                sb.append(" | ");
            }
            List<String> r0 = rows.get(0);
            sb.append(i < r0.size() ? r0.get(i) : "");
        }
        sb.append(" |\n|");
        for (int i = 0; i < width; i++) {
            sb.append("---|");
        }
        for (int ri = 1; ri < rows.size(); ri++) {
            List<String> r = rows.get(ri);
            sb.append("\n| ");
            for (int i = 0; i < width; i++) {
                if (i > 0) {
                    sb.append(" | ");
                }
                sb.append(i < r.size() ? r.get(i) : "");
            }
            sb.append(" |");
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 代码块
    // ------------------------------------------------------------------

    private static boolean isWordChar(char a) {
        return (a >= 'A' && a <= 'Z') || (a >= 'a' && a <= 'z') || (a >= '0' && a <= '9') || a == '_' || a == '$';
    }

    private static String joinCodeSegments(String prev, String seg) {
        if (prev.isEmpty() || seg.isEmpty()) {
            return prev + seg;
        }
        char a = prev.charAt(prev.length() - 1);
        char b = seg.charAt(0);
        if (Character.isWhitespace(a) || Character.isWhitespace(b)) {
            return prev + seg;
        }
        boolean need = false;
        if (isWordChar(a) && isWordChar(b)) {
            need = true;
        } else if (isWordChar(a) && (b == '*' || b == '&')) {
            need = true;
        } else if ((a == ')' || a == ']') && isWordChar(b)) {
            need = true;
        } else if ((a == ';' || a == ',') && isWordChar(b)) {
            need = true;
        } else if (a == '}' && isWordChar(b)) {
            need = true;
        }
        return prev + (need ? " " : "") + seg;
    }

    private static String preText(Element pre) {
        Element codeEl = pre.selectFirst("code");
        Element root = codeEl != null ? codeEl : pre;
        String cur = "";
        List<String> lines = new ArrayList<>();
        for (Node n : root.childNodes()) {
            if (n instanceof TextNode) {
                cur = joinCodeSegments(cur, ((TextNode) n).getWholeText().replace('\u00a0', ' '));
                continue;
            }
            if (!(n instanceof Element)) {
                continue;
            }
            Element e = (Element) n;
            if (e.tagName().equals("br")) {
                lines.add(cur);
                cur = "";
                continue;
            }
            if (e.selectFirst("br") != null && e.text().trim().isEmpty()) {
                lines.add(cur);
                cur = "";
                continue;
            }
            String seg = e.wholeText().replace('\u00a0', ' ').replace("\n", " ");
            cur = joinCodeSegments(cur, seg);
        }
        if (!cur.trim().isEmpty()) {
            lines.add(cur);
        }
        int a = 0;
        int b = lines.size();
        while (a < b && lines.get(a).trim().isEmpty()) {
            a++;
        }
        while (b > a && lines.get(b - 1).trim().isEmpty()) {
            b--;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = a; i < b; i++) {
            if (i > a) {
                sb.append('\n');
            }
            sb.append(lines.get(i).replaceFirst("\\s+$", ""));
        }
        return sb.toString();
    }

    private static String detectLang(String code) {
        if (code.contains("Java.perform") || code.contains("Java.use(")) {
            return "javascript";
        }
        if (Pattern.compile("^\\s*(POST|GET|PUT|DELETE)\\s+\\S+", Pattern.MULTILINE).matcher(code).find()
                || (code.contains("Content-Type:") && code.contains("\n"))) {
            return "http";
        }
        if (code.contains("import hashlib")
                || Pattern.compile("^\\s*def\\s+\\w+\\s*\\(", Pattern.MULTILINE).matcher(code).find()) {
            return "python";
        }
        if (code.contains("#include")) {
            return (code.contains("std::") || code.contains("using namespace std")) ? "cpp" : "c";
        }
        if (Pattern.compile("\\bfun\\s+\\w+\\s*\\(").matcher(code).find()
                && Pattern.compile("\\b(val|var)\\s+\\w+").matcher(code).find()) {
            return "kotlin";
        }
        if (Pattern.compile("\\bpublic\\s+(class|static|native|interface|enum)\\b").matcher(code).find()
                || Pattern.compile("\\bprivate\\s+\\w+\\s+\\w+\\s*[;=(]").matcher(code).find()) {
            return "java";
        }
        if (Pattern.compile("^\\s*(stp|ldp|ldr|str|mov|bl|blx|bx|ret|sub|add|cmp|b\\.\\w+)\\s+", Pattern.MULTILINE).matcher(code).find()
                || code.replaceFirst("^\\s+", "").startsWith(";")) {
            return "armasm";
        }
        if (Pattern.compile("^\\s*(smali|\\.method|\\.class|invoke-\\w+)", Pattern.MULTILINE).matcher(code).find()) {
            return "smali";
        }
        if (Pattern.compile("^\\s*(\\$|adb\\s|frida\\s|frida-ps|python3?\\s)", Pattern.MULTILINE).matcher(code).find()) {
            return "bash";
        }
        String stripped = code.trim();
        if (stripped.startsWith("{") && stripped.endsWith("}") && stripped.contains("\"")
                && stripped.contains(":") && stripped.contains("\":") ) {
            return "json";
        }
        if (stripped.startsWith("<") && Pattern.compile("</?[a-zA-Z]").matcher(stripped).find()) {
            return "xml";
        }
        return "";
    }

    private static String renderPre(Element pre) {
        String code = preText(pre);
        if (code.trim().isEmpty()) {
            return "";
        }
        return "```" + detectLang(code) + "\n" + code + "\n```";
    }

    // ------------------------------------------------------------------
    // 文件名
    // ------------------------------------------------------------------

    public static String safeFilename(String title) {
        String name = title == null ? "" : title;
        name = name.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]+", " ");
        name = name.replaceAll("\\s+", " ").trim();
        // 去掉首尾的点与空格
        int a = 0;
        int b = name.length();
        while (a < b && (name.charAt(a) == '.' || name.charAt(a) == ' ')) {
            a++;
        }
        while (b > a && (name.charAt(b - 1) == '.' || name.charAt(b - 1) == ' ')) {
            b--;
        }
        name = name.substring(a, b);
        if (name.length() > 80) {
            name = name.substring(0, 80).trim();
        }
        return name.isEmpty() ? "wechat-article" : name;
    }
}
