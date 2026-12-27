package cn.mhook.lidump;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/**
 * 原生脱壳配置（UI 与服务端/目标进程共用）。
 * 文件：/data/mHook/<pkg>/dump/lidump.json
 * 无该文件 = 标准模式（沿用现有 MemoryDexDumper）。
 */
public class LidumpConfig {

    public static final String FILE_NAME = "lidump.json";
    public static final String MARKER_NAME = "lidump_now";
    public static final String MODE_STANDARD = "standard";
    public static final String MODE_NATIVE = "native";
    public static final String MODE_NATIVE_ACTIVE = "native_active";

    public static final int MODE_DEX = 1;
    public static final int MODE_SO = 2;
    public static final int MODE_MAPS = 4;
    public static final int MODE_MEMORY = 8;
    public static final int MODE_INJECT = 16;

    public String mode = MODE_STANDARD;
    public String preset = "auto";
    public String activeLevel = "conservative";
    public int activeBudgetMs = 8000;

    /** 位掩码：1 Dex / 2 So / 4 Maps / 8 Memory / 16 Inject；默认只扫描 dex */
    public int modes = MODE_DEX;
    public boolean fix = true;
    public boolean dedupe = true;

    public String soFilter = "";
    public int soSizeMode = 1;

    public String memoryMode = "all"; // all | keyword | this
    public String memKeyword = "";
    public long memAddr = 0L;
    public long memLen = 0L;

    public String injectPath = "";
    public String outSubDir = "li";

    public boolean isNative() {
        return MODE_NATIVE.equals(mode) || MODE_NATIVE_ACTIVE.equals(mode);
    }

    public boolean isActive() {
        return MODE_NATIVE_ACTIVE.equals(mode);
    }

    public boolean hasMode(int bit) {
        return (modes & bit) != 0;
    }

    public void setHasMode(int bit, boolean on) {
        if (on) modes |= bit;
        else modes &= ~bit;
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("mode", mode == null ? MODE_STANDARD : mode);
            o.put("preset", preset == null ? "auto" : preset);
            o.put("activeLevel", activeLevel == null ? "conservative" : activeLevel);
            o.put("activeBudgetMs", activeBudgetMs);
            o.put("modes", modes);
            o.put("fix", fix);
            o.put("dedupe", dedupe);
            o.put("soFilter", soFilter == null ? "" : soFilter);
            o.put("soSizeMode", soSizeMode);
            o.put("memoryMode", memoryMode == null ? "all" : memoryMode);
            o.put("memKeyword", memKeyword == null ? "" : memKeyword);
            o.put("memAddr", "0x" + Long.toHexString(memAddr));
            o.put("memLen", "0x" + Long.toHexString(memLen));
            o.put("injectPath", injectPath == null ? "" : injectPath);
            o.put("outSubDir", outSubDir == null || outSubDir.isEmpty() ? "li" : outSubDir);
        } catch (Throwable ignored) {
        }
        return o;
    }

    public String toJsonString() {
        return toJson().toString();
    }

    public static LidumpConfig parse(JSONObject o) {
        LidumpConfig c = new LidumpConfig();
        if (o == null) return c;
        c.mode = o.optString("mode", MODE_STANDARD);
        c.preset = o.optString("preset", "auto");
        c.activeLevel = o.optString("activeLevel", "conservative");
        c.activeBudgetMs = o.optInt("activeBudgetMs", 8000);
        if (c.activeBudgetMs < 3000) c.activeBudgetMs = 3000;
        if (c.activeBudgetMs > 30000) c.activeBudgetMs = 30000;
        c.modes = o.optInt("modes", MODE_DEX);
        c.fix = o.optBoolean("fix", true);
        c.dedupe = o.optBoolean("dedupe", true);
        c.soFilter = o.optString("soFilter", "");
        c.soSizeMode = o.optInt("soSizeMode", 1);
        c.memoryMode = o.optString("memoryMode", "all");
        c.memKeyword = o.optString("memKeyword", "");
        c.memAddr = parseAddr(o.optString("memAddr", "0x0"));
        c.memLen = parseAddr(o.optString("memLen", "0x0"));
        c.injectPath = o.optString("injectPath", "");
        c.outSubDir = o.optString("outSubDir", "li");
        if (c.outSubDir == null || c.outSubDir.isEmpty()) c.outSubDir = "li";
        return c;
    }

    public static LidumpConfig parse(String json) {
        try {
            return parse(new JSONObject(json));
        } catch (Throwable ignored) {
            return new LidumpConfig();
        }
    }

    public static LidumpConfig read(File f) {
        if (f == null || !f.exists()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int r;
            while ((r = in.read(buf)) > 0) bos.write(buf, 0, r);
            return parse(new String(bos.toByteArray(), StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return null;
        }
    }

    public static long parseAddr(String s) {
        if (s == null) return 0L;
        s = s.trim();
        if (s.isEmpty()) return 0L;
        try {
            if (s.startsWith("0x") || s.startsWith("0X")) return Long.parseLong(s.substring(2), 16);
            return Long.parseLong(s);
        } catch (Throwable t) {
            return 0L;
        }
    }

    public static String hex(long v) {
        return "0x" + Long.toHexString(v);
    }
}
