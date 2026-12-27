package cn.mhook;

import com.tamsiree.rxkit.RxAppTool;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

public class mData {
    public static String jsonDir = "/data/mHook/";
    public static String mDir = "/data/mHook/";
    public static List<RxAppTool.AppInfo> appInfos;

    /**
     * 安全列目录：{@code File.listFiles()} 在目录不存在、无权限（无 root 时的 /data/mHook）
     * 或不是目录时会返回 null，直接交给 RxFileTool 会在其内部取 length 时 NPE
     * （后台线程未捕获异常 = 整个进程闪退）。这里统一兜底成空列表。
     */
    public static List<File> listDir(String path) {
        List<File> out = new ArrayList<>();
        try {
            File dir = new File(path);
            File[] arr = dir.listFiles();
            if (arr != null) {
                for (File f : arr) {
                    out.add(f);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 同上，按后缀过滤（如 ".json"）。 */
    public static List<File> listDir(String path, String suffix) {
        List<File> all = listDir(path);
        if (suffix == null || suffix.isEmpty()) {
            return all;
        }
        List<File> out = new ArrayList<>();
        for (File f : all) {
            if (f.getName().endsWith(suffix)) {
                out.add(f);
            }
        }
        return out;
    }
}
