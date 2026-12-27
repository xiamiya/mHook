package cn.mhook.mhook.xposed.dump;

import java.io.File;
import java.io.FileOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Adler32;

/**
 * DEX 整理器：对 dump 目录自动执行
 * 1) 去重 —— 基础 dex 家族分组；家族内同内容(除 header)只留 1 份；多内容变体用 DexInspector 选空方法体最少者
 * 2) 修复 —— 重算 file_size/header_size/SHA-1 signature/ADLER32 checksum
 * 3) 重命名 —— 按 class_defs 数量降序命名 classes.dex / classes2.dex ...
 */
public class DexConsolidator {

    private static final int HDR = 0x70;

    private static int le32(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8)
                | ((b[o + 2] & 0xff) << 16) | ((b[o + 3] & 0xff) << 24);
    }

    private static void putInt(byte[] b, int o, int v) {
        b[o] = (byte) (v & 0xff);
        b[o + 1] = (byte) ((v >> 8) & 0xff);
        b[o + 2] = (byte) ((v >> 16) & 0xff);
        b[o + 3] = (byte) ((v >> 24) & 0xff);
    }

    private static boolean isDex(byte[] b) {
        if (b == null || b.length < 8) return false;
        // 兼容各 dex 版本：dex\n035\0 / 036 / 037 / 038 / 039 ...
        if (b[0] != 0x64 || b[1] != 0x65 || b[2] != 0x78 || b[3] != 0x0a) return false;
        if (b[4] != 0x30 || b[7] != 0x00) return false;
        return b[5] >= 0x33 && b[5] <= 0x39;
    }

    private static String sha256(byte[] b, int from) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(b, from, b.length - from);
            StringBuilder sb = new StringBuilder();
            for (byte x : md.digest()) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Throwable t) {
            return "?";
        }
    }

    private static byte[] sha1(byte[] b, int from) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            md.update(b, from, b.length - from);
            return md.digest();
        } catch (Throwable t) {
            return new byte[20];
        }
    }

    private static byte[] read(File f) {
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            try {
                byte[] b = new byte[(int) f.length()];
                int off = 0;
                while (off < b.length) {
                    int n = in.read(b, off, b.length - off);
                    if (n < 0) break;
                    off += n;
                }
                return b;
            } finally {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private static class Entry {
        File file;
        byte[] data;
        String family;
        String content;
        int classes;
        int empty = Integer.MAX_VALUE;
    }

    /** 对 dump 目录执行去重/修复/重命名；返回摘要给 DumpLogger，无可整理时返回 null。 */
    public static String consolidate(File dir) {
        if (dir == null || !dir.isDirectory()) return null;
        File[] files = dir.listFiles();
        if (files == null) return null;

        Map<String, List<Entry>> byFamily = new HashMap<>();
        int invalid = 0;
        for (File f : files) {
            String n = f.getName();
            if (!n.endsWith(".dex")) continue;
            if (n.startsWith("classes") && n.endsWith(".dex")) continue;
            byte[] b = read(f);
            if (b == null) continue;
            if (!isDex(b) || b.length < HDR) {
                invalid++;
                continue;
            }
            Entry e = new Entry();
            e.file = f;
            e.data = b;
            e.classes = le32(b, 0x60);
            e.family = le32(b, 0x20) + "|" + le32(b, 0x38) + "|" + le32(b, 0x40)
                    + "|" + le32(b, 0x48) + "|" + le32(b, 0x50)
                    + "|" + le32(b, 0x58) + "|" + e.classes;
            e.content = sha256(b, HDR);
            List<Entry> list = byFamily.get(e.family);
            if (list == null) {
                list = new ArrayList<>();
                byFamily.put(e.family, list);
            }
            list.add(e);
        }
        if (byFamily.isEmpty()) return null;

        int inputCount = 0;
        int inputBytes = 0;
        List<Entry> kept = new ArrayList<>();
        List<File> removed = new ArrayList<>();
        for (List<Entry> fam : byFamily.values()) {
            inputCount += fam.size();
            for (Entry e : fam) inputBytes += e.data.length;
            Map<String, Entry> bestByContent = new HashMap<>();
            for (Entry e : fam) {
                Entry pre = bestByContent.get(e.content);
                if (pre == null || pre.file.lastModified() < e.file.lastModified()) {
                    bestByContent.put(e.content, e);
                }
            }
            Collection<Entry> cand = bestByContent.values();
            if (cand.size() == 1) {
                Entry win = cand.iterator().next();
                kept.add(win);
                for (Entry e : fam) if (e != win) removed.add(e.file);
            } else {
                Entry chosen = null;
                for (Entry e : cand) {
                    DexInspector.Result r = DexInspector.inspect(e.data);
                    if (r == null) continue;
                    e.empty = r.emptyMethods;
                    if (chosen == null || e.empty < chosen.empty
                            || (e.empty == chosen.empty && e.file.lastModified() > chosen.file.lastModified())) {
                        chosen = e;
                    }
                }
                if (chosen == null) chosen = cand.iterator().next();
                kept.add(chosen);
                for (Entry e : fam) if (e != chosen) removed.add(e.file);
            }
        }

        List<String> report = new ArrayList<>();
        report.add("===== DEX 整理 =====");
        report.add("输入: " + inputCount + " 个 dex / " + fmt(inputBytes) + (invalid > 0 ? ", 跳过无效 " + invalid : ""));
        report.add("输出: " + kept.size() + " 个 -> classes.dex... , 去重删除 " + removed.size() + " 份 / " + fmt(removedBytes(removed)));

        java.util.Collections.sort(kept, new java.util.Comparator<Entry>() {
            @Override
            public int compare(Entry a, Entry b) {
                int c = Integer.compare(b.classes, a.classes);
                if (c != 0) return c;
                return Long.compare(b.data.length, a.data.length);
            }
        });

        int idx = 0;
        for (Entry e : kept) {
            String outName = idx == 0 ? "classes.dex" : "classes" + (idx + 1) + ".dex";
            byte[] rb = repair(e.data);
            File out = new File(dir, outName);
            boolean same = out.exists() && out.length() == rb.length;
            if (same) {
                try {
                    byte[] old = read(out);
                    same = java.util.Arrays.equals(old, rb);
                } catch (Throwable t) {
                    same = false;
                }
            }
            if (!same) {
                File tmp = new File(dir, outName + ".tmp");
                try {
                    FileOutputStream fos = new FileOutputStream(tmp);
                    try {
                        fos.write(rb);
                    } finally {
                        try {
                            fos.close();
                        } catch (Throwable ignored) {
                        }
                    }
                } catch (Throwable t) {
                    continue;
                }
                if (out.exists()) out.delete();
                tmp.renameTo(out);
            }
            report.add("  " + outName + "  <-  " + e.file.getName()
                    + "  (classes=" + e.classes + ", empty=" + (e.empty == Integer.MAX_VALUE ? "?" : e.empty)
                    + ", " + fmt(e.data.length) + ")");
            // 已整理进 classes*.dex，删除 source 原文件，避免目录/导出 zip 里同名内容重复
            try {
                if (e.file != null && e.file.exists()) e.file.delete();
            } catch (Throwable ignored) {
            }
            idx++;
        }

        File[] old = dir.listFiles();
        if (old != null) {
            for (File f : old) {
                String n = f.getName();
                if (!n.startsWith("classes") || !n.endsWith(".dex")) continue;
                int i = n.equals("classes.dex") ? 0 : -1;
                if (i < 0) {
                    try {
                        i = Integer.parseInt(n.substring("classes".length(), n.length() - ".dex".length())) - 1;
                    } catch (Throwable t) {
                        i = -1;
                    }
                }
                if (i < 0 || i >= kept.size()) f.delete();
            }
        }
        for (File f : removed) {
            if (f.exists()) f.delete();
        }

        if (!report.isEmpty()) {
            FileOutputStream rf = null;
            try {
                rf = new FileOutputStream(new File(dir, "report.txt"));
                for (String s : report) rf.write((s + "\n").getBytes("UTF-8"));
            } catch (Throwable ignored) {
            } finally {
                try {
                    if (rf != null) rf.close();
                } catch (Throwable ignored) {
                }
            }
        }

        int delCount = removed.size();
        return "整理完成: " + inputCount + " 份去重为 " + kept.size()
                + " 个 classes*.dex, 删除重复 " + delCount + " 份"
                + (invalid > 0 ? ", 跳过非法 " + invalid : "");
    }

    private static int removedBytes(List<File> removed) {
        int sum = 0;
        for (File f : removed) sum += f.length();
        return sum;
    }

    private static byte[] repair(byte[] data) {
        byte[] b = new byte[data.length];
        System.arraycopy(data, 0, b, 0, data.length);
        putInt(b, 0x20, b.length);
        putInt(b, 0x24, HDR);
        byte[] sig = sha1(b, 0x20);
        System.arraycopy(sig, 0, b, 0x0c, 20);
        Adler32 a = new Adler32();
        a.update(b, 0x0c, b.length - 0x0c);
        putInt(b, 0x08, (int) a.getValue());
        return b;
    }

    private static String fmt(int n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format("%.1f KB", n / 1024.0);
        return String.format("%.2f MB", n / 1024.0 / 1024.0);
    }
}