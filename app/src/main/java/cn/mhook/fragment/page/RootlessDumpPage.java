package cn.mhook.fragment.page;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import cn.mhook.mhook.R;
import cn.mhook.npatch.NpatchEngine;
import cn.mhook.widget.GlassToast;

/**
 * 免root 重打包分析：选 APK → 用内置 NPatch 嵌入动态分析模块（DumpModule）并重签名（签名强度检测Lv3）→ 导出。
 */
public class RootlessDumpPage implements InlinePage {

    private final Activity host;
    private final View root;

    private static final int REQ_APK = 9100;

    private TextView fileInfo, outLog, btnStart;
    private Uri apkUri;
    private String apkName = "";
    private boolean busy;
    private final StringBuilder logBuf = new StringBuilder();

    public static RootlessDumpPage create(Activity host, ViewGroup parent) {
        RootlessDumpPage page = new RootlessDumpPage(host, parent);
        page.initViews();
        return page;
    }

    private RootlessDumpPage(Activity host, ViewGroup parent) {
        this.host = host;
        this.root = LayoutInflater.from(host).inflate(R.layout.page_rootlessdump, parent, false);
    }

    @Override
    public View getView() {
        return root;
    }

    /** 内联页没有自己的窗口，原 closeSelf() 改为空实现（返回由顶栏/返回键处理）。 */
    private void closeSelf() {
    }

    private void initViews() {
        fileInfo = root.findViewById(R.id.file_info);
        outLog = root.findViewById(R.id.out_log);
        btnStart = root.findViewById(R.id.btn_start);
        root.findViewById(R.id.btn_back).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeSelf();
            }
        });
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
        }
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
        log("\n==== 开始重打包分析 ====");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    File tmp = new File(host.getCacheDir(), "target_" + System.currentTimeMillis() + ".apk");
                    try (java.io.InputStream is = host.getContentResolver().openInputStream(apkUri);
                         FileOutputStream fos = new FileOutputStream(tmp)) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = is.read(buf)) != -1) fos.write(buf, 0, n);
                    }
                    log("已复制 APK 到工作目录：" + tmp.length() + " B");

                    File module = new File(host.getFilesDir(), "npatch/DumpModule.apk");
                    if (!module.exists()) {
                        File parent = module.getParentFile();
                        if (parent != null && !parent.exists()) parent.mkdirs();
                        android.content.res.AssetManager am = host.getAssets();
                        try (java.io.InputStream is = am.open("npatch/DumpModule.apk");
                             FileOutputStream fos = new FileOutputStream(module)) {
                            byte[] buf = new byte[65536];
                            int n;
                            while ((n = is.read(buf)) != -1) fos.write(buf, 0, n);
                        }
                    }
                    log("动态分析模块就绪");

                    File outDir = new File(host.getCacheDir(), "npatch_out");
                    final java.io.ByteArrayOutputStream errBuf = new java.io.ByteArrayOutputStream();
                    final java.io.PrintStream oldErr = System.err;
                    final java.io.PrintStream oldOut = System.out;
                    File result;
                    try {
                        System.setErr(new java.io.PrintStream(errBuf, true, "UTF-8"));
                        System.setOut(new java.io.PrintStream(errBuf, true, "UTF-8"));
                        result = NpatchEngine.patch(host, tmp, module, outDir);
                    } finally {
                        System.setErr(oldErr);
                        System.setOut(oldOut);
                    }
                    if (errBuf.size() > 0) {
                        log(new String(errBuf.toByteArray(), "UTF-8"));
                    }
                    log("patch 完成：" + result.getName());

                    final String exported = exportToDownload(result);
                    log(exported != null ? ("已导出：" + exported) : "导出失败");
                    host.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (exported != null) {
                                GlassToast.success(host, "已导出：" + exported);
                            } else {
                                GlassToast.warning(host, "导出失败，请查看日志");
                            }
                        }
                    });
                } catch (final Throwable t) {
                    log("失败：" + t.getMessage());
                    host.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            GlassToast.error(host, "重打包失败：" + t.getMessage());
                        }
                    });
                } finally {
                    busy = false;
                    host.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            btnStart.setEnabled(true);
                        }
                    });
                }
            }
        }).start();
    }

    private String exportToDownload(File apk) {
        try {
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            String name = "rootless_dump_" + stamp + ".apk";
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
            log("导出异常：" + t.getMessage());
        }
        return null;
    }

    private void log(final String line) {
        host.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
                if (logBuf.length() > 0) logBuf.append("\n");
                logBuf.append("[").append(ts).append("] ").append(line);
                outLog.setText(logBuf.toString());
                final android.widget.ScrollView scroll = root.findViewById(R.id.out_scroll);
                scroll.post(new Runnable() {
                    @Override
                    public void run() {
                        scroll.fullScroll(View.FOCUS_DOWN);
                    }
                });
            }
        });
    }
}
