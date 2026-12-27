package cn.mhook.rpgmv;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * RPG Maker MV/MZ 游戏识别器（纯 Java，无第三方依赖）。
 *
 * <p><b>识别依据全部来自真实样本验证</b>（《吞食天地・问鼎三国》，TN 平台封装、数据加密）：
 * <ol>
 *   <li><b>引擎判定首选 {@code package.json}</b>：内含 {@code "name":"rmmz-game"} → MZ，
 *       {@code "rmmv-game"} → MV。这是最可靠信号（真实样本即靠它判定为 MZ）。</li>
 *   <li><b>核心脚本</b>：{@code rpg_core.js}/{@code rpg_managers.js} → MV；
 *       {@code rmmz_core.js}/{@code rmmz_managers.js} → MZ。</li>
 *   <li><b>HTML/内嵌 JS 的引擎全局</b>：{@code SceneManager}/{@code DataManager}/
 *       {@code $gameParty}/{@code Scene_Map} 等 —— 样本的 index.html 含 SceneManager、Scene_Map。</li>
 *   <li><b>注入点</b>：HTML 入口（样本为 {@code assets/offline_black/index.html}，内含 12 段内嵌 JS）。</li>
 * </ol>
 *
 * <p><b>重要</b>：封装版游戏不满足"标准结构"——没有 {@code rpg_core.js}、没有明文
 * {@code System.json}（数据被加密+哈希改名）。因此判定<b>不能依赖</b>标准文件是否存在，
 * 必须以上述多信号综合判断，否则会漏检。
 */
public final class RpgmvDetector {

    private RpgmvDetector() {
    }

    public static final int ENGINE_UNKNOWN = 0;
    public static final int ENGINE_MV = 1;
    public static final int ENGINE_MZ = 2;

    /** 结果：一次 APK 识别后的全部结论。 */
    public static class Result {
        public boolean isRpgmv;
        public int engine = ENGINE_UNKNOWN;
        public String engineName = "未知";
        /** 引擎判定的依据（人可读），如 "package.json: rmmz-game"。 */
        public String engineBasis = "";

        public String htmlEntry;
        public String htmlDir;

        public final List<String> coreScripts = new ArrayList<>();
        public String dataDir;
        public String gameRoot;
        public String packageJsonEntry;

        /** 是否检测到 TN 平台封装（tnwdata）。 */
        public boolean tnWrapped;
        /** 数据是否加密/改名（封装版特征：有大量哈希名二进制，无明文 System.json）。 */
        public boolean dataEncrypted;
        /** 已存在本次注入的痕迹。 */
        public boolean alreadyInjected;

        /** HTML/内嵌 JS 中命中的 RPG Maker 全局（证据）。 */
        public final List<String> runtimeSignals = new ArrayList<>();

        public int totalEntries;
        public int htmlCount;
        public int jsCount;
        public int jsonCount;

        public final List<String> evidence = new ArrayList<>();

        public String summary() {
            StringBuilder sb = new StringBuilder();
            sb.append("引擎: ").append(engineName);
            if (!engineBasis.isEmpty()) sb.append("  (").append(engineBasis).append(")");
            sb.append("\n判定: ").append(isRpgmv ? "是 RPG Maker 游戏" : "非 RPG Maker 游戏");
            sb.append("\n入口: ").append(htmlEntry == null ? "(未找到)" : htmlEntry);
            if (!coreScripts.isEmpty()) sb.append("\n核心脚本: ").append(join(coreScripts, ", "));
            if (!runtimeSignals.isEmpty()) sb.append("\n运行时特征: ").append(join(runtimeSignals, ", "));
            if (gameRoot != null && !gameRoot.isEmpty())
                sb.append("\n游戏根目录: ").append(gameRoot);
            if (tnWrapped) sb.append("\n封装: TN 平台(tnwdata)");
            if (dataEncrypted) sb.append("\n数据: 加密/改名（封装版）");
            if (alreadyInjected) sb.append("\n注意: 已存在注入脚本");
            return sb.toString();
        }
    }

    private static String join(List<String> l, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < l.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(l.get(i));
        }
        return sb.toString();
    }

    /* ---------------------------------------------------------------- 主入口 */

    public static Result detect(File apk) {
        Result r = new Result();
        if (apk == null || !apk.isFile()) {
            r.evidence.add("文件不存在");
            return r;
        }
        try (ZipFile zip = new ZipFile(apk)) {
            scanEntries(zip, r);
            if (r.packageJsonEntry != null) inspectPackageJson(zip, r);
            if (r.htmlEntry != null) inspectHtml(zip, r);
            decide(r);
        } catch (Throwable t) {
            r.evidence.add("读取失败: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        return r;
    }

    /* ------------------------------------------------------------ 条目扫描 */

    private static void scanEntries(ZipFile zip, Result r) {
        String bestHtml = null;
        int bestScore = -1;
        String bestPkg = null;
        int bestPkgScore = -1;
        int dataLikeBlobs = 0;

        for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
            ZipEntry ze = e.nextElement();
            if (ze.isDirectory()) continue;
            String name = ze.getName();
            String lower = name.toLowerCase();
            r.totalEntries++;

            if (lower.endsWith(".html") || lower.endsWith(".htm")) {
                r.htmlCount++;
                int s = scoreHtml(name);
                if (s > bestScore) { bestScore = s; bestHtml = name; }
                continue;
            }
            if (lower.endsWith(".js")) {
                r.jsCount++;
                if (isCoreScript(lower)) {
                    r.coreScripts.add(name);
                    addOnce(r.evidence, "核心脚本: " + name);
                }
                continue;
            }
            if (lower.endsWith(".json")) {
                r.jsonCount++;
                if (lower.endsWith("package.json")) {
                    int s = scorePackageJson(name);
                    if (s > bestPkgScore) { bestPkgScore = s; bestPkg = name; }
                }
                if (lower.endsWith("/data/system.json") || lower.endsWith("/data/actors.json")) {
                    String dir = name.substring(0, name.lastIndexOf('/') + 1);
                    if (r.dataDir == null || dir.length() < r.dataDir.length()) r.dataDir = dir;
                }
                continue;
            }
            if (lower.contains("tnwdata")) {
                r.tnWrapped = true;
                if (r.gameRoot == null) {
                    int idx = lower.indexOf("tnwdata");
                    r.gameRoot = name.substring(0, idx + "tnwdata".length()) + "/";
                }
            }            // 无扩展名的哈希名二进制（封装版数据特征）
            String base = lower.substring(lower.lastIndexOf('/') + 1);
            if (base.matches("[0-9a-f]{16,80}") && ze.getSize() > 1024) {
                dataLikeBlobs++;
            }
        }

        r.htmlEntry = bestHtml;
        r.packageJsonEntry = bestPkg;
        if (bestHtml != null) {
            r.htmlDir = bestHtml.substring(0, bestHtml.lastIndexOf('/') + 1);
        }
        // 哈希名二进制大量存在 → 数据加密/改名（封装版）
        if (dataLikeBlobs >= 50 && r.dataDir == null) r.dataEncrypted = true;
        if (dataLikeBlobs > 0) {
            addOnce(r.evidence, "哈希名数据文件: " + dataLikeBlobs + " 个");
        }
    }

    private static int scoreHtml(String name) {
        String lower = name.toLowerCase();
        int score = 0;
        if (lower.contains("offline_black")) score += 100;
        if (lower.endsWith("/index.html")) score += 40;
        else if (lower.endsWith("/index.htm")) score += 35;
        if (lower.startsWith("assets/www/")) score += 30;
        if (lower.startsWith("www/")) score += 30;
        if (lower.equals("index.html")) score += 20;
        if (lower.contains("/www/")) score += 15;
        if (lower.contains("assets/")) score += 5;
        int depth = 0;
        for (int i = 0; i < lower.length(); i++) if (lower.charAt(i) == '/') depth++;
        score -= depth * 2;
        return score;
    }

    private static int scorePackageJson(String name) {
        String lower = name.toLowerCase();
        int score = 0;
        if (lower.contains("tnwdata")) score += 50;   // 样本位置
        if (lower.contains("www")) score += 30;       // MV/MZ 标准位置
        if (lower.equals("package.json")) score += 10;
        return score;
    }

    private static boolean isCoreScript(String lower) {
        String base = lower.substring(lower.lastIndexOf('/') + 1);
        return base.equals("rpg_core.js") || base.equals("rmmz_core.js")
                || base.equals("rpg_managers.js") || base.equals("rmmz_managers.js")
                || base.equals("rpg_objects.js") || base.equals("rmmz_objects.js");
    }

    private static void addOnce(List<String> l, String s) {
        if (!l.contains(s)) l.add(s);
    }

    /* --------------------------------------------------- package.json 判定 */

    private static final Pattern PKG_NAME =
            Pattern.compile("\"name\"\\s*:\\s*\"([^\"]{1,40})\"", Pattern.CASE_INSENSITIVE);

    /** 从 package.json 判引擎：rmmz-game → MZ，rmmv-game → MV。 */
    private static void inspectPackageJson(ZipFile zip, Result r) {
        String txt = readText(zip, r.packageJsonEntry, 256 * 1024);
        if (txt == null) return;
        addOnce(r.evidence, "package.json: " + r.packageJsonEntry);
        Matcher m = PKG_NAME.matcher(txt);
        while (m.find()) {
            String v = m.group(1).toLowerCase();
            addOnce(r.evidence, "package.json name = \"" + v + "\"");
            if (v.contains("rmmz")) {
                r.engine = ENGINE_MZ;
                r.engineBasis = "package.json: " + v;
                return;
            }
            if (v.contains("rmmv") || v.contains("rpgmv")) {
                r.engine = ENGINE_MV;
                r.engineBasis = "package.json: " + v;
                return;
            }
        }
        // 兜底：全文出现 rmmz / rmmv
        String low = txt.toLowerCase();
        if (low.contains("rmmz")) { r.engine = ENGINE_MZ; r.engineBasis = "package.json 含 rmmz"; }
        else if (low.contains("rmmv")) { r.engine = ENGINE_MV; r.engineBasis = "package.json 含 rmmv"; }
    }

    /* ------------------------------------------------------------ HTML 检查 */

    public static final String MARKER = "rpgmv-cheat-allinone.js";
    private static final Pattern SCRIPT_SRC =
            Pattern.compile("<script[^>]*\\ssrc\\s*=\\s*[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE);
    private static final Pattern TN_HOOK =
            Pattern.compile("mvzhookScript\\s*[:=]", Pattern.CASE_INSENSITIVE);

    /** HTML（含内嵌 JS）中出现的 RPG Maker 运行时全局。 */
    private static final String[] RUNTIME_GLOBALS = {
            "SceneManager", "DataManager", "Graphics", "$dataSystem", "$gameParty",
            "Scene_Boot", "Scene_Map", "Scene_Base", "Game_Interpreter", "BattleManager",
            "Window_Base", "Game_Actor", "Game_Party", "Game_Map", "StorageManager",
            "JsonEx", "PluginManager", "TouchInput", "AudioManager", "ImageManager"
    };
    private static final String[] RMMZ_HINTS = {"rmmz", "RPGMZ", "RPG Maker MZ"};
    private static final String[] RMMV_HINTS = {"rmmv", "rpg_core", "rpg_managers", "RPG Maker MV"};

    private static void inspectHtml(ZipFile zip, Result r) {
        String html = readText(zip, r.htmlEntry, 8 * 1024 * 1024);
        if (html == null) {
            addOnce(r.evidence, "HTML 读取失败");
            return;
        }
        if (html.contains(MARKER)) {
            r.alreadyInjected = true;
            addOnce(r.evidence, "已存在注入: " + MARKER);
        }
        if (TN_HOOK.matcher(html).find()) {
            r.tnWrapped = true;
            addOnce(r.evidence, "HTML 内嵌 mvzhookScript（TN 平台）");
        }

        // 运行时全局命中（强 RPG Maker 证据）
        for (String g : RUNTIME_GLOBALS) {
            if (html.contains(g)) addOnce(r.runtimeSignals, g);
        }

        // 引擎 hints（HTML 优先，弱于 package.json）
        if (r.engine == ENGINE_UNKNOWN) {
            for (String h : RMMZ_HINTS) {
                if (html.contains(h)) { r.engine = ENGINE_MZ; r.engineBasis = "HTML 含 " + h; break; }
            }
            if (r.engine == ENGINE_UNKNOWN) {
                for (String h : RMMV_HINTS) {
                    if (html.contains(h)) { r.engine = ENGINE_MV; r.engineBasis = "HTML 含 " + h; break; }
                }
            }
        }

        // script src：补全核心脚本/数据目录线索
        Matcher m = SCRIPT_SRC.matcher(html);
        String htmlDir = r.htmlDir == null ? "" : r.htmlDir;
        int found = 0;
        while (m.find() && found < 80) {
            found++;
            String resolved = resolveRelative(htmlDir, m.group(1));
            String lower = resolved.toLowerCase();
            if (isCoreScript(lower)) {
                addOnce(r.coreScripts, resolved);
                addOnce(r.evidence, "HTML 引用核心: " + m.group(1));
            }
            if (lower.contains("tnwdata")) {
                r.tnWrapped = true;
                int idx = lower.indexOf("tnwdata");
                if (r.gameRoot == null) r.gameRoot = resolved.substring(0, idx + "tnwdata".length()) + "/";
                if (r.dataDir == null) r.dataDir = r.gameRoot + "data/";
            }
        }
    }

    static String resolveRelative(String baseDir, String src) {
        if (src == null) return "";
        src = src.trim();
        if (src.startsWith("http://") || src.startsWith("https://") || src.startsWith("//")
                || src.startsWith("data:")) return src;
        int q = src.indexOf('?'); if (q >= 0) src = src.substring(0, q);
        int h = src.indexOf('#'); if (h >= 0) src = src.substring(0, h);

        String path = src.startsWith("/") ? src.substring(1) : baseDir + src;
        List<String> stack = new ArrayList<>();
        for (String p : path.split("/")) {
            if (p.isEmpty() || p.equals(".")) continue;
            if (p.equals("..")) { if (!stack.isEmpty()) stack.remove(stack.size() - 1); continue; }
            stack.add(p);
        }
        return join(stack, "/");
    }

    private static String readText(ZipFile zip, String name, int limit) {
        byte[] d = readEntry(zip, name, limit);
        return d == null ? null : new String(d, StandardCharsets.UTF_8);
    }

    private static byte[] readEntry(ZipFile zip, String name, int limit) {
        if (name == null) return null;
        ZipEntry ze = zip.getEntry(name);
        if (ze == null) return null;
        try (InputStream in = zip.getInputStream(ze)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(limit, 1 << 16));
            byte[] buf = new byte[32768];
            long total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > limit) {
                    int keep = (int) (n - (total - limit));
                    if (keep > 0) bos.write(buf, 0, keep);
                    break;
                }
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    /* ---------------------------------------------------------------- 判定 */

    private static void decide(Result r) {
        // 引擎：核心脚本可纠正 package.json 缺失的情况
        for (String s : r.coreScripts) {
            String b = s.toLowerCase();
            if (b.endsWith("rmmz_core.js") || b.endsWith("rmmz_managers.js")) {
                if (r.engine != ENGINE_MZ) { r.engine = ENGINE_MZ; r.engineBasis = "核心脚本 " + s; }
                break;
            }
            if (b.endsWith("rpg_core.js") || b.endsWith("rpg_managers.js")) {
                if (r.engine == ENGINE_UNKNOWN) { r.engine = ENGINE_MV; r.engineBasis = "核心脚本 " + s; }
            }
        }
        r.engineName = r.engine == ENGINE_MZ ? "RPG Maker MZ"
                : r.engine == ENGINE_MV ? "RPG Maker MV" : "未知";

        // 是否 RPG Maker 游戏：多信号综合（不依赖标准文件存在）
        boolean hasHtml = r.htmlEntry != null;
        int sig = r.runtimeSignals.size();
        boolean hasCore = !r.coreScripts.isEmpty();
        boolean hasPkg = r.packageJsonEntry != null && r.engine != ENGINE_UNKNOWN;
        boolean looksLikeGame = r.jsCount >= 2 || r.jsonCount >= 1;

        r.isRpgmv = hasHtml && (hasCore || hasPkg || sig >= 2 || (sig >= 1 && looksLikeGame)
                || (r.tnWrapped && r.jsCount > 0));

        if (!r.isRpgmv && hasHtml && sig > 0 && r.totalEntries > 50) {
            // 结构像 H5 游戏且含引擎全局：仍然放行（避免漏检极端封装）
            r.isRpgmv = true;
            addOnce(r.evidence, "按结构宽判定为 RPG Maker 类游戏（信号较少，请人工确认）");
        }

        addOnce(r.evidence, "共条目 " + r.totalEntries + "（html " + r.htmlCount
                + " / js " + r.jsCount + " / json " + r.jsonCount + "）");
        addOnce(r.evidence, "判定: " + (r.isRpgmv ? "是 RPG Maker 游戏" : "非 RPG Maker 游戏"));
        addOnce(r.evidence, "引擎: " + r.engineName
                + (r.engineBasis.isEmpty() ? "" : "（" + r.engineBasis + "）"));
    }

    /* ------------------------------------------------------ 注入点信息提供 */

    public static String injectionTarget(Result r) {
        if (r.htmlEntry == null) return "(未找到入口)";
        return r.htmlEntry + "\n  → 写入 " + MARKER + "（资源目录内）"
                + "\n  → 并把 mvzhookScript 指向它（TN 注入 iframe 的入口）";
    }
}
