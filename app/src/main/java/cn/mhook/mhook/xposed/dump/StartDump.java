package cn.mhook.mhook.xposed.dump;

import com.tamsiree.rxkit.RxFileTool;

import java.io.File;

import cn.mhook.lidump.LidumpConfig;
import cn.mhook.lidump.LidumpRunner;
import cn.mhook.mhook.xposed.utils.H;

import static cn.mhook.mhook.xposed.utils.mHookCfg.dumpDir;

public class StartDump {
    public static void init() {
        if (RxFileTool.isFileExists(dumpDir)) {
            MemoryDexDumper.init(H.loadPackageParam);
            try {
                // 原生脱壳只在目标应用主进程运行：多进程应用（如 :jpushcore）也会被 LSPosed 注入，
                // 若一起跑会互相覆盖/删除同目录 li/dex、抢 lidump_now，导致结果中空空或提前「中断」。
                String pkg = H.loadPackageParam != null ? H.loadPackageParam.packageName : null;
                String proc = H.loadPackageParam != null ? H.loadPackageParam.processName : null;
                boolean mainProc = pkg == null || proc == null || proc.equals(pkg);
                if (mainProc) {
                    File root = new File(dumpDir);
                    // 常驻轮询 lidump_now：目标应用运行期间临时切换原生模式也能立即触发
                    ClassLoader cl = H.loadPackageParam != null
                            ? H.loadPackageParam.classLoader : StartDump.class.getClassLoader();
                    LidumpRunner.startIfConfigured(cl, root);
                }
            } catch (Throwable ignored) {
            }
        }
    }
}
