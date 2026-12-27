package cn.mhook.rpgmv;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.provider.MediaStore;
import android.view.View;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import cn.mhook.widget.GlassToast;

/**
 * RPG Maker MV/MZ 识别 + 一键注入。
 *
 * <p>流程：选 APK → 自动识别（引擎/入口/数据目录）→ 一键注入（写 payload + 改 HTML + 重签）
 * → 输出 Download/mhook_dump/mv_mz_&lt;时间戳&gt;.apk，安装后即生效。
 *
 * <p>免 root，纯 Java 实现；重签用 mHook 内置证书。
 */
public class RpgmvActivity extends Activity {

    private static final int REQ_APK = 9300;

    private TextView tvFileInfo;
    private TextView tvResult;
    private TextView btnStart;
    private TextView outLog;
    private ScrollView outScroll;

    private final Handler handler = new Handler();
    private final StringBuilder logBuf = new StringBuilder();

    private Uri apkUri;
    private String apkName = "";
    private File localApk;
    private RpgmvDetector.Result detectResult;
    private boolean busy;
    /** 任务代号：用于让旧的进度心跳自动失效（避免上一轮心跳串到下一轮）。 */
    private int taskGen = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(getResources().getIdentifier("activity_rpgmv", "layout", getPackageName()));

        View back = findViewById(id("btn_back"));
        if (back != null) back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        tvFileInfo = (TextView) findViewById(id("file_info"));
        tvResult = (TextView) findViewById(id("tv_result"));
        btnStart = (TextView) findViewById(id("btn_start"));
        outLog = (TextView) findViewById(id("out_log"));
        outScroll = (ScrollView) findViewById(id("out_scroll"));

        View choose = findViewById(id("btn_choose"));
        if (choose != null) choose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickApk();
            }
        });

        if (btnStart != null) {
            btnStart.setEnabled(false);
            btnStart.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    startInject();
                }
            });
        }

        log("选择目标 APK 开始识别（支持 RPG Maker MV / MZ / TN 封装）");
    }

    private int id(String name) {
        return getResources().getIdentifier(name, "id", getPackageName());
    }

    /* ------------------------------------------------------------ 选文件 */

    private void pickApk() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/vnd.android.package-archive");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "application/vnd.android.package-archive", "application/octet-stream", "*/*"});
            startActivityForResult(intent, REQ_APK);
        } catch (Throwable t) {
            try {
                Intent i2 = new Intent(Intent.ACTION_GET_CONTENT);
                i2.addCategory(Intent.CATEGORY_OPENABLE);
                i2.setType("*/*");
                startActivityForResult(i2, REQ_APK);
            } catch (Throwable t2) {
                GlassToast.warning(this, "无法打开文件选择器");
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_APK && resultCode == RESULT_OK && data != null && data.getData() != null) {
            apkUri = data.getData();
            apkName = queryName(apkUri);
            if (tvFileInfo != null) tvFileInfo.setText(apkName.isEmpty() ? "已选择 APK" : apkName);
            log("\n已选择: " + apkName);
            detect();
        }
    }

    private String queryName(Uri uri) {
        try (android.database.Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return String.valueOf(c.getString(idx));
            }
        } catch (Throwable ignored) {
        }
        String s = uri.getLastPathSegment();
        return s == null ? "" : s;
    }

    /* -------------------------------------------------------------- 识别 */

    private void detect() {
        if (busy) return;
        busy = true;
        if (btnStart != null) btnStart.setEnabled(false);
        if (tvResult != null) tvResult.setText("正在识别...");
        log("开始识别...");

        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    localApk = new File(getCacheDir(), "rpgmv_src_" + System.currentTimeMillis() + ".apk");
                    log("正在复制 APK 到本地缓存（大文件需要一些时间）...");
                    try (InputStream is = getContentResolver().openInputStream(apkUri);
                         FileOutputStream fos = new FileOutputStream(localApk)) {
                        byte[] buf = new byte[65536];
                        int n;
                        long total = 0;
                        long nextMark = 64L * 1024 * 1024;   // 每 64MB 报一次
                        while ((n = is.read(buf)) != -1) {
                            fos.write(buf, 0, n);
                            total += n;
                            if (total >= nextMark) {
                                nextMark += 64L * 1024 * 1024;
                                log("  已复制 " + (total / 1024 / 1024) + " MB");
                            }
                        }
                    }
                    log("复制完成（" + (localApk.length() / 1024 / 1024) + " MB），开始识别..."
                            + " 大包扫描通常需要 " + (localApk.length() / 1024 / 1024 / 40) + "s 左右");
                    final RpgmvDetector.Result r = RpgmvDetector.detect(localApk);
                    detectResult = r;

                    final StringBuilder sb = new StringBuilder();
                    sb.append(r.summary());
                    if (!r.evidence.isEmpty()) {
                        sb.append("\n\n—— 证据 ——");
                        for (String e : r.evidence) sb.append("\n· ").append(e);
                    }
                    sb.append("\n\n注入目标：\n").append(RpgmvDetector.injectionTarget(r));

                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            busy = false;
                            if (tvResult != null) tvResult.setText(sb.toString());
                            boolean ok = r.isRpgmv && r.htmlEntry != null;
                            if (btnStart != null) btnStart.setEnabled(ok);
                            if (ok) {
                                log("识别通过，可执行注入");
                                GlassToast.success(RpgmvActivity.this,
                                        "识别为 " + r.engineName + "，可注入");
                            } else {
                                log("未识别为 RPG Maker 游戏，注入已禁用");
                                GlassToast.warning(RpgmvActivity.this, "未识别为 RPG Maker 游戏");
                            }
                        }
                    });
                } catch (final Throwable t) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            busy = false;
                            if (tvResult != null) tvResult.setText("识别失败: " + t);
                            log("识别失败: " + t);
                            GlassToast.error(RpgmvActivity.this, "识别失败");
                        }
                    });
                }
            }
        }).start();
    }

    /* -------------------------------------------------------------- 注入 */

    private void startInject() {
        if (busy) return;
        if (localApk == null || detectResult == null || !detectResult.isRpgmv
                || detectResult.htmlEntry == null) {
            GlassToast.warning(this, "请先选择并识别 APK");
            return;
        }
        busy = true;
        taskGen++;
        final int gen = taskGen;
        if (btnStart != null) btnStart.setEnabled(false);
        // 注入期把识别详情收成状态行，给日志区让出空间
        if (tvResult != null) tvResult.setText("注入中...请勿退出本页（大包约需数分钟）");
        log("\n==== 开始注入 ====");
        log("源 APK: " + (localApk.length() / 1024 / 1024) + " MB"
                + "，需完整重打包 + 重签名，约需数分钟");
        startHeartbeat(gen);

        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    File outDir = new File(getCacheDir(), "rpgmv_out");
                    File out = new File(outDir, "mv_mz_" + System.currentTimeMillis() + ".apk");
                    final File result = RpgmvPayload.inject(RpgmvActivity.this, localApk, out,
                            detectResult, new RpgmvPayload.Progress() {
                                @Override
                                public void log(String line) {
                                    RpgmvActivity.this.log("  " + line);
                                }
                            });
                    final String exported = exportToMhookDump(result);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            busy = false;
                            if (btnStart != null) btnStart.setEnabled(true);
                            if (tvResult != null) tvResult.setText("注入完成，见下方日志");
                            if (exported != null) {
                                log("已输出: " + exported);
                                GlassToast.success(RpgmvActivity.this, "已输出: " + exported);
                            } else {
                                log("输出失败（见日志）");
                                GlassToast.warning(RpgmvActivity.this, "输出失败，请查看日志");
                            }
                        }
                    });
                } catch (final Throwable t) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            busy = false;
                            if (btnStart != null) btnStart.setEnabled(true);
                            if (tvResult != null) tvResult.setText("注入失败，见下方日志");
                            log("注入失败: " + t);
                            GlassToast.error(RpgmvActivity.this, "注入失败");
                        }
                    });
                }
            }
        }).start();
    }

    /**
     * 每 5s 打一条「运行中」心跳，让用户确认后台仍在工作（大包重打包期间无细粒度日志）。
     * 任务结束（busy=false）或换代（taskGen 变化）后自动停止。
     */
    private void startHeartbeat(final int gen) {
        final long t0 = System.currentTimeMillis();
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (gen != taskGen || !busy) return;   // 已结束/已换代：心跳自然终止
                long sec = (System.currentTimeMillis() - t0) / 1000;
                log("  ... 运行中 " + sec + "s（重打包/签名中，请稍候）");
                handler.postDelayed(this, 5000);
            }
        }, 5000);
    }

    /** 输出到 Download/mhook_dump。 */
    private String exportToMhookDump(File apk) {
        log("正在导出到 Download/mhook_dump..."
                + "（" + (apk.length() / 1024 / 1024) + " MB 拷贝）");
        try {
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            String name = "rpgmv_" + stamp + ".apk";
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive");
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/mhook_dump");
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri != null) {
                    try (FileOutputStream fos = (FileOutputStream) getContentResolver().openOutputStream(uri);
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
                if (out.getParentFile() != null) out.getParentFile().mkdirs();
                try (FileOutputStream fos = new FileOutputStream(out);
                     FileInputStream fis = new FileInputStream(apk)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = fis.read(buf)) != -1) fos.write(buf, 0, n);
                }
                return out.getAbsolutePath();
            }
        } catch (Throwable t) {
            log("输出失败: " + t);
        }
        return null;
    }

    /* -------------------------------------------------------------- 日志 */

    private void log(final String line) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (outLog == null) return;
                logBuf.append(line).append('\n');
                if (logBuf.length() > 8000) logBuf.delete(0, logBuf.length() - 6000);
                outLog.setText(logBuf.toString());
                if (outScroll != null) outScroll.post(new Runnable() {
                    @Override
                    public void run() {
                        outScroll.fullScroll(View.FOCUS_DOWN);
                    }
                });
            }
        });
    }
}
