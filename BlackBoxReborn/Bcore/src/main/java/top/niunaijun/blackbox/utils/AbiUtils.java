package top.niunaijun.blackbox.utils;

import android.os.Build;

import java.io.File;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;


public class AbiUtils {
    private final Set<String> mLibs = new HashSet<>();
    private static final Map<File, AbiUtils> sAbiUtilsMap = new HashMap<>();

    public static boolean isSupport(File apkFile) {
        AbiUtils abiUtils = sAbiUtilsMap.get(apkFile);
        if (abiUtils == null) {
            abiUtils = new AbiUtils(apkFile);
            sAbiUtilsMap.put(apkFile, abiUtils);
        }
        if (abiUtils.isEmptyAib()) {
            return true;
        }

        // 按设备支持能力判断（arm64 设备本身可运行 32 位应用），而不是宿主进程位数，
        // 以便在 64 位宿主中安装并脱壳 32 位-only 的应用。
        return abiUtils.hasSupportedAbi();
    }

    public AbiUtils(File apkFile) {
        ZipFile zipFile = null;
        try {
            zipFile = new ZipFile(apkFile);
            Enumeration<? extends ZipEntry> entries = zipFile.entries();
            while (entries.hasMoreElements()) {
                ZipEntry zipEntry = entries.nextElement();
                String name = zipEntry.getName();
                if (name.startsWith("lib/arm64-v8a")) {
                    mLibs.add("arm64-v8a");
                } else if (name.startsWith("lib/armeabi-v7a")) {
                    mLibs.add("armeabi-v7a");
                } else if (name.startsWith("lib/armeabi")) {
                    mLibs.add("armeabi");
                } else if (name.startsWith("lib/x86_64")) {
                    mLibs.add("x86_64");
                } else if (name.startsWith("lib/x86")) {
                    mLibs.add("x86");
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            CloseUtils.close(zipFile);
        }
    }

    /** APK 的原生库 ABI 是否命中当前设备支持列表。 */
    public boolean hasSupportedAbi() {
        // 32 位 ARM 应用直接放行：即使设备/宿主为 64 位，Java 层仍可运行与脱壳，
        // 其 armeabi 原生库在 64 位进程可能加载失败（用户选择的可接受限制）。
        if (mLibs.contains("armeabi") || mLibs.contains("armeabi-v7a")) return true;
        String[] supported = Build.SUPPORTED_ABIS;
        if (supported == null) return true;
        for (String abi : supported) {
            if (mLibs.contains(abi)) return true;
        }
        return false;
    }

    public boolean is64Bit() {
        return mLibs.contains("arm64-v8a");
    }

    public boolean is32Bit() {
        return mLibs.contains("armeabi") || mLibs.contains("armeabi-v7a");
    }

    public boolean isEmptyAib() {
        return mLibs.isEmpty();
    }
}
