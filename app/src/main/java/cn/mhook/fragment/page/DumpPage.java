package cn.mhook.fragment.page;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.TypedValue;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.core.content.FileProvider;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import com.arlib.floatingsearchview.FloatingSearchView;
import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.listener.OnItemChildClickListener;
import com.chad.library.adapter.base.listener.OnItemChildLongClickListener;
import com.tamsiree.rxkit.RxActivityTool;
import com.tamsiree.rxkit.RxAppTool;
import com.tamsiree.rxkit.RxFileTool;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import cn.mhook.activity.dump.DumpAdapter;
import cn.mhook.activity.selectapp.SelectActivity;
import cn.mhook.activity.selectapp.SelectAppItem;
import cn.mhook.lidump.LidumpConfig;
import cn.mhook.mhook.R;

import static cn.mhook.mData.mDir;
import static cn.mhook.msu.su.exec;
import static cn.mhook.msu.su.getOutput;
import static cn.mhook.msu.su.set777;

/**
 * 内存分析（内联版）：逻辑与 {@link cn.mhook.activity.dump.DumpActivity} 一致，
 * 只是把界面直接挂在主界面内容区，不再单独开 Activity。
 */
public class DumpPage implements InlinePage {

    private static final int REQ_ADD = 9008;
    private static final int REQ_PICK_SO = 9009;

    private final Activity host;
    private final View root;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<SelectAppItem> datas = new ArrayList<>();

    private DumpAdapter adapter;
    private SwipeRefreshLayout refreshLayout;
    private RecyclerView recyclerView;
    private LidumpConfigDialog activeDialog;
    private String pickPkg;

    /** 页面可见期间每 2 秒刷新卡片结果（分析中/完成/失败） */
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            try {
                if (root == null || !root.isAttachedToWindow()) return;
                if (adapter != null) adapter.notifyDataSetChanged();
                handler.postDelayed(this, 2000);
            } catch (Throwable ignored) {
            }
        }
    };

    @Override
    public void onShow() {
        handler.removeCallbacks(ticker);
        handler.postDelayed(ticker, 1500);
    }

    @Override
    public void onRelease() {
        handler.removeCallbacks(ticker);
        activeDialog = null;
    }

    public static DumpPage create(Activity host, ViewGroup parent) {
        return new DumpPage(host, parent);
    }

    private DumpPage(Activity host, ViewGroup parent) {
        this.host = host;
        this.root = LayoutInflater.from(host).inflate(R.layout.page_dump, parent, false);
        initListView();
        initAddBtn();
    }

    @Override
    public View getView() {
        return root;
    }

    private void initAddBtn() {
        root.findViewById(R.id.btn_add).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Bundle bundle = new Bundle();
                bundle.putString("appType", "all");
                RxActivityTool.skipActivityForResult(host, SelectActivity.class, bundle, REQ_ADD);
            }
        });
    }

    private void initListView() {
        recyclerView = root.findViewById(R.id.config_recycler_view);
        refreshLayout = root.findViewById(R.id.refresh_layout);
        LinearLayoutManager layoutManager = new LinearLayoutManager(host);
        layoutManager.setOrientation(RecyclerView.VERTICAL);
        recyclerView.setLayoutManager(layoutManager);
        refreshLayout.setRefreshing(true);
        refreshLayout.setOnRefreshListener(new SwipeRefreshLayout.OnRefreshListener() {
            @Override
            public void onRefresh() {
                initList("");
            }
        });
        initList("");
        adapter = new DumpAdapter(datas);
        adapter.setEmptyView(LayoutInflater.from(host).inflate(R.layout.view_empty, null));
        adapter.addChildClickViewIds(R.id.appInfoItem);
        adapter.addChildClickViewIds(R.id.item_dump_btn);
        adapter.addChildClickViewIds(R.id.item_cfg_btn);
        adapter.addChildClickViewIds(R.id.item_mode_badge);
        adapter.addChildClickViewIds(R.id.item_result_tv);
        adapter.addChildClickViewIds(R.id.item_dir_btn);
        adapter.addChildClickViewIds(R.id.item_zip_btn);
        adapter.addChildLongClickViewIds(R.id.appInfoItem);
        adapter.setOnItemChildClickListener(new OnItemChildClickListener() {
            @Override
            public void onItemChildClick(@NonNull BaseQuickAdapter a, @NonNull View view, int position) {
                if (position < 0 || position >= datas.size()) {
                    return;
                }
                final String pkg = datas.get(position).getPkg();
                if (view.getId() == R.id.item_dump_btn) {
                    dumpNow(pkg);
                    return;
                }
                if (view.getId() == R.id.item_cfg_btn || view.getId() == R.id.item_mode_badge) {
                    openConfig(pkg);
                    return;
                }
                if (view.getId() == R.id.item_result_tv) {
                    openLogDialog(pkg);
                    return;
                }
                if (view.getId() == R.id.item_dir_btn) {
                    openDumpDir(pkg);
                    return;
                }
                if (view.getId() == R.id.item_zip_btn) {
                    exportZip(pkg);
                    return;
                }
                final boolean on = isDumpOn(pkg);
                new AlertDialog.Builder(host)
                        .setTitle(on ? "关闭动态分析" : "开启动态分析")
                        .setMessage(on ? "关闭后将删除该应用的 dump 开关目录（已动态分析的 dex 也会被移除）"
                                : "开启后重启目标应用即自动动态分析。\n\ndex 文件保存位置：\n/data/mHook/" + pkg + "/dump/")
                        .setNegativeButton("取消", null)
                        .setPositiveButton(on ? "关闭" : "开启", new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface dialog, int which) {
                                if (setDump(pkg, !on)) {
                                    toast(true, on ? "已关闭动态分析"
                                            : "已开启动态分析，dex 保存到 /data/mHook/" + pkg + "/dump/，重启目标应用后生效");
                                } else {
                                    toast(false, "开启失败：内存分析需要 root 权限写入 /data/mHook，当前设备似乎未授予 root");
                                }
                                initList("");
                                dialog.dismiss();
                            }
                        })
                        .create().show();
            }
        });
        adapter.setOnItemChildLongClickListener(new OnItemChildLongClickListener() {
            @Override
            public boolean onItemChildLongClick(@NonNull BaseQuickAdapter a, @NonNull View view, int position) {
                if (position < 0 || position >= datas.size()) {
                    return false;
                }
                final String pkg = datas.get(position).getPkg();
                new AlertDialog.Builder(host)
                        .setTitle("提示")
                        .setMessage("确定要移除该应用吗？")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("确定", new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface dialog, int which) {
                                RxFileTool.deleteDir(mDir + pkg + "/dump/");
                                initList("");
                                dialog.dismiss();
                            }
                        })
                        .create().show();
                return true;
            }
        });
        recyclerView.setAdapter(adapter);

        FloatingSearchView search = root.findViewById(R.id.floating_search_view);
        search.setOnQueryChangeListener(new FloatingSearchView.OnQueryChangeListener() {
            @Override
            public void onSearchTextChanged(String oldQuery, String newQuery) {
                initList(newQuery);
            }
        });
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_ADD && resultCode == Activity.RESULT_OK && data != null) {
            String pkg = data.getStringExtra("pkg");
            if (setDump(pkg, true)) {
                toast(true, "已开启动态分析，重启目标应用后生效");
            } else {
                toast(false, "添加失败：内存分析需要 root 权限写入 /data/mHook，当前设备似乎未授予 root");
            }
            initList("");
            return;
        }
        if (requestCode == REQ_PICK_SO && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            handlePickedSo(data.getData());
        }
    }

    /** 打开原生脱壳配置弹窗 */
    private void openConfig(final String pkg) {
        activeDialog = new LidumpConfigDialog(host, pkg, new LidumpConfigDialog.Listener() {
            @Override public void onSaved(boolean analyzeNow) {
                if (analyzeNow) {
                    if (isAppRunning(pkg)) {
                        triggerAnalyze(pkg);
                        toast(true, "配置已保存，已触发分析");
                        handler.postDelayed(new Runnable() {
                            @Override public void run() { initList(""); }
                        }, 1500);
                    } else {
                        toast(true, "配置已保存，启动目标应用后生效");
                        initList("");
                    }
                } else {
                    toast(true, "配置已保存");
                    initList("");
                }
            }

            @Override public void onPickInject() {
                pickPkg = pkg;
                pickSoFile();
            }

            @Override public void onShowLog() {
                openLogDialog(pkg);
            }
        });
        activeDialog.show();
    }

    /** 文件选择器选 so → 拷贝到应用缓存 → su 拷到目标可读目录 */
    private void pickSoFile() {
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("*/*");
            i.addCategory(Intent.CATEGORY_OPENABLE);
            host.startActivityForResult(Intent.createChooser(i, "选择 so 文件"), REQ_PICK_SO);
        } catch (Throwable t) {
            toast(false, "未找到可用的文件选择器");
        }
    }

    private void handlePickedSo(final Uri uri) {
        final String pkg = pickPkg != null ? pickPkg : (activeDialog != null ? activeDialog.getPkg() : null);
        if (pkg == null) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                String err = null;
                String finalPath = null;
                try {
                    String name = "libinject.so";
                    try (Cursor c = host.getContentResolver().query(uri, null, null, null, null)) {
                        if (c != null && c.moveToFirst()) {
                            int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                            if (idx >= 0) {
                                String n = c.getString(idx);
                                if (n != null && !n.isEmpty()) name = n;
                            }
                        }
                    }
                    name = name.replace('/', '_').replace("\\", "_");
                    if (!name.endsWith(".so")) {
                        err = "请选择 .so 文件";
                    } else {
                        File cacheDir = new File(host.getCacheDir(), "lidump_pick");
                        cacheDir.mkdirs();
                        File cache = new File(cacheDir, name);
                        try (java.io.InputStream in = host.getContentResolver().openInputStream(uri);
                             java.io.FileOutputStream fo = new java.io.FileOutputStream(cache)) {
                            if (in == null) throw new java.io.IOException("无法读取所选文件");
                            byte[] buf = new byte[65536];
                            int r;
                            while ((r = in.read(buf)) > 0) fo.write(buf, 0, r);
                        }
                        String injectDir = mDir + pkg + "/inject";
                        String dst = injectDir + "/" + name;
                        exec("mkdir -p '" + quote(injectDir) + "' && chmod 777 '" + quote(injectDir)
                                + "' && cp '" + quote(cache.getAbsolutePath()) + "' '" + quote(dst)
                                + "' && chmod 644 '" + quote(dst) + "'");
                        if (new File(dst).exists()) finalPath = dst;
                        else err = "拷贝失败：需要 root 权限写入 /data/mHook";
                    }
                } catch (Throwable t) {
                    err = "读取文件失败：" + t.getMessage();
                }
                final String fe = err;
                final String fp = finalPath;
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (fe != null) {
                            toast(false, fe);
                        } else if (activeDialog != null && fp != null) {
                            activeDialog.setInjectPath(fp);
                            toast(true, "已选择 so，保存后生效");
                        }
                    }
                });
            }
        }).start();
    }

    /** 查看原生日志：li/lidump_log.txt 尾部 + result.json */
    private void openLogDialog(String pkg) {
        File li = new File(mDir + pkg + "/dump/li");
        StringBuilder sb = new StringBuilder();
        File log = new File(li, "lidump_log.txt");
        if (log.exists()) {
            try {
                long len = log.length();
                int max = 64 * 1024;
                byte[] b = new byte[(int) Math.min(len, max)];
                java.io.RandomAccessFile raf = new java.io.RandomAccessFile(log, "r");
                try {
                    raf.seek(Math.max(0, len - b.length));
                    raf.readFully(b);
                } finally {
                    raf.close();
                }
                sb.append(new String(b, "UTF-8"));
            } catch (Throwable t) {
                sb.append("读取日志失败：").append(t);
            }
        } else {
            sb.append("暂无原生日志（先选择原生模式并执行一次分析）");
        }
        File rf = new File(li, "result.json");
        if (rf.exists()) {
            try {
                byte[] b = new byte[(int) Math.min(rf.length(), 8192)];
                try (java.io.FileInputStream in = new java.io.FileInputStream(rf)) {
                    int off = 0, r;
                    while (off < b.length && (r = in.read(b, off, b.length - off)) > 0) off += r;
                }
                sb.append("\n\n--- result.json ---\n").append(new String(b, "UTF-8"));
            } catch (Throwable ignored) {
            }
        }
        final String text = sb.toString();
        android.widget.TextView tv = new android.widget.TextView(host);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setTextColor(host.getResources().getColor(R.color.md_text_primary));
        tv.setLineSpacing(2f, 1f);
        tv.setTextIsSelectable(true);
        int pad = (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 16,
                host.getResources().getDisplayMetrics());
        tv.setPadding(pad, pad, pad, pad);
        android.widget.ScrollView sv = new android.widget.ScrollView(host);
        sv.addView(tv);
        new AlertDialog.Builder(host)
                .setTitle("原生日志 · " + pkg)
                .setView(sv)
                .setNeutralButton("复制日志", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        try {
                            ClipboardManager cm = (ClipboardManager) host.getSystemService(Activity.CLIPBOARD_SERVICE);
                            cm.setPrimaryClip(ClipData.newPlainText("lidump_log", text));
                            toast(true, "日志已复制");
                        } catch (Throwable ignored) {
                        }
                    }
                })
                .setPositiveButton("关闭", null)
                .show();
    }

    private static String quote(String s) {
        return s == null ? "" : s.replace("'", "'\\''");
    }

    private void toast(boolean ok, String msg) {
        try {
            if (ok) {
                cn.mhook.widget.GlassToast.success(host, msg);
            } else {
                cn.mhook.widget.GlassToast.warning(host, msg);
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean isDumpOn(String pkg) {
        return new File(mDir + pkg + "/dump").exists();
    }

    /** 立即分析：原生模式写 lidump_now，标准模式写 dump_now。 */
    private void dumpNow(String pkg) {
        if (!isAppRunning(pkg)) {
            toast(false, "目标应用未运行，请先启动 " + pkg);
            return;
        }
        if (!isDumpOn(pkg)) {
            toast(false, "请先开启该应用的动态分析");
            return;
        }
        triggerAnalyze(pkg);
        toast(true, "已触发分析，稍候自动刷新");
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                initList("");
            }
        }, 2500);
    }

    private void triggerAnalyze(String pkg) {
        File dump = new File(mDir + pkg + "/dump");
        File cfgFile = new File(dump, LidumpConfig.FILE_NAME);
        LidumpConfig cfg = cfgFile.exists() ? LidumpConfig.read(cfgFile) : null;
        String base = dump.getAbsolutePath();
        if (cfg != null && cfg.isNative()) {
            String li = base + "/li";
            String marker = base + "/" + LidumpConfig.MARKER_NAME;
            exec("mkdir -p '" + quote(li) + "' && chmod 777 '" + quote(li)
                    + "' && rm -f '" + quote(li + "/result.json") + "'"
                    + " && echo 1 > '" + quote(marker) + "' && chmod 666 '" + quote(marker) + "'");
        } else {
            exec("mkdir -p '" + quote(base) + "' && chmod 777 '" + quote(base)
                    + "' && echo 1 > '" + quote(base + "/dump_now") + "'");
        }
    }

    /** 打开分析目录：root 复制到 /sdcard/mHookDump/<pkg>/dump，再尝试用文件管理器打开。 */
    private void openDumpDir(final String pkg) {
        final File src = new File(mDir + pkg + "/dump");
        if (!src.exists()) {
            toast(false, "该应用分析目录不存在");
            return;
        }
        final File dst = new File(Environment.getExternalStorageDirectory(), "mHookDump/" + pkg + "/dump");
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok;
                try {
                    exec("rm -rf '" + dst.getAbsolutePath() + "'; mkdir -p '" + dst.getParentFile().getAbsolutePath()
                            + "'; cp -r '" + src.getAbsolutePath() + "' '" + dst.getAbsolutePath()
                            + "'; chmod -R 777 '" + dst.getAbsolutePath() + "'");
                    String cnt = getOutput("ls -A '" + dst.getAbsolutePath() + "' 2>/dev/null | wc -l");
                    ok = cnt != null && !cnt.trim().isEmpty() && !"0".equals(cnt.trim());
                } catch (Throwable t) {
                    ok = false;
                }
                final boolean result = ok;
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!result) {
                            toast(false, "导出失败：非 root 或目录为空");
                            return;
                        }
                        openDirIntent(pkg, dst);
                    }
                });
            }
        }).start();
    }

    /** 打包产物为 zip 导出到 Download/mhook_dump/<pkg>_dump_<时间戳>.zip。 */
    private void exportZip(final String pkg) {
        final File src = new File(mDir + pkg + "/dump");
        if (!src.exists()) {
            toast(false, "该应用分析目录不存在");
            return;
        }
        toast(true, "正在打包导出...");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    File cacheDir = new File(host.getCacheDir(), "export_" + pkg);
                    exec("rm -rf '" + cacheDir.getAbsolutePath() + "'; mkdir -p '" + cacheDir.getAbsolutePath()
                            + "'; cp -r '" + src.getAbsolutePath() + "/.' '" + cacheDir.getAbsolutePath()
                            + "'; chmod -R 777 '" + cacheDir.getAbsolutePath() + "'");
                    List<File> all = new ArrayList<>();
                    collectFiles(cacheDir, all);
                    if (all.isEmpty()) {
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                toast(false, "导出失败：分析目录为空或非 root");
                            }
                        });
                        return;
                    }
                    String stamp = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                            .format(new java.util.Date());
                    File outDir = new File(Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS), "mhook_dump");
                    if (!outDir.exists()) {
                        outDir.mkdirs();
                    }
                    final File zip = new File(outDir, pkg + "_dump_" + stamp + ".zip");
                    java.util.zip.ZipOutputStream zos =
                            new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(zip));
                    try {
                        byte[] buf = new byte[65536];
                        String prefix = cacheDir.getAbsolutePath() + File.separator;
                        for (File f : all) {
                            String entryName = f.getAbsolutePath().substring(prefix.length())
                                    .replace(File.separatorChar, '/');
                            zos.putNextEntry(new java.util.zip.ZipEntry(entryName));
                            java.io.FileInputStream in = new java.io.FileInputStream(f);
                            try {
                                int n;
                                while ((n = in.read(buf)) != -1) {
                                    zos.write(buf, 0, n);
                                }
                            } finally {
                                in.close();
                            }
                            zos.closeEntry();
                        }
                    } finally {
                        zos.close();
                    }
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            toast(true, "已导出：" + zip.getAbsolutePath());
                        }
                    });
                } catch (Throwable t) {
                    final String err = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            toast(false, "导出失败：" + err);
                        }
                    });
                }
            }
        }).start();
    }

    private static void collectFiles(File dir, List<File> out) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (f.isDirectory()) {
                collectFiles(f, out);
            } else {
                out.add(f);
            }
        }
    }

    private void openDirIntent(String pkg, File dir) {
        String rel = "mHookDump/" + pkg + "/dump";
        Uri docUri = android.provider.DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents", "primary:" + rel);
        Intent vi = new Intent(Intent.ACTION_VIEW);
        vi.setDataAndType(docUri, android.provider.DocumentsContract.Document.MIME_TYPE_DIR);
        vi.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        // 优先系统文件管理器 DocumentsUI：部分设备装了 MT 管理器等，会抢走目录 MIME 并当文本打开
        String[] fmPkgs = { "com.google.android.documentsui", "com.android.documentsui",
                "com.android.fileexplorer", "com.huawei.filemanager", "com.miui.fileexplorer" };
        for (String p : fmPkgs) {
            try {
                Intent ei = new Intent(vi);
                ei.setPackage(p);
                if (ei.resolveActivity(host.getPackageManager()) != null) {
                    host.startActivity(ei);
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
        // 退而求其次：让用户自己挑文件管理器
        try {
            host.startActivity(Intent.createChooser(vi, "选择文件管理器打开目录"));
            return;
        } catch (Throwable ignored) {
        }
        try {
            Uri fp = FileProvider.getUriForFile(host, host.getPackageName() + ".fileProvider", dir);
            Intent i2 = new Intent(Intent.ACTION_VIEW);
            i2.setDataAndType(fp, "resource/folder");
            i2.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            if (i2.resolveActivity(host.getPackageManager()) != null) {
                host.startActivity(i2);
                return;
            }
        } catch (Throwable ignored) {
        }
        try {
            ClipboardManager cm = (ClipboardManager) host.getSystemService(Activity.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("mHookDump", dir.getAbsolutePath()));
        } catch (Throwable ignored) {
        }
        toast(false, "未找到可打开目录的文件管理器，路径已复制到剪贴板：" + dir.getAbsolutePath());
    }

    private boolean isAppRunning(String pkg) {
        try {
            return cn.mhook.msu.su.hasProcess(pkg);
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean setDump(String pkg, boolean on) {
        String dir = mDir + pkg + "/dump";
        if (on) {
            exec("mkdir -p '" + dir + "' && chmod 777 '" + dir + "'");
            new File(dir).mkdirs();
        } else {
            RxFileTool.deleteDir(dir);
        }
        try {
            set777();
        } catch (Throwable ignored) {
        }
        return new File(dir).exists();
    }

    private void initList(final String query) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                // 后台线程未捕获异常会直接杀掉进程（表现为闪退），这里全包住：
                // 无 root 时 /data/mHook 不可读、包名查不到应用名都属于预期情况。
                final List<SelectAppItem> found = new ArrayList<>();
                try {
                    List<File> fileList = cn.mhook.mData.listDir(mDir);
                    if (fileList != null) {
                        for (File file : fileList) {
                            String filePath = file.getPath();
                            if (!RxFileTool.fileExists(filePath + "/dump")) {
                                continue;
                            }
                            String pkg = file.getName();
                            String appName;
                            try {
                                appName = RxAppTool.getAppName(host, pkg);
                            } catch (Throwable t) {
                                appName = pkg;
                            }
                            if (appName == null) {
                                appName = pkg;
                            }
                            if (pkg.contains(query) || appName.contains(query)) {
                                String ver;
                                try {
                                    ver = RxAppTool.getAppVersionName(host, pkg);
                                } catch (Throwable t) {
                                    ver = "";
                                }
                                found.add(new SelectAppItem(pkg, ver == null ? "" : ver, appName, false));
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        datas.clear();
                        datas.addAll(found);
                        if (adapter != null) {
                            adapter.notifyDataSetChanged();
                        }
                        if (refreshLayout != null) {
                            refreshLayout.setRefreshing(false);
                        }
                    }
                });
            }
        }).start();
    }
}
