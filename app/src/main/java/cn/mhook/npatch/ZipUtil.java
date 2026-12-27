package cn.mhook.npatch;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 打包相关的小工具（免费/付费流程共用）。
 * 这些原本在 DeShellRepack 里，因为「付费引擎」要挪进加密 dex，
 * 而免费流程（静态校验中和 / D方案 / SR方案）也要用，必须抽到共享类里。
 */
public final class ZipUtil {

    private ZipUtil() {
    }

    /** 壳特征识别（清单里出现已知壳文件名）。 */
    public static boolean isShellApk(ZipFile zip) {
        List<String> names = new ArrayList<>();
        for (var e = zip.entries(); e.hasMoreElements(); ) names.add(e.nextElement().getName());
        String joined = String.join("|", names).toLowerCase();
        for (String marker : new String[]{
                "libshella", "libshell-super", "libshellx", "libtosprotection",
                "tencent_stub", "wrapperproxyapplication", "txappentry", "libshella",
                "libbaiduprotect", "baiduprotect"}) {
            if (joined.contains(marker)) return true;
        }
        return false;
    }

    /** resources.arsc 必须 STORED + 4 字节对齐；写 local header 前用 extra 补位对齐。 */
    public static void alignStoreEntry(long pos, ZipEntry ne, String name) {
        alignStoreEntry(pos, ne, name, false);
    }

    /**
     * @param newEntry true=本次新增的条目（可以做页对齐）；
     *                 false=原包已有条目（只处理 arsc，绝不能改原包 .so 的布局，
     *                 否则壳按原布局解析会崩）。
     */
    public static void alignStoreEntry(long pos, ZipEntry ne, String name, boolean newEntry) {
        int align;
        if (name.endsWith(".so") && newEntry) {
            align = 16384;
        } else if ("resources.arsc".equals(name)) {
            align = 4;
        } else {
            return;
        }
        try {
            int nameLen = ne.getName().getBytes("UTF-8").length;
            int need = (int) ((align - ((pos + 30 + nameLen) % align)) % align);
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

    /** 计数输出流：统计写到底层流的总字节数（含 zip 头/数据/descriptor），用于 arsc 对齐。 */
    public static class CountingOutputStream extends java.io.FilterOutputStream {
        private long count;

        public CountingOutputStream(java.io.OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            // 不能调 super.write(b,off,len)：FilterOutputStream 会逐字节循环调 write(int) 导致双重计数
            out.write(b, off, len);
            count += len;
        }

        public long count() {
            return count;
        }
    }
}
