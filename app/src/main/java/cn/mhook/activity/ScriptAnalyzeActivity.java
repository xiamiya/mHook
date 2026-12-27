package cn.mhook.activity;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.zip.Deflater;

import cn.mhook.analyze.SelfExtractScriptAnalyzer;
import cn.mhook.analyze.SelfExtractScriptPacker;
import cn.mhook.mhook.R;
import cn.mhook.widget.GlassToast;

/**
 * 脚本自解压分析 + 回写。
 *
 * <p>流程：选文件 → 分析（解析 sh 自解压加载器，还原内层二进制）→
 * 编辑内层（十六进制） / 替换内层 / 编辑脚本头 → 打包为 sh（回写 Download/mhook_dump）。
 */
public class ScriptAnalyzeActivity extends Activity {

    private static final int REQ_FILE = 9101;
    private static final int REQ_INNER = 9103;
    private static final int REQ_HEX = 9104;
    private static final int REQ_HDR = 9105;

    private TextView fileInfo, tvLog, btnEditInner, btnReplaceInner, btnEditHeader, btnPack, btnHexOuter;
    private android.widget.ScrollView scrollView;
    private Uri fileUri;
    private final Handler handler = new Handler();
    private boolean running;
    private final StringBuilder fullLog = new StringBuilder();

    /** 原始 sh 的工作副本（打包模板）。 */
    private File templateSh;
    /** 内层二进制（可编辑、可替换）。 */
    private File innerFile;
    /** 脚本头覆盖（用户改过才有值）。 */
    private String headerOverride;
    private SelfExtractScriptPacker.Info packerInfo;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_script_analyze);
        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        ensureStoragePermission();

        fileInfo = findViewById(R.id.file_info);
        tvLog = findViewById(R.id.tv_log);
        scrollView = findViewById(R.id.scroll_log);
        TextView btnChoose = findViewById(R.id.btn_choose);
        TextView btnStart = findViewById(R.id.btn_start);
        btnEditInner = findViewById(R.id.btn_edit_inner);
        btnReplaceInner = findViewById(R.id.btn_replace_inner);
        btnEditHeader = findViewById(R.id.btn_edit_header);
        btnHexOuter = findViewById(R.id.btn_hex_outer);
        btnPack = findViewById(R.id.btn_pack);

        btnChoose.setOnClickListener(v -> pickFile(REQ_FILE, "*/*"));
        btnStart.setOnClickListener(v -> {
            if (running) { GlassToast.error(this, "正在分析中"); return; }
            if (fileUri == null) { GlassToast.error(this, "请先选择文件"); return; }
            startAnalyze();
        });
        btnEditInner.setOnClickListener(v -> openHexEditor());
        btnReplaceInner.setOnClickListener(v -> pickFile(REQ_INNER, "*/*"));
        btnEditHeader.setOnClickListener(v -> editHeader());
        btnHexOuter.setOnClickListener(v -> openOuterHex());
        btnPack.setOnClickListener(v -> doPack());
        setActionsEnabled(false);
    }

    private void pickFile(int req, String mime) {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType(mime);
            startActivityForResult(i, req);
        } catch (Throwable t) {
            try {
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType(mime);
                startActivityForResult(i, req);
            } catch (Throwable t2) {
                GlassToast.warning(this, "无法打开文件选择器");
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        if (requestCode == REQ_FILE) {
            fileUri = data.getData();
            if (fileUri != null) {
                fileInfo.setText("文件：" + fileUri.getLastPathSegment());
                appendLog("已选择：" + fileUri.getLastPathSegment());
                headerOverride = null;
                setActionsEnabled(false);
            }
        } else if (requestCode == REQ_INNER) {
            Uri u = data.getData();
            if (u == null || innerFile == null) return;
            new Thread(() -> {
                try {
                    copyUri(u, innerFile);
                    appendLog("已替换内层：" + u.getLastPathSegment() + " (" + fmtSize(innerFile.length()) + ")");
                    runOnUiThread(() -> GlassToast.success(this, "内层已替换，可打包"));
                } catch (Throwable t) {
                    appendLog("替换内层失败");
                }
            }).start();
        } else if (requestCode == REQ_HEX) {
            appendLog("内层已保存修改：" + (innerFile != null ? fmtSize(innerFile.length()) : "?"));
            GlassToast.success(this, "内层修改已保存，可打包");
        } else if (requestCode == REQ_HDR) {
            String t = data.getStringExtra(TextEditorActivity.EXTRA_RESULT);
            if (t != null) {
                headerOverride = t;
                appendLog("脚本头已修改（" + t.split("\n", -1).length + " 行，"
                        + t.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + " 字节），打包时 tail -n +N 自动校正");
                GlassToast.success(this, "脚本头已更新");
            }
        }
    }

    private void ensureStoragePermission() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (!Environment.isExternalStorageManager()) {
                    try {
                        Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                        i.setData(Uri.parse("package:" + getPackageName()));
                        startActivity(i);
                    } catch (Throwable t) {
                        startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                    }
                }
            } else if (Build.VERSION.SDK_INT >= 23) {
                if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{android.Manifest.permission.READ_EXTERNAL_STORAGE}, 9102);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void setActionsEnabled(boolean on) {
        int[] ids = {R.id.btn_edit_inner, R.id.btn_replace_inner, R.id.btn_edit_header,
                R.id.btn_hex_outer, R.id.btn_pack};
        for (int id : ids) {
            View v = findViewById(id);
            if (v != null) {
                v.setEnabled(on);
                v.setAlpha(on ? 1f : 0.4f);
            }
        }
    }

    // ==================== 分析 ====================

    private void startAnalyze() {
        running = true;
        appendLog("==== 开始分析 ====");
        new Thread(() -> {
            try {
                File work = new File(getCacheDir(), "script_analyze");
                if (!work.exists()) work.mkdirs();
                templateSh = new File(work, "template.sh");
                if (!copyUri(fileUri, templateSh)) {
                    appendLog("读取文件失败");
                    return;
                }
                appendLog("文件：" + templateSh.getName() + " (" + fmtSize(templateSh.length()) + ")");

                File outDir = new File(work, "out");
                SelfExtractScriptAnalyzer.Result r = SelfExtractScriptAnalyzer.analyze(
                        templateSh, outDir, s -> appendLog(s));

                for (String ln : (r.report == null ? "(无结果)" : r.report).split("\n")) appendLog(ln);

                // 保留内层到稳定路径，供编辑/打包
                if (r.innerPayload != null && r.innerPayload.exists()) {
                    innerFile = new File(work, "inner.bin");
                    copyFile(r.innerPayload, innerFile);
                    headerOverride = null;
                    packerInfo = SelfExtractScriptPacker.inspect(templateSh);
                    appendLog("内层已就绪：" + fmtSize(innerFile.length()) + "（可十六进制编辑后回写）");
                    runOnUiThread(() -> setActionsEnabled(true));
                } else {
                    appendLog("未还原出内层载荷（可能不是自解压 sh）；可直接编辑脚本头后打包");
                    packerInfo = SelfExtractScriptPacker.inspect(templateSh);
                    runOnUiThread(() -> {
                        btnEditHeader.setEnabled(true);
                        btnEditHeader.setAlpha(1f);
                        if (packerInfo.payloadOffset > 0) {
                            btnPack.setEnabled(true);
                            btnPack.setAlpha(1f);
                        }
                    });
                }

                // 导出内层到 Download（便于外部查看）
                if (innerFile != null && innerFile.exists()) {
                    try {
                        File dl = new File(Environment.getExternalStoragePublicDirectory(
                                Environment.DIRECTORY_DOWNLOADS), "mhook_dump");
                        if (!dl.exists()) dl.mkdirs();
                        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());
                        File exported = new File(dl, "script_inner_" + stamp + ".bin");
                        copyFile(innerFile, exported);
                        appendLog("已导出内层：" + exported.getAbsolutePath());
                    } catch (Throwable t) {
                        appendLog("导出失败：" + t);
                    }
                }
                runOnUiThread(() -> GlassToast.success(this, "分析完成"));
            } catch (Throwable t) {
                appendLog("发生错误，任务已中止");
                try {
                    android.util.Log.e("mhook.internal", String.valueOf(t), t);
                } catch (Throwable ignored) {
                }
            } finally {
                running = false;
            }
        }).start();
    }

    // ==================== 编辑内层 / 脚本头 ====================

    private void openHexEditor() {
        if (innerFile == null || !innerFile.exists()) {
            GlassToast.warning(this, "请先分析出内层载荷");
            return;
        }
        Intent i = new Intent(this, HexEditorActivity.class);
        i.putExtra(HexEditorActivity.EXTRA_PATH, innerFile.getAbsolutePath());
        i.putExtra(HexEditorActivity.EXTRA_TITLE, "编辑内层二进制");
        startActivityForResult(i, REQ_HEX);
    }

    private void editHeader() {
        if (templateSh == null || !templateSh.exists()) {
            GlassToast.warning(this, "请先分析");
            return;
        }
        String cur = headerOverride;
        if (cur == null) {
            try {
                SelfExtractScriptPacker.Info info = SelfExtractScriptPacker.inspect(templateSh);
                cur = info.headerText == null ? "" : info.headerText;
            } catch (Throwable t) {
                cur = "";
            }
        }
        Intent i = new Intent(this, TextEditorActivity.class);
        i.putExtra(TextEditorActivity.EXTRA_TEXT, cur);
        i.putExtra(TextEditorActivity.EXTRA_TITLE, "编辑外层脚本");
        startActivityForResult(i, REQ_HDR);
    }

    /** 直接以十六进制打开外层 sh（头部与载荷一起看/改）。 */
    private void openOuterHex() {
        if (templateSh == null || !templateSh.exists()) {
            GlassToast.warning(this, "请先分析");
            return;
        }
        Intent i = new Intent(this, HexEditorActivity.class);
        i.putExtra(HexEditorActivity.EXTRA_PATH, templateSh.getAbsolutePath());
        i.putExtra(HexEditorActivity.EXTRA_TITLE, "外层 sh（十六进制）");
        startActivity(i);
    }

    // ==================== 打包 ====================

    private void doPack() {
        if (templateSh == null || !templateSh.exists()) {
            GlassToast.warning(this, "请先分析");
            return;
        }
        if (running) { GlassToast.error(this, "正在处理中"); return; }
        running = true;
        btnPack.setEnabled(false);
        appendLog("==== 开始打包 ====");
        new Thread(() -> {
            try {
                byte[] payload = null;
                if (innerFile != null && innerFile.exists()) {
                    payload = readAll(innerFile);
                    appendLog("内层载荷：" + fmtSize(payload.length));
                } else {
                    appendLog("无内层载荷，按原载荷回写");
                }
                File dl = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS), "mhook_dump");
                if (!dl.exists()) dl.mkdirs();
                String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());
                File out = new File(dl, "packed_" + stamp + ".sh");

                SelfExtractScriptPacker.Result pr = SelfExtractScriptPacker.packToFile(
                        templateSh, headerOverride, payload, out, Deflater.DEFAULT_COMPRESSION);
                for (String ln : pr.log.split("\n")) appendLog(ln);

                if (pr.ok) {
                    final String p = out.getAbsolutePath();
                    appendLog("✅ 打包成功：" + p);
                    runOnUiThread(() -> GlassToast.success(this, "打包完成：packed_" + stamp + ".sh"));
                } else {
                    runOnUiThread(() -> GlassToast.error(this, "打包失败"));
                }
            } catch (Throwable t) {
                appendLog("打包异常：" + t);
            } finally {
                running = false;
                runOnUiThread(() -> btnPack.setEnabled(true));
            }
        }).start();
    }

    // ==================== 工具 ====================

    private boolean copyUri(Uri uri, File dst) {
        try (InputStream in = getContentResolver().openInputStream(uri);
             FileOutputStream fos = new FileOutputStream(dst)) {
            if (in == null) return false;
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) fos.write(buf, 0, n);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private void copyFile(File src, File dst) throws Exception {
        try (InputStream in = new FileInputStream(src);
             FileOutputStream fos = new FileOutputStream(dst)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) != -1) fos.write(buf, 0, n);
        }
    }

    private static byte[] readAll(File f) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.min(f.length(), 1 << 24));
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private static String fmtSize(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(java.util.Locale.US, "%.1f KB", n / 1024.0);
        return String.format(java.util.Locale.US, "%.2f MB", n / 1024.0 / 1024.0);
    }

    private void appendLog(final String s) {
        if (s == null) return;
        handler.post(() -> {
            fullLog.append(s).append('\n');
            String text = fullLog.toString();
            if (text.length() > 60000) {
                text = "…（前面日志已省略）\n" + text.substring(text.length() - 60000);
            }
            tvLog.setText(text);
            scrollView.post(() -> scrollView.fullScroll(View.FOCUS_DOWN));
        });
    }
}
