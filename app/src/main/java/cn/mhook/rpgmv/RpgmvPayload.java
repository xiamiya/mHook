package cn.mhook.rpgmv;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import bin.mt.apksign.V2V3SchemeSigner;
import cn.mhook.npatch.DerSignatureKey;
import cn.mhook.npatch.ZipUtil;

/**
 * RPG Maker MV/MZ 一键注入引擎（纯 Java，免 root）。
 *
 * <p>流程：
 * <ol>
 *   <li>读取目标 APK 的 HTML 入口（{@link RpgmvDetector} 给出的 {@code htmlEntry}）</li>
 *   <li>重打包 ZIP：把 {@code rpgmv-cheat-allinone.js} 写进入口同目录，
 *       并在 HTML 的 {@code </body>} 前插入 {@code <script src="...">}</li>
 *   <li>剔除旧签名（META-INF），用 mHook 内置证书做 V2+V3 重签</li>
 * </ol>
 *
 * <p>幂等性：若 HTML 中已存在注入标记，则跳过插入（避免重复 script 标签），
 * 但仍会用最新 payload 覆盖旧文件 —— 便于"升级 payload 后重打包"。
 */
public final class RpgmvPayload {

    /** assets 下的目录名。 */
    public static final String ASSET_DIR = "rpgmv";
    /** 注入文件名（与 HTML 中的 script src 一致）。 */
    public static final String PAYLOAD_NAME = "rpgmv-cheat-allinone.js";
    /** HTML 中的注入标记（与 {@link RpgmvDetector#MARKER} 一致）。 */
    public static final String MARKER = RpgmvDetector.MARKER;

    private RpgmvPayload() {
    }

    /** 进度回调。 */
    public interface Progress {
        void log(String line);
    }

    private static void log(Progress p, String s) {
        if (p != null) {
            try {
                p.log(s);
            } catch (Throwable ignored) {
            }
        }
    }

    /* ------------------------------------------------------------ payload */

    /**
     * 释放内置 payload 到 filesDir，返回文件句柄。
     */
    public static File releasePayload(Context ctx) throws IOException {
        File dir = new File(ctx.getFilesDir(), ASSET_DIR);
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("无法创建目录: " + dir);
        }
        File out = new File(dir, PAYLOAD_NAME);
        try (InputStream in = ctx.getAssets().open(ASSET_DIR + "/" + PAYLOAD_NAME);
             OutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) os.write(buf, 0, n);
        }
        return out;
    }

    /* -------------------------------------------------------------- 注入 */

    /**
     * 执行注入：源 APK → 注入 payload → 重签 → 输出 APK。
     *
     * @param ctx     上下文
     * @param source  已复制到本地可读写位置的源 APK
     * @param out     输出 APK
     * @param det     识别结果（需含 htmlEntry）
     * @param progress 进度回调，可为 null
     * @return 输出文件
     */
    public static File inject(Context ctx, File source, File out, RpgmvDetector.Result det,
                              Progress progress) throws Exception {
        if (det == null || det.htmlEntry == null) {
            throw new Exception("未找到 HTML 入口，无法注入");
        }
        File payload = releasePayload(ctx);
        byte[] payloadBytes = readAll(payload);
        log(progress, "payload: " + PAYLOAD_NAME + " (" + payloadBytes.length + " B)");

        File work = new File(ctx.getCacheDir(), "rpgmv_" + System.currentTimeMillis());
        if (!work.exists() && !work.mkdirs()) throw new IOException("无法创建临时目录");
        File staged = new File(work, "rpgmv_stage.apk");

        // HTML 入口所在目录
        String htmlEntry = det.htmlEntry;

        log(progress, "入口: " + htmlEntry);
        log(progress, "源包: " + (source.length() / 1024 / 1024) + " MB");

        // ---- 1) 读出并改写 HTML（把 mvzhookScript 指向我们的 payload）----
        //
        // 为什么不是插 <script> 标签（实测教训）：
        //   TN 的 offline_black/index.html 只是**外层启动器**，真正的游戏文档位于
        //   payload.iframeHTML（一个转义 JSON 字符串），由 postMessage 送进 iframe 展开。
        //   外层页面没有 $gameParty/SceneManager，插在这里的脚本即使执行，菜单也是空壳。
        //   游戏真正读取的是 payload.mvzhookScript —— TN 把它的内容当 pre-script 注入 iframe，
        //   所以正解是「改写这个字段的取值」，让 TN 把我们的脚本送进游戏上下文。
        byte[] newHtml;
        boolean alreadyHad = false;
        String payloadEntry;
        try (ZipFile zip = new ZipFile(source)) {
            ZipEntry ze = zip.getEntry(htmlEntry);
            if (ze == null) throw new Exception("APK 内找不到: " + htmlEntry);
            newHtml = readAll(zip.getInputStream(ze));
            String html = new String(newHtml, StandardCharsets.UTF_8);

            if (html.contains(MARKER)) {
                alreadyHad = true;
                log(progress, "已含注入标记，仅更新 mvzhookScript 与 payload");
            }

            RewriteResult rr = rewriteMvzhookScript(html, PAYLOAD_NAME);
            if (rr == null) {
                throw new Exception("未找到 mvzhookScript 字段，本包可能不是 TN 封装版");
            }
            newHtml = rr.html.getBytes(StandardCharsets.UTF_8);
            log(progress, "mvzhookScript 改写: " + rr.oldValue + " -> " + rr.newValue);

            // payload 必须写到「改写后 URL 实际指向的位置」，否则运行时 404。
            // 实测：原 URL 指向 mvzscr/mixsj/c77.js（不在入口同目录），
            // 因此路径从 URL 推导，而不是从入口目录拼接。
            // 映射规则：网页根 = APK 的 assets/（index.html 为 /offline_black/index.html
            // 对应 assets/offline_black/index.html）。
            payloadEntry = urlPathToAssetEntry(rr.newValue);
            if (payloadEntry == null) {
                throw new Exception("无法从 URL 推导 payload 路径: " + rr.newValue);
            }
            log(progress, "写入: " + payloadEntry + " (" + payloadBytes.length + " B)");
        }

        // ---- 2) 重打包 ----
        // 压缩方式策略（依据原包实测）：
        //   · 原包 7633 个条目 DEFLATED、210 个 STORED（STORED 仅 classes.dex / 图片 / resources.arsc）
        //   · 原包所有 .js/.html 均为 DEFLATED  → payload 与改写后的 HTML 也走 DEFLATED
        //   · 保持原有压缩方式可避免"STORED 条目需 4 字节对齐"的坑
        //     （实测：原包 210 个 STORED 条目全部 4 字节对齐）
        boolean payloadWritten = false;
        try (ZipFile zip = new ZipFile(source);
             ZipUtil.CountingOutputStream counting =
                     new ZipUtil.CountingOutputStream(new FileOutputStream(staged));
             ZipOutputStream zout = new ZipOutputStream(counting)) {

            final int entryTotal = zip.size();
            int entryIdx = 0;
            log(progress, "开始重打包（共 " + entryTotal + " 个条目，每 500 条报一次进度）...");
            for (java.util.Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                ZipEntry ze = e.nextElement();
                String name = ze.getName();
                entryIdx++;
                if (entryIdx % 500 == 0) {
                    log(progress, "  重打包 " + entryIdx + "/" + entryTotal);
                }
                String lower = name.toLowerCase();

                // 剔除旧签名
                if (lower.startsWith("meta-inf/")) {
                    if (lower.endsWith(".sf") || lower.endsWith(".rsa") || lower.endsWith(".dsa")
                            || lower.endsWith(".ec") || lower.endsWith(".mf")) {
                        continue;
                    }
                }
                // 同名 payload 跳过（用新版本覆盖）
                if (name.equals(payloadEntry)) {
                    continue;
                }

                byte[] data = name.equals(htmlEntry) ? newHtml : null;

                // 完全沿用原条目的压缩方式（否则会破坏 zipalign 对齐）
                boolean store = ze.getMethod() == ZipEntry.STORED;

                if (data != null) {
                    writeEntry(zout, counting, name, data, !store, ze);
                } else {
                    ZipEntry ne = new ZipEntry(name);
                    applyMethod(ne, ze, store);
                    // 注意：第 4 个参数是 deflated，而 store 表示「是 STORED」——两者相反。
                    // 早期版本误传 store，导致 STORED 条目直接 return、从不补位，
                    // 重打包后 zipalign -c 4 报 159 个 BAD（设备实测确认）。
                    alignStoreEntry(counting.count(), ne, name, !store);
                    zout.putNextEntry(ne);
                    try (InputStream in = zip.getInputStream(ze)) {
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) != -1) zout.write(buf, 0, n);
                    }
                    zout.closeEntry();
                }
            }

            // 追加 payload（DEFLATED，与原包 .js 惯例一致）
            writeEntry(zout, counting, payloadEntry, payloadBytes, true, null);
            payloadWritten = true;
        }

        if (!payloadWritten) throw new Exception("payload 写入失败");
        log(progress, "重打包完成: " + staged.length() + " B");

        // ---- 3) V2/V3 重签 ----
        File cert = new File(ctx.getFilesDir(), "mhook_cert.der");
        File key = new File(ctx.getFilesDir(), "mhook_key.pk8");
        if (!cert.exists() || !key.exists()) {
            byte[] c = readAsset(ctx, "mhook_cert.der");
            byte[] k = readAsset(ctx, "mhook_key.pk8");
            if (c != null) writeFile(cert, c);
            if (k != null) writeFile(key, k);
        }
        log(progress, "V2/V3 重签中（" + (staged.length() / 1024 / 1024) + " MB）...");
        long signT0 = System.currentTimeMillis();
        V2V3SchemeSigner.sign(staged, new DerSignatureKey(cert, key), true, true);
        log(progress, "签名完成（" + ((System.currentTimeMillis() - signT0) / 1000) + "s）");

        if (out.getParentFile() != null && !out.getParentFile().exists()) {
            out.getParentFile().mkdirs();
        }
        copyFile(staged, out);
        log(progress, "注入完成: " + out.getName() + " (" + (out.length() / 1024) + " KB)"
                + (alreadyHad ? " [payload 已更新]" : " [首次注入]"));
        try {
            deleteRec(work);
        } catch (Throwable ignored) {
        }
        return out;
    }

    /* ------------------------------------------------------- mvzhookScript 改写 */

    /** 改写结果（便于日志与幂等判断）。 */
    static final class RewriteResult {
        final String html;
        final String oldValue;
        final String newValue;

        RewriteResult(String html, String oldValue, String newValue) {
            this.html = html;
            this.oldValue = oldValue;
            this.newValue = newValue;
        }
    }

    /** TN 用来把 pre-script 注入 iframe 的字段名。 */
    private static final String MVZHOOK_KEY = "mvzhookScript";

    /**
     * 把 {@code mvzhookScript} 的取值改写为指向我们的 payload。
     *
     * <p><b>为什么改写这个字段，而不是插 {@code <script>} 标签</b>（实测教训）：
     * TN 的 {@code offline_black/index.html} 只是<b>外层启动器</b>，
     * 真正的游戏文档在 {@code payload.iframeHTML}（一个转义 JSON 字符串）里，
     * 由 {@code postMessage} 送进 iframe 展开。外层页面没有 {@code $gameParty} /
     * {@code SceneManager}，插在那里的脚本即使执行，菜单也只是个空壳
     * （实测：父页面菜单 41 键且 {@code $gameParty=undefined}；iframe 内 43 键且有真实游戏对象）。
     *
     * <p>游戏真正读取的是 {@code payload.mvzhookScript} —— TN 把该 URL 的内容当
     * pre-script 注入 iframe（原 {@code c77.js} 正是这样生效的），
     * 因此正解是把该字段指向我们的脚本。
     *
     * <p>只替换 URL 的<b>最后一段文件名</b>，保留 host 前缀与 query：
     * 因为 index.html 随后会执行
     * {@code payload.mvzhookScript = payload.mvzhookScript.replace("http://10.0.2.2:52111", localHost)}，
     * 保留前缀才能让该替换继续生效。
     *
     * @return 改写结果；null 表示未找到该字段（可能不是 TN 封装版）
     */
    static RewriteResult rewriteMvzhookScript(String html, String payloadName) {
        if (html == null || payloadName == null) return null;

        int from = 0;
        while (true) {
            int keyIdx = html.indexOf(MVZHOOK_KEY, from);
            if (keyIdx < 0) return null;
            from = keyIdx + MVZHOOK_KEY.length();

            // key 之后必须紧跟「可选空白 + 冒号 + 可选空白 + 引号」，
            // 以排除 payload.mvzhookScript=...replace("...") 这类非赋值写法。
            int i = from;
            while (i < html.length() && Character.isWhitespace(html.charAt(i))) i++;
            if (i >= html.length() || html.charAt(i) != 58) continue;   // 58 = ':'
            i++;
            while (i < html.length() && Character.isWhitespace(html.charAt(i))) i++;
            if (i >= html.length()) return null;
            char quote = html.charAt(i);
            if (quote != 34 && quote != 39) continue;                   // 34 = '"', 39 = '\''

            int q1 = i;
            int q2 = html.indexOf(quote, q1 + 1);
            if (q2 < 0) return null;

            String oldValue = html.substring(q1 + 1, q2);
            String newValue = replaceLastPathSegment(oldValue, payloadName);
            if (newValue == null || newValue.equals(oldValue)) return null;

            String out = html.substring(0, q1 + 1) + newValue + html.substring(q2);
            return new RewriteResult(out, oldValue, newValue);
        }
    }

    /**
     * 把脚本 URL 映射为 APK 内 assets 条目路径。
     *
     * <p>映射依据（实测）：网页根 = APK 的 {@code assets/}。
     * 例如 {@code http://10.0.2.2:52111/offline_black/mvzscr/mixsj/c77.js?v=1}
     * 对应 {@code assets/offline_black/mvzscr/mixsj/c77.js}
     * （同一次加载日志里，{@code offline_black/index.html} 正是
     * {@code assets/offline_black/index.html}）。
     *
     * <p>host 前缀与 query 一律丢弃；同时会剥掉重复的 {@code assets/}，
     * 以兼容形如 {@code /assets/xxx.js} 的写法。
     */
    static String urlPathToAssetEntry(String url) {
        if (url == null || url.isEmpty()) return null;
        String s = url;
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            int slashAfterHost = s.indexOf('/', scheme + 3);
            if (slashAfterHost < 0) return null;
            s = s.substring(slashAfterHost);
        }
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        int h = s.indexOf('#');
        if (h >= 0) s = s.substring(0, h);
        while (s.startsWith("/")) s = s.substring(1);
        if (s.isEmpty()) return null;
        if (s.startsWith("assets/")) return s;
        return "assets/" + s;
    }

    /**
     * 把 URL 最后一段路径替换为 {@code newName}，保留目录部分与 query。
     */
    private static String replaceLastPathSegment(String url, String newName) {
        if (url == null || url.isEmpty()) return null;
        int q = url.indexOf(63);                                        // 63 = '?'
        String path = q < 0 ? url : url.substring(0, q);
        String query = q < 0 ? "" : url.substring(q);
        int slash = path.lastIndexOf(47);                               // 47 = '/'
        if (slash < 0) return null;
        if (path.endsWith("/" + newName)) return null;
        return path.substring(0, slash + 1) + newName + query;
    }

    /* ---------------------------------------------------------- HTML 改写 */

    /**
     * 在 HTML 的 {@code </body>} 前插入脚本标签。
     *
     * <p>优先插在最后一个 {@code </body>} 前；没有则插在 {@code </html>} 前；
     * 都没有则追加到末尾。返回 null 表示无法处理（不抛错，交由调用方判定）。
     */
    static String insertScriptBeforeBodyEnd(String html, String src) {
        if (html == null) return null;
        String tag = "\n<script src=\"" + src + "\"></script>\n";
        String lower = html.toLowerCase();

        int idx = lower.lastIndexOf("</body>");
        if (idx >= 0) {
            return html.substring(0, idx) + tag + html.substring(idx);
        }
        idx = lower.lastIndexOf("</html>");
        if (idx >= 0) {
            return html.substring(0, idx) + tag + html.substring(idx);
        }
        // 没有任何闭合标签：直接追加（极端情况，仍可运行）
        return html + tag;
    }

    /* ------------------------------------------------------------- 工具 */

    /**
     * 写一条新条目。
     *
     * @param deflated true=DEFLATED，false=STORED（此时自动 CRC/尺寸 + 4字节对齐）
     * @param src      源条目，可为 null（用于延续时间戳/权限等元数据）
     */
    private static void writeEntry(ZipOutputStream zout, ZipUtil.CountingOutputStream counting,
                                   String name, byte[] data, boolean deflated, ZipEntry src)
            throws IOException {
        ZipEntry ne = new ZipEntry(name);
        if (src != null) {
            ne.setTime(src.getTime());
            if (src.getComment() != null) ne.setComment(src.getComment());
        }
        if (deflated) {
            ne.setMethod(ZipEntry.DEFLATED);
            // DEFLATED 下尺寸/CRC 由 ZipOutputStream 写入 data descriptor
        } else {
            ne.setMethod(ZipEntry.STORED);
            ne.setSize(data.length);
            ne.setCompressedSize(data.length);
            CRC32 crc = new CRC32();
            crc.update(data);
            ne.setCrc(crc.getValue());
        }
        alignStoreEntry(counting.count(), ne, name, deflated);
        zout.putNextEntry(ne);
        zout.write(data);
        zout.closeEntry();
    }

    /** 沿用源条目的压缩方式。 */
    private static void applyMethod(ZipEntry ne, ZipEntry src, boolean store) throws IOException {
        ne.setTime(src.getTime());
        if (src.getComment() != null) ne.setComment(src.getComment());
        if (store) {
            ne.setMethod(ZipEntry.STORED);
            ne.setSize(src.getSize());
            ne.setCompressedSize(src.getCompressedSize());
            ne.setCrc(src.getCrc());
        } else {
            ne.setMethod(ZipEntry.DEFLATED);
        }
    }

    /**
     * 对 STORED 条目做 4 字节对齐（Android zipalign 要求）。
     *
     * <p><b>为什么必须对齐全部 STORED 条目</b>：
     * 实测原包 210 个 STORED 条目（classes.dex / 图片 / resources.arsc）
     * <b>全部</b>是 4 字节对齐的（zipalign -c 4 全绿）。
     * 若只对齐 {@code resources.arsc}（如 {@code cn.mhook.npatch.ZipUtil.alignStoreEntry} 那样），
     * 重打包后其余 149 个 STORED 条目会变成未对齐，
     * 导致 {@code zipalign -c} 报一片 “BAD”（实测确认）。
     *
     * <p>DEFLATED 条目无需对齐（压缩数据流不要求）。
     */
    private static void alignStoreEntry(long pos, ZipEntry ne, String name, boolean deflated) {
        if (deflated) return;
        try {
            int nameLen = ne.getName().getBytes(StandardCharsets.UTF_8).length;
            int need = (int) ((4 - ((pos + 30 + nameLen) % 4)) % 4);
            if (need == 0) return;
            int extraLen = need + 4;
            byte[] extra = new byte[extraLen];
            extra[0] = (byte) 0xA5;
            extra[1] = (byte) 0xA5;
            int sz = extraLen - 4;
            extra[2] = (byte) (sz & 0xFF);
            extra[3] = (byte) ((sz >> 8) & 0xFF);
            ne.setExtra(extra);
        } catch (Throwable ignored) {
        }
    }

    private static byte[] readAsset(Context ctx, String name) {
        try (InputStream in = ctx.getAssets().open(name)) {
            return readAll(in);
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    private static byte[] readAll(File f) throws IOException {
        try (InputStream in = new java.io.FileInputStream(f)) {
            return readAll(in);
        }
    }

    private static void writeFile(File f, byte[] data) throws IOException {
        if (f.getParentFile() != null && !f.getParentFile().exists()) f.getParentFile().mkdirs();
        try (OutputStream os = new FileOutputStream(f)) {
            os.write(data);
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new java.io.FileInputStream(src);
             OutputStream os = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) os.write(buf, 0, n);
        }
    }

    private static void deleteRec(File f) {
        if (f == null) return;
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) for (File c : cs) deleteRec(c);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
