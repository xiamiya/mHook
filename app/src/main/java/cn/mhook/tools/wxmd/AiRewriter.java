package cn.mhook.tools.wxmd;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * AI 文章改写：使用 OpenAI 兼容协议（/models、/chat/completions），
 * 纯 Java（HttpURLConnection + org.json），没有 Android 依赖，可在 JVM 上单测。
 */
public final class AiRewriter {

    private AiRewriter() {}

    private static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;

    public static class AiError extends Exception {
        public AiError(String message) {
            super(message);
        }
    }

    /**
     * 改写风格：{key, 显示名, 文件名短名, 提示词}。
     * 最后一项 custom 的提示词由用户自定义填写。
     */
    public static final String[][] STYLES = {
            {"polish", "顺畅润色", "润色",
                    "保持原文原意和信息量，优化语句通顺度、用词准确性与段落衔接，删除冗余重复，让行文更自然流畅；标题可做细微润色。"},
            {"tech", "科技媒体风格", "科技媒体",
                    "写成专业科技媒体/技术社区风格：开篇用一个有力的钩子或问题切入，逻辑清晰、观点鲜明，适当使用小标题分层，用词准确克制、不堆砌形容词，适合发布在公众号和技术网站。"},
            {"easy", "通俗易懂", "通俗",
                    "改写成面向普通读者的通俗版本：口语化、多用短句，用生活化的比喻解释专业概念和技术细节，降低阅读门槛，同时保证事实准确。"},
            {"deep", "深度长文", "深度长文",
                    "在原文事实基础上扩写为深度长文：补充背景、原因分析、影响判断与概括性案例，完善论证链条，段落更充实、层次更分明；不得编造具体数据、出处或人物言论。"},
            {"brief", "精简摘要", "精简",
                    "提炼原文核心观点与关键信息，将篇幅压缩到原文的一半左右；保留主要事实、关键步骤与结论，用清晰的小标题或要点列表组织。"},
            {"viral", "爆款文案", "爆款",
                    "改写成公众号/小红书爆款文案风格：标题抓眼球，短段落、金句频出，适度使用 emoji 和要点列表，结尾加入互动提问或行动号召；不夸大、不虚假宣传、不改变事实。"},
            {"custom", "自定义风格", "自定义", ""}
    };

    public static int styleIndex(String key) {
        if (key != null) {
            for (int i = 0; i < STYLES.length; i++) {
                if (STYLES[i][0].equals(key)) {
                    return i;
                }
            }
        }
        return 1; // 默认科技媒体风格
    }

    public static String styleLabel(String key) {
        return STYLES[styleIndex(key)][1];
    }

    public static String styleShort(String key) {
        return STYLES[styleIndex(key)][2];
    }

    public static String stylePrompt(String key, String customStyle) {
        int idx = styleIndex(key);
        if ("custom".equals(STYLES[idx][0])) {
            String c = customStyle == null ? "" : customStyle.trim();
            return c.isEmpty() ? "在保持原意的前提下优化表达，使文章更适合公开发布。" : c;
        }
        return STYLES[idx][3];
    }

    // ------------------------------------------------------------------
    // 地址规范化
    // ------------------------------------------------------------------

    public static String normalizeBaseUrl(String raw) throws AiError {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) {
            throw new AiError("请填写接口地址（Base URL）");
        }
        if (!s.contains("://")) {
            s = "https://" + s;
        }
        String lower = s.toLowerCase(Locale.US);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            throw new AiError("接口地址需以 http:// 或 https:// 开头");
        }
        try {
            URL u = new URL(s);
            String host = u.getHost();
            if (host == null || host.isEmpty()) {
                throw new AiError("接口地址格式不正确");
            }
        } catch (MalformedURLException e) {
            throw new AiError("接口地址格式不正确，示例：https://api.openai.com/v1");
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        String l = s.toLowerCase(Locale.US);
        if (l.endsWith("/chat/completions")) {
            s = s.substring(0, s.length() - "/chat/completions".length());
        } else if (l.endsWith("/models")) {
            s = s.substring(0, s.length() - "/models".length());
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        // 只填了域名（或域名根路径）时自动补上 /v1
        try {
            URL u = new URL(s);
            String path = u.getPath();
            if (path == null || path.isEmpty() || "/".equals(path)) {
                s = s + "/v1";
            }
        } catch (MalformedURLException ignored) {
        }
        return s;
    }

    // ------------------------------------------------------------------
    // 获取模型列表：GET {base}/models
    // ------------------------------------------------------------------

    public static List<String> fetchModels(String baseUrl, String apiKey) throws AiError {
        String base = normalizeBaseUrl(baseUrl);
        HttpURLConnection c = null;
        try {
            URL u = new URL(base + "/models");
            c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setUseCaches(false);
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("User-Agent", "WeChatToMD-Android/1.2");
            String key = apiKey == null ? "" : apiKey.trim();
            if (!key.isEmpty()) {
                c.setRequestProperty("Authorization", "Bearer " + key);
            }
            int code = c.getResponseCode();
            String body = readAll(code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream());
            if (code < 200 || code >= 300) {
                throw new AiError(httpError("获取模型列表", code, body));
            }
            JSONObject obj = new JSONObject(body);
            JSONArray data = obj.optJSONArray("data");
            if (data == null) {
                data = obj.optJSONArray("models");
            }
            LinkedHashSet<String> ids = new LinkedHashSet<>();
            if (data != null) {
                for (int i = 0; i < data.length(); i++) {
                    JSONObject item = data.optJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    String id = item.optString("id", "");
                    if (id.isEmpty()) {
                        id = item.optString("name", "");
                    }
                    if (!id.trim().isEmpty()) {
                        ids.add(id.trim());
                    }
                }
            }
            if (ids.isEmpty()) {
                throw new AiError("接口没有返回可用模型，请确认地址是否正确，也可以手动填写模型名");
            }
            List<String> list = new ArrayList<>(ids);
            Collections.sort(list, new Comparator<String>() {
                @Override
                public int compare(String a, String b) {
                    return a.compareToIgnoreCase(b);
                }
            });
            return list;
        } catch (AiError e) {
            throw e;
        } catch (SocketTimeoutException e) {
            throw new AiError("获取模型列表超时，请检查网络或接口地址");
        } catch (MalformedURLException e) {
            throw new AiError("接口地址格式不正确");
        } catch (IOException e) {
            throw new AiError("获取模型列表失败：" + netMsg(e));
        } catch (Exception e) {
            throw new AiError("解析模型列表失败：" + msg(e));
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    // ------------------------------------------------------------------
    // 改写文章：POST {base}/chat/completions
    // ------------------------------------------------------------------

    public static String rewrite(String baseUrl, String apiKey, String model, String styleKey,
                                 String customStyle, String markdown) throws AiError {
        String base = normalizeBaseUrl(baseUrl);
        String m = model == null ? "" : model.trim();
        if (m.isEmpty()) {
            throw new AiError("请先选择或填写模型");
        }
        String md = markdown == null ? "" : markdown.trim();
        if (md.isEmpty()) {
            throw new AiError("文章内容为空，无法改写");
        }

        String label = styleLabel(styleKey);
        String stylePrompt = stylePrompt(styleKey, customStyle);
        String sys = "你是一名资深中文编辑和内容改写专家，请按照用户指定的风格改写输入的文章。\n\n"
                + "必须遵守：\n"
                + "1. 只输出改写后的完整 Markdown 正文，不要添加任何解释、前言、后记，也不要把全文包在一个代码块里。\n"
                + "2. 保留原文的 Markdown 结构：标题层级（#、##、###）、列表、表格、引用、代码块、链接和图片语法；图片链接 ![...](...) 及其 URL 必须原样保留，不得修改、删除或新增。\n"
                + "3. 代码块中的代码保持原样，不要改动。\n"
                + "4. 不要虚构事实、数据、引用或人物观点；原文没有的信息不要编造。\n"
                + "5. 使用与原文相同的语言（默认简体中文），保留一个一级标题，可根据风格优化标题。\n\n"
                + "改写风格：" + label + "\n"
                + "风格要求：" + stylePrompt;

        String user = "请改写以下文章：\n\n" + md;

        HttpURLConnection c = null;
        try {
            JSONObject payload = new JSONObject();
            payload.put("model", m);
            payload.put("stream", false);
            JSONArray messages = new JSONArray();
            JSONObject sm = new JSONObject();
            sm.put("role", "system");
            sm.put("content", sys);
            JSONObject um = new JSONObject();
            um.put("role", "user");
            um.put("content", user);
            messages.put(sm);
            messages.put(um);
            payload.put("messages", messages);
            byte[] bodyBytes = payload.toString().getBytes(StandardCharsets.UTF_8);

            c = (HttpURLConnection) new URL(base + "/chat/completions").openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(20000);
            c.setReadTimeout(300000);
            c.setUseCaches(false);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("User-Agent", "WeChatToMD-Android/1.2");
            String key = apiKey == null ? "" : apiKey.trim();
            if (!key.isEmpty()) {
                c.setRequestProperty("Authorization", "Bearer " + key);
            }
            OutputStream os = c.getOutputStream();
            try {
                os.write(bodyBytes);
                os.flush();
            } finally {
                os.close();
            }

            int code = c.getResponseCode();
            String body = readAll(code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream());
            if (code < 200 || code >= 300) {
                throw new AiError(httpError("AI 改写", code, body));
            }
            JSONObject obj = new JSONObject(body);
            JSONArray choices = obj.optJSONArray("choices");
            if (choices == null || choices.length() == 0) {
                String detail = extractErrorMessage(body);
                throw new AiError("AI 返回内容为空" + (detail.isEmpty() ? "" : "：" + detail));
            }
            JSONObject choice = choices.optJSONObject(0);
            JSONObject msg = choice == null ? null : choice.optJSONObject("message");
            String content = msg == null ? "" : msg.optString("content", "");
            content = content == null ? "" : content.trim();
            content = stripOuterFence(content);
            if (content.isEmpty()) {
                throw new AiError("AI 返回内容为空，请更换模型或重试");
            }
            return content;
        } catch (AiError e) {
            throw e;
        } catch (SocketTimeoutException e) {
            throw new AiError("AI 接口响应超时（长文可能需要更久），请稍后重试");
        } catch (MalformedURLException e) {
            throw new AiError("接口地址格式不正确");
        } catch (IOException e) {
            throw new AiError("AI 接口请求失败：" + netMsg(e));
        } catch (Exception e) {
            throw new AiError("解析 AI 返回失败：" + msg(e));
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    // ------------------------------------------------------------------
    // 内部工具
    // ------------------------------------------------------------------

    private static String httpError(String action, int code, String body) {
        String detail = extractErrorMessage(body);
        String text;
        if (code == 401 || code == 403) {
            text = "API Key 无效或无权限（HTTP " + code + "）";
        } else if (code == 404) {
            text = "接口地址或模型不存在（HTTP 404）";
        } else if (code == 429) {
            text = "请求过于频繁，或账户余额/额度不足（HTTP 429）";
        } else if (code == 400) {
            text = "请求参数有误（HTTP 400）";
        } else if (code >= 500) {
            text = "AI 服务暂时不可用（HTTP " + code + "）";
        } else {
            text = action + "失败（HTTP " + code + "）";
        }
        if (!detail.isEmpty()) {
            text += "：" + detail;
        }
        return text;
    }

    private static String extractErrorMessage(String body) {
        if (body == null) {
            return "";
        }
        String s = body.trim();
        if (s.isEmpty()) {
            return "";
        }
        try {
            JSONObject o = new JSONObject(s);
            JSONObject err = o.optJSONObject("error");
            String msg = null;
            if (err != null) {
                msg = err.optString("message", "");
                if (msg.isEmpty()) {
                    msg = err.optString("msg", "");
                }
            }
            if (msg == null || msg.isEmpty()) {
                msg = o.optString("message", "");
            }
            if (msg == null || msg.isEmpty()) {
                msg = o.optString("msg", "");
            }
            if (msg == null || msg.isEmpty()) {
                msg = o.optString("detail", "");
            }
            if (msg != null && !msg.trim().isEmpty()) {
                return truncate(msg.trim(), 200);
            }
        } catch (Exception ignored) {
        }
        String plain = s.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
        return truncate(plain, 160);
    }

    private static String stripOuterFence(String s) {
        String t = s == null ? "" : s.trim();
        if (!t.startsWith("```")) {
            return t;
        }
        int firstNl = t.indexOf('\n');
        if (firstNl < 0) {
            return t;
        }
        String head = t.substring(0, firstNl).trim();
        if (!head.matches("`{3,}[A-Za-z0-9_+.-]*")) {
            return t;
        }
        if (!t.endsWith("```")) {
            return t;
        }
        return t.substring(firstNl + 1, t.length() - 3).trim();
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        try {
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_RESPONSE_BYTES) {
                    break;
                }
                bos.write(buf, 0, n);
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    private static String netMsg(IOException e) {
        String m = e.getMessage();
        return (m == null || m.trim().isEmpty()) ? e.getClass().getSimpleName() : m.trim();
    }

    private static String msg(Exception e) {
        String m = e.getMessage();
        return (m == null || m.trim().isEmpty()) ? e.getClass().getSimpleName() : m.trim();
    }
}
