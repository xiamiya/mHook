package cn.mhook.activity;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.text.InputType;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

import cn.mhook.mhook.R;
import cn.mhook.widget.GlassToast;

/**
 * 通用十六进制编辑器：查看 / 查找 / 替换 / 按行修改 / 撤销 / 保存。
 *
 * <p>用于在 mHook 内直接修改自解压脚本「内层二进制」（如改 ELF 里的 URL、IP、字符串常量），
 * 保存后再由 {@code ScriptAnalyzeActivity} 回写打包成 .sh。
 *
 * <p>长度不可变：按行编辑最多写满该行；替换内容不得长于原内容（不足补 0x00）。
 * 这样所有偏移保持不变，避免破坏 ELF 结构。
 */
public class HexEditorActivity extends Activity {

    public static final String EXTRA_PATH = "hex_path";
    public static final String EXTRA_TITLE = "hex_title";

    /** 每行显示/编辑的字节数（手机宽度下 8 字节排版稳定）。 */
    private static final int BPF = 8;
    private static final long MAX_LOAD = 128L * 1024 * 1024;
    private static final int MAX_MATCHES = 20000;
    private static final int HL_COLOR = 0x66FFC107;

    private File file;
    private byte[] data;

    private RecyclerView rv;
    private TextView tvInfo, tvStatus, btnMode;
    private EditText etQuery;
    private boolean hexMode = false;

    private final List<Integer> matches = new ArrayList<>();
    private int matchIdx = -1;
    private byte[] lastPattern;
    private int hlStart = -1, hlEnd = -1;

    private static class UndoOp {
        final int off;
        final byte[] before;
        UndoOp(int off, byte[] before) { this.off = off; this.before = before; }
    }
    private final Deque<UndoOp> undoStack = new ArrayDeque<>();
    private boolean dirty = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_hex_editor);
        findViewById(R.id.btn_back).setOnClickListener(v -> confirmExit());

        tvInfo = findViewById(R.id.tv_info);
        tvStatus = findViewById(R.id.tv_status);
        btnMode = findViewById(R.id.btn_mode);
        etQuery = findViewById(R.id.et_query);
        rv = findViewById(R.id.rv_hex);

        String path = getIntent().getStringExtra(EXTRA_PATH);
        String title = getIntent().getStringExtra(EXTRA_TITLE);
        if (title != null && !title.isEmpty()) {
            ((TextView) findViewById(R.id.tv_title)).setText(title);
        }
        if (path == null) {
            GlassToast.error(this, "未指定文件");
            finish();
            return;
        }
        file = new File(path);
        if (!load()) return;

        rv.setLayoutManager(new LinearLayoutManager(this));
        rv.setAdapter(new HexAdapter());
        rv.setItemAnimator(null);

        btnMode.setOnClickListener(v -> {
            hexMode = !hexMode;
            btnMode.setText(hexMode ? "HEX" : "文本");
            etQuery.setInputType(hexMode
                    ? InputType.TYPE_CLASS_TEXT
                    : InputType.TYPE_CLASS_TEXT);
            etQuery.setHint(hexMode ? "如 68 74 74 70 或 68747470" : "要查找的文本");
            tvStatus.setText(hexMode ? "当前：十六进制模式（空格可省略）" : "当前：文本模式（UTF-8）");
        });
        findViewById(R.id.btn_search).setOnClickListener(v -> doSearch());
        findViewById(R.id.btn_next).setOnClickListener(v -> nextMatch());
        findViewById(R.id.btn_replace).setOnClickListener(v -> showReplaceDialog());
        findViewById(R.id.btn_goto).setOnClickListener(v -> showGotoDialog());
        findViewById(R.id.btn_undo).setOnClickListener(v -> doUndo());
        findViewById(R.id.btn_save).setOnClickListener(v -> doSave());

        tvInfo.setText("文件：" + file.getName() + "   大小：" + fmt(data.length)
                + "   (" + String.format(Locale.US, "%,d", data.length) + " 字节)");
    }

    // ==================== 载入 / 保存 ====================

    private boolean load() {
        try {
            if (!file.exists()) { GlassToast.error(this, "文件不存在"); finish(); return false; }
            if (file.length() > MAX_LOAD) {
                GlassToast.error(this, "文件过大（>" + (MAX_LOAD / 1024 / 1024) + "MB），暂不支持编辑");
                finish();
                return false;
            }
            data = new byte[(int) file.length()];
            try (FileInputStream in = new FileInputStream(file)) {
                int off = 0, n;
                while (off < data.length && (n = in.read(data, off, data.length - off)) > 0) off += n;
            }
            return true;
        } catch (Throwable t) {
            GlassToast.error(this, "读取失败");
            finish();
            return false;
        }
    }

    private void doSave() {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
            out.flush();
        } catch (Throwable t) {
            GlassToast.error(this, "保存失败：" + t.getMessage());
            return;
        }
        dirty = false;
        GlassToast.success(this, "已保存：" + file.getName());
        setResult(RESULT_OK);
        finish();
    }

    private void confirmExit() {
        if (!dirty) { finish(); return; }
        new AlertDialog.Builder(this)
                .setTitle("放弃修改？")
                .setMessage("有未保存的修改，退出将丢弃。")
                .setPositiveButton("放弃退出", (d, w) -> finish())
                .setNegativeButton("继续编辑", null)
                .show();
    }

    @Override
    public void onBackPressed() {
        confirmExit();
    }

    // ==================== 查找 / 替换 / 跳转 ====================

    private void doSearch() {
        String q = etQuery.getText().toString().trim();
        matches.clear();
        matchIdx = -1;
        hlStart = hlEnd = -1;
        if (q.isEmpty()) { status("请输入查找内容"); return; }
        byte[] pat = hexMode ? parseHex(q) : q.getBytes(StandardCharsets.UTF_8);
        if (pat == null || pat.length == 0) { status("查找内容无效"); return; }
        lastPattern = pat;

        int from = 0;
        while (true) {
            int i = indexOf(data, pat, from);
            if (i < 0) break;
            matches.add(i);
            from = i + 1;
            if (matches.size() >= MAX_MATCHES) break;
        }
        if (matches.isEmpty()) {
            status("未找到匹配（" + (hexMode ? "HEX" : "文本") + "：" + q + "）");
            adapterNotify();
            return;
        }
        status("找到 " + matches.size() + " 处匹配");
        showMatch(0);
    }

    private void nextMatch() {
        if (matches.isEmpty()) { doSearch(); return; }
        showMatch((matchIdx + 1) % matches.size());
    }

    private void showMatch(int idx) {
        matchIdx = idx;
        int off = matches.get(idx);
        hlStart = off;
        hlEnd = Math.min(data.length, off + Math.max(1, lastPattern == null ? 1 : lastPattern.length));
        adapterNotify();
        scrollToOffset(off);
        status("匹配 " + (idx + 1) + "/" + matches.size()
                + "  @ 0x" + Integer.toHexString(off) + " (行 " + (off / BPF + 1) + ")");
    }

    private void showReplaceDialog() {
        final String q = etQuery.getText().toString().trim();
        if (q.isEmpty()) { status("请先输入要替换的内容并查找"); return; }
        final byte[] pat = hexMode ? parseHex(q) : q.getBytes(StandardCharsets.UTF_8);
        if (pat == null || pat.length == 0) { status("查找内容无效"); return; }
        lastPattern = pat;
        if (matches.isEmpty()) doSearch();
        if (matches.isEmpty()) { status("未找到可替换的内容"); return; }

        final EditText et = new EditText(this);
        et.setTextColor(0xFF222222);
        et.setHint(hexMode ? "十六进制，如 68 74 74 70" : "替换为（不得长于原内容）");
        et.setSingleLine(true);
        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(16), dp(8), dp(16), 0);
        box.addView(et, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(this)
                .setTitle("替换 " + matches.size() + " 处")
                .setView(box)
                .setPositiveButton("全部替换", (d, w) -> {
                    String repStr = et.getText().toString().trim();
                    byte[] rep = hexMode ? parseHex(repStr) : repStr.getBytes(StandardCharsets.UTF_8);
                    if (rep == null) { status("替换内容格式无效（HEX 需为偶数字节）"); return; }
                    if (rep.length > pat.length) {
                        status("替换内容较长（" + rep.length + " > " + pat.length + "），会破坏偏移，已取消");
                        return;
                    }
                    int cnt = 0;
                    for (int off : matches) {
                        byte[] before = new byte[pat.length];
                        System.arraycopy(data, off, before, 0, pat.length);
                        undoStack.push(new UndoOp(off, before));
                        System.arraycopy(rep, 0, data, off, rep.length);
                        for (int k = rep.length; k < pat.length; k++) data[off + k] = 0;
                        cnt++;
                    }
                    dirty = true;
                    hlStart = matches.get(0);
                    hlEnd = matches.get(0) + pat.length;
                    adapterNotify();
                    scrollToOffset(matches.get(0));
                    status("已替换 " + cnt + " 处（可撤销）");
                    GlassToast.success(this, "已替换 " + cnt + " 处");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showGotoDialog() {
        final EditText et = new EditText(this);
        et.setTextColor(0xFF222222);
        et.setHint("偏移，如 0x1a2b 或 6699");
        et.setSingleLine(true);
        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(16), dp(8), dp(16), 0);
        box.addView(et, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(this)
                .setTitle("跳转到偏移")
                .setView(box)
                .setPositiveButton("跳转", (d, w) -> {
                    String s = et.getText().toString().trim();
                    Integer off = parseOffset(s);
                    if (off == null || off < 0 || off >= data.length) { status("偏移无效"); return; }
                    hlStart = off;
                    hlEnd = Math.min(data.length, off + 16);
                    adapterNotify();
                    scrollToOffset(off);
                    status("已跳转 @ 0x" + Integer.toHexString(off));
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void doUndo() {
        if (undoStack.isEmpty()) { status("没有可撤销的操作"); return; }
        // 撤销最近一次“批量操作”的全部字节（同一批可连续撤销）
        UndoOp op = undoStack.pop();
        System.arraycopy(op.before, 0, data, op.off, op.before.length);
        dirty = true;
        adapterNotify();
        scrollToOffset(op.off);
        status("已撤销 1 处（剩余可撤销 " + undoStack.size() + "）");
    }

    // ==================== 行编辑 ====================

    private void editRow(int row) {
        final int off = row * BPF;
        final int len = Math.min(BPF, data.length - off);
        if (len <= 0) return;
        final String cur = hexOf(data, off, len);
        final EditText et = new EditText(this);
        et.setTextColor(0xFF222222);
        et.setText(cur);
        et.setSingleLine(true);
        et.setHint("十六进制，最多 " + len + " 字节");
        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(16), dp(8), dp(16), 0);
        box.addView(et, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(this)
                .setTitle("编辑偏移 0x" + Integer.toHexString(off))
                .setMessage("当前：" + cur)
                .setView(box)
                .setPositiveButton("应用", (d, w) -> {
                    byte[] nb = parseHex(et.getText().toString().trim());
                    if (nb == null || nb.length == 0) { status("输入无效（需为十六进制偶数字节）"); return; }
                    if (nb.length > len) { status("超出本行长度（最多 " + len + " 字节）"); return; }
                    byte[] before = new byte[nb.length];
                    System.arraycopy(data, off, before, 0, nb.length);
                    undoStack.push(new UndoOp(off, before));
                    System.arraycopy(nb, 0, data, off, nb.length);
                    dirty = true;
                    hlStart = off;
                    hlEnd = off + nb.length;
                    adapterNotify();
                    status("已写入 " + nb.length + " 字节 @ 0x" + Integer.toHexString(off));
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ==================== 适配器 ====================

    private void adapterNotify() {
        if (rv != null && rv.getAdapter() != null) rv.getAdapter().notifyDataSetChanged();
    }

    private void scrollToOffset(int off) {
        int row = off / BPF;
        if (rv.getLayoutManager() instanceof LinearLayoutManager) {
            ((LinearLayoutManager) rv.getLayoutManager()).scrollToPositionWithOffset(row, 0);
        }
    }

    private class HexAdapter extends RecyclerView.Adapter<HexAdapter.VH> {
        class VH extends RecyclerView.ViewHolder {
            final TextView off, hex, asc;
            VH(View v) {
                super(v);
                off = v.findViewById(R.id.row_off);
                hex = v.findViewById(R.id.row_hex);
                asc = v.findViewById(R.id.row_asc);
            }
        }

        @NonNull
        @Override
        public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_hex_row, parent, false);
            return new VH(v);
        }

        @Override
        public void onBindViewHolder(@NonNull VH h, int position) {
            final int off = position * BPF;
            int len = Math.min(BPF, data.length - off);
            h.off.setText(String.format(Locale.US, "%08X", off));
            h.hex.setText(hexOf(data, off, len));
            h.asc.setText(ascOf(data, off, len));
            boolean hl = hlStart >= 0 && off < hlEnd && (off + len) > hlStart;
            h.itemView.setBackgroundColor(hl ? HL_COLOR : 0x00000000);
            h.itemView.setOnClickListener(v -> editRow(position));
        }

        @Override
        public int getItemCount() {
            return (data.length + BPF - 1) / BPF;
        }
    }

    // ==================== 工具 ====================

    private void status(String s) {
        tvStatus.setText(s);
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    static String hexOf(byte[] d, int off, int len) {
        StringBuilder sb = new StringBuilder(len * 3);
        for (int i = 0; i < len; i++) {
            sb.append(String.format(Locale.US, "%02X", d[off + i] & 0xFF));
            if (i != len - 1) sb.append(' ');
        }
        return sb.toString();
    }

    static String ascOf(byte[] d, int off, int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            int c = d[off + i] & 0xFF;
            sb.append((c >= 0x20 && c < 0x7F) ? (char) c : '.');
        }
        return sb.toString();
    }

    static byte[] parseHex(String s) {
        if (s == null) return null;
        String t = s.replaceAll("[^0-9a-fA-F]", "");
        if (t.isEmpty() || (t.length() & 1) != 0) return null;
        byte[] r = new byte[t.length() / 2];
        for (int i = 0; i < r.length; i++) {
            r[i] = (byte) Integer.parseInt(t.substring(i * 2, i * 2 + 2), 16);
        }
        return r;
    }

    static Integer parseOffset(String s) {
        if (s == null) return null;
        String t = s.trim().toLowerCase(Locale.US);
        try {
            if (t.startsWith("0x")) return (int) Long.parseLong(t.substring(2), 16);
            return (int) Long.parseLong(t);
        } catch (Throwable e) {
            return null;
        }
    }

    static int indexOf(byte[] src, byte[] pat, int from) {
        if (pat.length == 0 || src.length < pat.length) return -1;
        int last = src.length - pat.length;
        outer:
        for (int i = Math.max(0, from); i <= last; i++) {
            for (int j = 0; j < pat.length; j++) {
                if (src[i + j] != pat[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    static String fmt(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(Locale.US, "%.1f KB", n / 1024.0);
        return String.format(Locale.US, "%.2f MB", n / 1024.0 / 1024.0);
    }
}
