package cn.mhook.fragment.page;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import cn.mhook.activity.IoConfigActivity;
import cn.mhook.mhook.R;
import cn.mhook.npatch.NpatchEngine;
import cn.mhook.widget.GlassToast;

/**
 * 独立签名强度检测（免root）：选择 APK → 选择签名强度检测模式 → 重打包+重签名 → 输出到 Download/mhook_dump。
 * 模式列表 = 内置引擎（静态校验中和/NPatch/IO/D方案）。
 */
public class SignBypassPage implements InlinePage {

    private final Activity host;
    private final View root;

    private static final int REQ_APK = 9200;

    private static final String[] MODE_NAMES = {
            "静态校验中和(基础)",
            "静态校验中和(高级·反自毁)",
            "NPatch 运行时",
            "IO 重定向(需原版APK)",
            "D方案(arm64)",
            "SR方案(SVC Hook)",
            "Fux 方案(通用过签)"
    };
    // 引擎: 0=静态校验中和(dexlib2 中和校验,无框架) 1=NPatch运行时(LSPatch系) 2=IO重定向(native xhook+PM代理) 4=D方案(componentFactory+native hook) 5=SRPatch(PMS/IO/SVC 多层 hook)
    private static final int[] MODE_ENGINE = {0, 0, 1, 2, 4, 5, 6};
    // 参数: 静态= killer mode(0基础/1高级)；NPatch= sigBypass 级别；IO=0；D方案=0；SRPatch=强度等级(1-4)
    private static final int[] MODE_PARAM = {0, 1, 3, 0, 0, 4, 0};

    private TextView fileInfo, modeInfo, outLog, btnStart;
    private Uri apkUri;
    private String apkName = "";
    private int modeIndex = 2;   // 默认 NPatch 运行时(Lv.3)
    private boolean dataReuse = false;
    private int modeEngine = 1;
    private int modeParam = 3;
    private cn.mhook.activity.IoConfigActivity.IoConfig ioConfig = new cn.mhook.activity.IoConfigActivity.IoConfig();
    private boolean busy;
    private final StringBuilder logBuf = new StringBuilder();

    public static SignBypassPage create(Activity host, ViewGroup parent) {
        SignBypassPage page = new SignBypassPage(host, parent);
        page.initViews();
        return page;
    }

    private SignBypassPage(Activity host, ViewGroup parent) {
        this.host = host;
        this.root = LayoutInflater.from(host).inflate(R.layout.page_sign_bypass, parent, false);
    }

    @Override
    public View getView() {
        return root;
    }

    private void initViews() {
        fileInfo = root.findViewById(R.id.file_info);
        modeInfo = root.findViewById(R.id.mode_info);
        outLog = root.findViewById(R.id.out_log);

        // 处理日志可复制：长按日志框复制全部
        outLog.setTextIsSelectable(true);
        outLog.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                android.content.ClipboardManager cm =
                        (android.content.ClipboardManager) host.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(android.content.ClipData.newPlainText(
                            "mhook_log", outLog.getText()));
                    android.widget.Toast.makeText(host,
                            "处理日志已复制", android.widget.Toast.LENGTH_SHORT).show();
                }
                return true;
            }
        });
        btnStart = root.findViewById(R.id.btn_start);
        root.findViewById(R.id.btn_choose).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (busy) return;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/vnd.android.package-archive");
                intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                        "application/vnd.android.package-archive", "application/octet-stream"});
                try {
                    host.startActivityForResult(intent, REQ_APK);
                } catch (Throwable t) {
                    // 一加/ColorOS 等系统无 OPEN_DOCUMENT 处理器，回退到 GET_CONTENT
                    try {
                        Intent i2 = new Intent(Intent.ACTION_GET_CONTENT);
                        i2.addCategory(Intent.CATEGORY_OPENABLE);
                        i2.setType("application/vnd.android.package-archive");
                        host.startActivityForResult(i2, REQ_APK);
                    } catch (Throwable t2) {
                        GlassToast.warning(host, "无法打开文件选择器");
                    }
                }
            }
        });
        root.findViewById(R.id.btn_mode).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (busy) return;
                showModeDialog();
            }
        });
        root.findViewById(R.id.out_clear).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                logBuf.setLength(0);
                outLog.setText("");
            }
        });
        btnStart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startPatch();
            }
        });
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_APK && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            apkUri = data.getData();
            apkName = queryName();
            fileInfo.setText("已选择：" + apkName);
            log("已选择：" + apkName);
        } else if (requestCode == 9203 && resultCode == Activity.RESULT_OK && data != null) {
            cn.mhook.activity.IoConfigActivity.IoConfig in =
                    (cn.mhook.activity.IoConfigActivity.IoConfig) data.getSerializableExtra(
                            cn.mhook.activity.IoConfigActivity.EXTRA_CONFIG);
            if (in != null) {
                ioConfig = in;
                refreshMode();
                log("IO 配置已更新：" + ioConfig.levelName() + " / " + ioConfig.schemeName());
            }
        }
    }

    private void showModeDialog() {
        new AlertDialog.Builder(host)
                .setTitle("选择签名强度检测模式")
                .setSingleChoiceItems(MODE_NAMES, modeIndex, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        d.dismiss();
                        modeIndex = w;
                        modeEngine = MODE_ENGINE[w];
                        modeParam = MODE_PARAM[w];
                        // Fux 方案不做数据复用：外层条目全部解压重压，可去重部分只有几十 KB
                        dataReuse = modeEngine != 6
                                && host.getSharedPreferences("mhook_sign", android.content.Context.MODE_PRIVATE)
                                .getBoolean("reuse_" + modeIndex, false);
                        refreshMode();
                        log("已选择模式：" + MODE_NAMES[w]
                                + (modeEngine == 0 ? "（静态校验中和，中和校验方法）"
                                : modeEngine == 2 ? "（IO重定向+PM代理，需原版APK）"
                                : modeEngine == 4 ? "（D方案，componentFactory+native签名Hook，仅arm64）"
                                : modeEngine == 5 ? "（SRPatch，PMS/IO/SVC 多层Hook，仅arm64）"
                                : modeEngine == 6 ? "（Fux 方案，内嵌原包+三层签名伪造，通用过签，仅arm64）"
                                : "（NPatch 运行时 Lv." + modeParam + "）"));
                        if (modeEngine == 1) {
                            showRawLevelDialog();
                        } else if (modeEngine == 2) {
                            openIoConfig();
                        } else if (modeEngine == 5) {
                            showSrpatchLevelDialog();
                        } else if (modeEngine == 4) {
                            showReuseDialog();
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showRawLevelDialog() {
        new AlertDialog.Builder(host)
                .setTitle("NPatch 运行时级别 (1-5)")
                .setItems(new String[]{"1 基础", "2 高", "3 极", "4 Seccomp", "5 隐形(需NPatch Manager)"},
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int w) {
                                modeParam = w + 1;
                                refreshMode();
                                log(w == 4
                                        ? "已选择 NPatch 级别 Lv.5（隐形模式，需 NPatch Manager 配合，可能无法生成独立包）"
                                        : "已选择 NPatch 级别 Lv." + (w + 1));
                                d.dismiss();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    private void refreshMode() {
        if (modeEngine == 0) {
            modeInfo.setText(MODE_NAMES[modeIndex]);
        } else if (modeEngine == 2) {
            String s = MODE_NAMES[modeIndex] + "\n" + ioConfig.levelName()
                    + " / " + ioConfig.schemeName()
                    + (ioConfig.io ? " / 路径重定向" : "")
                    + (ioConfig.debuggable ? " / 可调试" : "")
                    + (ioConfig.shareUserId.isEmpty() ? "" : " / shareUid:" + ioConfig.shareUserId);
            modeInfo.setText(s);
        } else if (modeEngine == 4) {
            modeInfo.setText(MODE_NAMES[modeIndex] + "\ncomponentFactory + 原生签名Hook / 仅 arm64");
        } else if (modeEngine == 5) {
            modeInfo.setText(MODE_NAMES[modeIndex] + "\n" + srpatchLevelName() + " / 仅 arm64");
        } else if (modeEngine == 6) {
            modeInfo.setText(MODE_NAMES[modeIndex] + "\n内嵌原包 + Binder/Parcel/Java 三层签名伪造 / 仅 arm64");
        } else {
            modeInfo.setText(MODE_NAMES[modeIndex] + "（Lv." + modeParam + "）");
        }
    }

    private String srpatchLevelName() {
        switch (modeParam) {
            case 1: return "Lv.1 PMS Hook";
            case 2: return "Lv.2 IO+PMS Hook";
            case 3: return "Lv.3 增强 Hook";
            default: return "Lv.4 SVC Hook";
        }
    }

    /** SR方案 强度等级 (1-4)。 */
    private void showSrpatchLevelDialog() {
        new AlertDialog.Builder(host)
                .setTitle("SR方案 强度等级 (1-4)")
                .setItems(new String[]{"1 PMS Hook", "2 IO+PMS Hook", "3 增强 Hook", "4 SVC Hook(默认)"},
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int w) {
                                modeParam = w + 1;
                                refreshMode();
                                log("已选择 SR方案 级别 " + srpatchLevelName());
                                d.dismiss();
                                showReuseDialog();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 该模式的数据复用优化选项（每个模式单独记忆）。 */
    private void showReuseDialog() {
        final android.widget.CheckBox cb = new android.widget.CheckBox(host);
        cb.setText("体积优化（原包数据复用，成品包更小）");
        cb.setChecked(host.getSharedPreferences("mhook_sign", android.content.Context.MODE_PRIVATE).getBoolean("reuse_" + modeIndex, false));
        new AlertDialog.Builder(host)
                .setTitle(MODE_NAMES[modeIndex] + " 选项")
                .setView(cb)
                .setPositiveButton("确定", (d, w) -> {
                    dataReuse = cb.isChecked();
                    host.getSharedPreferences("mhook_sign", android.content.Context.MODE_PRIVATE).edit().putBoolean("reuse_" + modeIndex, cb.isChecked()).apply();
                    log("数据复用优化：" + (cb.isChecked() ? "开" : "关"));
                })
                .setNegativeButton("取消", null)
                .show();
    }
    /** 打开 IO 重定向配置页（复刻 SR方案 配置）。 */
    private void openIoConfig() {
        Intent it = new Intent(host, IoConfigActivity.class);
        it.putExtra(IoConfigActivity.EXTRA_CONFIG, ioConfig);
        host.startActivityForResult(it, 9203);
    }

    private String queryName() {
        try {
            String n = null;
            android.database.Cursor c = host.getContentResolver().query(apkUri, null, null, null, null);
            if (c != null) {
                try {
                    int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                    if (idx >= 0 && c.moveToFirst()) n = c.getString(idx);
                } finally {
                    c.close();
                }
            }
            if (TextUtils.isEmpty(n)) n = apkUri.getLastPathSegment();
            return n;
        } catch (Throwable t) {
            return "APK";
        }
    }

    private void startPatch() {
        if (busy) return;
        if (apkUri == null) {
            GlassToast.warning(host, "请先选择 APK");
            return;
        }
        busy = true;
        btnStart.setEnabled(false);
        // 本页语义：静态校验中和(基础/高级)需要反自毁补丁，其它引擎不走这一步。
        cn.mhook.npatch.AntiTamperPatch.enabled = true;
        final boolean staticMode = modeEngine == 0;
        final boolean ioMode = modeEngine == 2;
        final boolean dpatchMode = modeEngine == 4;
        final boolean srpatchMode = modeEngine == 5;
        final boolean fuxMode = modeEngine == 6;
        log("\n==== 开始签名强度检测：" + MODE_NAMES[modeIndex]
                + (staticMode ? "（静态校验中和）" : ioMode ? "（IO重定向）"
                : dpatchMode ? "（D方案）" : srpatchMode ? "（SRPatch）" : fuxMode ? "（Fux）"
                : "（NPatch Lv." + modeParam + "）") + " ====");
        if (!staticMode && !ioMode && !dpatchMode && !srpatchMode && modeParam == 5) {
            log("注意：级别5(隐形)为 manager 模式，产物运行时需要 NPatch Manager 应用，否则无法生效");
        }
        if (ioMode) {
            log("提示：IO重定向需要原版APK做重定向源；未提供则用当前包（仅PM代理生效）");
        }
        if (dpatchMode) {
            log("提示：D方案 仅支持 arm64-v8a 目标；产物已用 mHook 证书重签，运行期 hook 返回原包签名");
        }
        if (srpatchMode) {
            log("提示：SR方案 仅支持 arm64-v8a 目标；产物已用 mHook 证书重签，" + srpatchLevelName() + " 运行期多层 hook 返回原包签名");
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    File tmp = new File(host.getCacheDir(), "sigbypass_" + System.currentTimeMillis() + ".apk");
                    try (java.io.InputStream is = host.getContentResolver().openInputStream(apkUri);
                         FileOutputStream fos = new FileOutputStream(tmp)) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = is.read(buf)) != -1) fos.write(buf, 0, n);
                    }
                    log("已复制 APK 到工作目录：" + tmp.length() + " B");

                    File outDir = new File(host.getCacheDir(), "sigbypass_out");
                    File result;
                    if (staticMode) {
                        // 静态校验中和：dexlib2 中和校验 + 反自毁（覆盖硬编码指纹校验）
                        log("正在扫描并中和签名校验方法（含反自毁补丁）...");
                        result = cn.mhook.npatch.StaticKiller.patchEnhanced(host, tmp, modeParam, outDir);
                        log("静态校验中和完成：" + result.getName());
                    } else if (ioMode) {
                        // IO 重定向：origin.apk = 选中的原版 APK（避免误用历史 signBypassApk 配置）
                        log("正在注入 IO 重定向 + PM 代理...");
                        cn.mhook.npatch.IoKiller.Options opts = new cn.mhook.npatch.IoKiller.Options();
                        opts.creator = !ioConfig.ibinder;   // 签名方案：IBinder 或 Creator
                        opts.ibinder = ioConfig.ibinder;
                        opts.io = ioConfig.io;
                        opts.reuse = ioConfig.reuse;
                        result = cn.mhook.npatch.IoKiller.patch(host, tmp, null, outDir, opts,
                                ioConfig.debuggable, ioConfig.shareUserId,
                                s -> log(s));
                        log("IO 重定向注入完成：" + result.getName());
                    } else if (dpatchMode) {
                        // D方案：componentFactory + native 签名 Hook（arm64）
                        log("正在执行 D方案 注入（componentFactory + 原生签名 Hook）...");
                        File dpOut = new File(outDir, "dpatch_" + System.currentTimeMillis() + ".apk");
                        result = cn.mhook.npatch.DpatchInjector.process(host, tmp, dpOut, s -> log(s), dataReuse);
                        log("D方案 注入完成：" + result.getName());
                    } else if (fuxMode) {
                        log("正在执行 Fux 方案注入（内嵌原包 + Binder/Parcel 三层签名伪造）...");
                        File fuxOut = new File(outDir, "fux_" + System.currentTimeMillis() + ".apk");
                        result = cn.mhook.npatch.FuxInjector.process(host, tmp, fuxOut,
                                s -> log(s), dataReuse);
                        log("Fux 方案注入完成：" + result.getName());
                    } else if (srpatchMode) {
                        // SRPatch：PMS/IO/SVC 多层 hook（arm64）
                        log("正在执行 SR方案 注入（" + srpatchLevelName() + "）...");
                        File srOut = new File(outDir, "srpatch_" + System.currentTimeMillis() + ".apk");
                        result = cn.mhook.npatch.SrpatchInjector.process(host, tmp, srOut,
                                modeParam, s -> log(s), ioConfig.io, ioConfig.ibinder, dataReuse);
                        log("SR方案 注入完成：" + result.getName());
                    } else {
                        final java.io.ByteArrayOutputStream errBuf = new java.io.ByteArrayOutputStream();
                        final java.io.PrintStream oldErr = System.err;
                        final java.io.PrintStream oldOut = System.out;
                        try {
                            System.setErr(new java.io.PrintStream(errBuf, true, "UTF-8"));
                            System.setOut(new java.io.PrintStream(errBuf, true, "UTF-8"));
                            result = NpatchEngine.patchSigBypass(host, tmp, modeParam, outDir);
                        } finally {
                            System.setErr(oldErr);
                            System.setOut(oldOut);
                        }
                        if (errBuf.size() > 0) {
                            log(new String(errBuf.toByteArray(), "UTF-8"));
                        }
                        log("签名强度检测完成：" + result.getName());

                        // 去除 NPatch/LSPatch 特征，并用全新签名重新签名
                        log("开始去除 NPatch 特征并重签名...");
                        final File clean = new File(host.getCacheDir(), "sigbypass_clean_" + System.currentTimeMillis() + ".apk");
                        cn.mhook.npatch.NpatchDeFingerprint.process(host, result, clean);
                        result = clean;
                        log("去特征完成：" + clean.length() + " B");
                    }

                    final File finalResult = result;
                    final String exported = exportToMhookDump(finalResult);
                    log(exported != null ? ("已输出：" + exported) : "输出失败");
                    host.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            busy = false;
                            btnStart.setEnabled(true);
                            if (exported != null) {
                                GlassToast.success(host, "已输出：" + exported);
                            } else {
                                GlassToast.warning(host, "输出失败，请查看日志");
                            }
                        }
                    });
                } catch (final OutOfMemoryError oom) {
                    log("内存不足(OOM)：大包在 IO 重定向/重打包时需要大量内存，请尝试");
                    log("  · 使用「静态校验中和」模式（更省内存）");
                    log("  · 或更换更高内存的设备");
                    host.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            busy = false;
                            btnStart.setEnabled(true);
                            GlassToast.error(host, "签名强度检测失败：内存不足");
                        }
                    });
                } catch (final Throwable t) {
                    // 日志脱敏：异常细节只进 logcat，界面只给笼统提示
                    cn.mhook.npatch.Err.log(t);
                    log("发生错误，任务已中止");
                    host.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            busy = false;
                            btnStart.setEnabled(true);
                            cn.mhook.npatch.Err.log(t); GlassToast.error(host, "签名强度检测失败，任务已中止");
                        }
                    });
                }
            }
        }).start();
    }

    /** 输出到 Download/mhook_dump（对应 /data/mHook/mhookdump 语义）。 */
    private String exportToMhookDump(File apk) {
        try {
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            String name = "sigbypass_" + stamp + ".apk";
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive");
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/mhook_dump");
                Uri uri = host.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri != null) {
                    try (FileOutputStream fos = (FileOutputStream) host.getContentResolver().openOutputStream(uri);
                         FileInputStream fis = new FileInputStream(apk)) {
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = fis.read(buf)) != -1) fos.write(buf, 0, n);
                    }
                    return "Download/mhook_dump/" + name;
                }
            } else {
                File out = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS), "mhook_dump/" + name);
                out.getParentFile().mkdirs();
                try (FileOutputStream fos = new FileOutputStream(out);
                     FileInputStream fis = new FileInputStream(apk)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = fis.read(buf)) != -1) fos.write(buf, 0, n);
                }
                return out.getAbsolutePath();
            }
        } catch (Throwable t) {
            cn.mhook.npatch.Err.log(t);
            log("输出失败，任务已中止");
        }
        return null;
    }

    /** 成功后清理 Download/mhook_dump 下旧的 sigbypass_*.apk，只保留本次结果。 */
    private void cleanupOldOutputs() {
        try {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), "mhook_dump");
            File[] files = dir.listFiles();
            if (files == null) return;
            int n = 0;
            long newest = -1;
            for (File f : files) {
                if (f.isFile() && f.getName().startsWith("sigbypass_") && f.getName().endsWith(".apk")) {
                    if (f.lastModified() > newest) newest = f.lastModified();
                }
            }
            for (File f : files) {
                if (f.isFile() && f.getName().startsWith("sigbypass_") && f.getName().endsWith(".apk")
                        && f.lastModified() != newest) {
                    if (f.delete()) n++;
                }
            }
            if (n > 0) log("已清理旧输出 " + n + " 个");
        } catch (Throwable ignored) {
        }
    }

    private void log(final String line) {
        host.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (outLog == null) return;
                logBuf.append(line).append('\n');
                if (logBuf.length() > 6000) {
                    logBuf.delete(0, logBuf.length() - 5000);
                }
                outLog.setText(logBuf.toString());
                final android.widget.ScrollView sv = root.findViewById(R.id.out_scroll);
                if (sv != null) sv.post(new Runnable() {
                    @Override
                    public void run() {
                        sv.fullScroll(View.FOCUS_DOWN);
                    }
                });
            }
        });
    }
}
