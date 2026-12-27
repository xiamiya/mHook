package cn.mhook.npatch;

import java.io.File;

/**
 * 成品包体积优化（原包数据复用）。
 * <p>
 * 原理：成品包把原包以 STORED 方式嵌入（如 assets/base.apk），其中与原包完全相同的文件
 * （同 CRC/size/压缩方式）会重复占体积；本类把这些重复数据段删除，让成品包中央目录的对应条目
 * 直接指向原包内的数据段，从而显著减小体积（最多约 50%）。
 * <p>
 * 移植自 L-JINBIN/ApkDataMultiplexing（bin.zip.DataMultiplexing）。
 * 必须在 V2/V3 签名之前执行，并使用 bin.mt.apksign.V2V3SchemeSigner 签名。
 */
public final class MultiplexOptimizer {

    private MultiplexOptimizer() {
    }

    public static String hostEntryFor(int mode) {
        switch (mode) {
            case 1: return "assets/base.apk";    // SR方案 / D方案
            case 2: return "assets/origin.apk";  // Native IO 重定向
            case 3: return "assets/origin9.apk"; // IO 重定向(Killer)
            default: return null;
        }
    }

    /**
     * 若开启则对已构建（未签名）的成品包做数据复用优化。
     * 失败或未开启时原样返回 staged，保证不影响主流程。
     *
     * @param staged      已构建、含 STORED 原包的未签名 APK
     * @param tmpDir      临时目录
     * @param hostEntry   原包在包内的路径（如 assets/base.apk）
     * @param enabled     该模式是否启用数据复用（每个签名强度检测模式单独设置）
     * @return 用于签名的文件（优化后的或原文件）
     */
    public static File optimize(File staged, File tmpDir, String hostEntry, boolean enabled) {
        if (!enabled || staged == null || hostEntry == null) return staged;
        try {
            File out = new File(tmpDir, "opt_" + staged.getName());
            if (out.exists()) out.delete();
            bin.zip.DataMultiplexing.optimize(staged, out, hostEntry, false);
            if (out.exists() && out.length() > 0) {
                return out;
            }
        } catch (Throwable t) {
            // 无重复数据或其它异常：静默回退
        }
        return staged;
    }
}
