package cn.mhook.activity.dump;

import android.content.res.Resources;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.Nullable;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.viewholder.BaseViewHolder;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import cn.mhook.activity.selectapp.SelectAppItem;
import cn.mhook.lidump.LidumpConfig;
import cn.mhook.mhook.R;

import static cn.mhook.mData.mDir;

public class DumpAdapter extends BaseQuickAdapter<SelectAppItem, BaseViewHolder> {

    public DumpAdapter(@Nullable List<SelectAppItem> data) {
        super(R.layout.activity_dump_item, data);
    }

    @Override
    protected void convert(BaseViewHolder helper, SelectAppItem item) {
        String pkg = item.getPkg();
        File dumpDir = new File(mDir + pkg + "/dump");
        boolean on = dumpDir.exists();
        helper.setText(R.id.item_name_tv, item.getAppName())
                .setText(R.id.item_ver, item.getVer());
        TextView pkgView = helper.getView(R.id.item_pkg);
        TextView gross = helper.getView(R.id.item_gross);
        View resultRow = helper.getView(R.id.item_result_row);
        TextView resultTv = helper.getView(R.id.item_result_tv);
        TextView modeBadge = helper.getView(R.id.item_mode_badge);
        TextView dumpBtn = helper.getView(R.id.item_dump_btn);
        TextView cfgBtn = helper.getView(R.id.item_cfg_btn);
        TextView dirBtn = helper.getView(R.id.item_dir_btn);
        TextView zipBtn = helper.getView(R.id.item_zip_btn);
        Resources res = helper.itemView.getContext().getResources();

        if (on) {
            File cfgFile = new File(dumpDir, LidumpConfig.FILE_NAME);
            LidumpConfig cfg = cfgFile.exists() ? LidumpConfig.read(cfgFile) : null;
            boolean nativeMode = cfg != null && cfg.isNative();
            String mode = cfg == null ? LidumpConfig.MODE_STANDARD : cfg.mode;

            int[] std = countDex(dumpDir, false);
            int[] nat = countDex(new File(dumpDir, "li/dex"), false);
            long totalSize = std[1] + nat[1];
            int total = std[0] + nat[0];

            JSONObject result = readJson(new File(dumpDir, "li/result.json"));
            String state = result == null ? "" : result.optString("state", "");
            long startedAt = result == null ? 0L : result.optLong("startedAt", 0L);
            long finishedAt = result == null ? 0L : result.optLong("finishedAt", 0L);
            String error = result == null ? "" : result.optString("error", "");
            int filled = result == null ? 0 : result.optInt("filledMethods", 0);
            int soCount = result == null ? 0 : result.optInt("soCount", 0);
            int memCount = result == null ? 0 : result.optInt("memCount", 0);
            boolean analyzing = "running".equals(state)
                    && System.currentTimeMillis() - startedAt < 120000L;

            String last = readLastEvent(new File(dumpDir, "dump_log.txt"));
            String pathLine = "/data/mHook/" + pkg + "/dump/";
            if (nativeMode) pathLine += "（原生输出 li/）";
            pkgView.setText(pathLine + (last == null ? "" : "\n最近: " + last));

            // 模式徽标
            modeBadge.setVisibility(View.VISIBLE);
            if (LidumpConfig.MODE_NATIVE_ACTIVE.equals(mode)) {
                modeBadge.setText("原生+主动");
                modeBadge.setTextColor(res.getColor(R.color.md_warning));
            } else if (LidumpConfig.MODE_NATIVE.equals(mode)) {
                modeBadge.setText("原生扫描");
                modeBadge.setTextColor(res.getColor(R.color.md_primary));
            } else {
                modeBadge.setText("标准模式");
                modeBadge.setTextColor(res.getColor(R.color.md_text_secondary));
            }

            // 结果行
            resultRow.setVisibility(View.VISIBLE);
            StringBuilder sb = new StringBuilder();
            if (analyzing) {
                sb.append("分析中…（").append("native_active".equals(mode) ? "原生+主动" : "原生扫描").append("）");
                resultTv.setTextColor(res.getColor(R.color.md_primary));
            } else if ("failed".equals(state)) {
                sb.append("分析失败：").append(error == null || error.isEmpty() ? "未知错误" : error);
                resultTv.setTextColor(res.getColor(R.color.md_danger));
            } else if ("running".equals(state)) {
                String time = startedAt > 0
                        ? new SimpleDateFormat("HH:mm", Locale.US).format(new Date(startedAt)) : "";
                sb.append("分析中断：目标进程已退出或超时");
                if (!time.isEmpty()) sb.append("（开始于 ").append(time).append("）");
                resultTv.setTextColor(res.getColor(R.color.md_danger));
            } else if ("done".equals(state)) {
                sb.append("已分析：标准 ").append(std[0]);
                if (nativeMode) sb.append(" + 原生 ").append(nat[0]);
                sb.append(" dex · ").append(formatSize(totalSize));
                String time = finishedAt > 0
                        ? new SimpleDateFormat("HH:mm", Locale.US).format(new Date(finishedAt)) : "";
                if (nativeMode && "native_active".equals(mode)) {
                    sb.append("\n回填 ").append(filled).append(" 方法");
                    if (soCount > 0) sb.append(" · So ").append(soCount);
                    if (memCount > 0) sb.append(" · Mem ").append(memCount);
                    if (!time.isEmpty()) sb.append(" · 最近 ").append(time);
                } else if (!time.isEmpty()) {
                    sb.append(" · 最近 ").append(time);
                }
                resultTv.setTextColor(res.getColor(R.color.md_text_secondary));
            } else {
                sb.append("已分析：标准 ").append(std[0]);
                if (nativeMode) sb.append(" + 原生 ").append(nat[0]);
                sb.append(" dex（").append(formatSize(totalSize)).append("）");
                if (nativeMode) sb.append(" · 等待触发");
                resultTv.setTextColor(res.getColor(R.color.md_text_secondary));
            }
            resultTv.setText(sb.toString());

            if (analyzing) {
                gross.setText("分析中…");
                gross.setTextColor(res.getColor(R.color.md_primary));
            } else {
                gross.setText("已开启");
                gross.setTextColor(res.getColor(R.color.md_success));
            }
            dumpBtn.setVisibility(View.VISIBLE);
            dumpBtn.setText(analyzing ? "分析中" : "立即分析");
            dumpBtn.setEnabled(!analyzing);
            dumpBtn.setAlpha(analyzing ? 0.5f : 1f);
            cfgBtn.setVisibility(View.VISIBLE);
            dirBtn.setVisibility(View.VISIBLE);
            zipBtn.setVisibility(View.VISIBLE);
        } else {
            pkgView.setText(pkg);
            gross.setText("未开启");
            gross.setTextColor(res.getColor(R.color.md_text_tertiary));
            resultRow.setVisibility(View.GONE);
            dumpBtn.setVisibility(View.GONE);
            cfgBtn.setVisibility(View.GONE);
            dirBtn.setVisibility(View.GONE);
            zipBtn.setVisibility(View.GONE);
        }
    }

    private static JSONObject readJson(File f) {
        if (f == null || !f.exists() || f.length() <= 0 || f.length() > 65536) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int off = 0, r;
            while (off < b.length && (r = in.read(b, off, b.length - off)) > 0) off += r;
            return new JSONObject(new String(b, 0, off, "UTF-8"));
        } catch (Throwable t) {
            return null;
        }
    }

    /** 递归统计目录内 dex（depth 最多 2 层），返回 {数量, 字节数} */
    private static int[] countDex(File dir, boolean recursive) {
        int count = 0;
        long size = 0;
        File[] fs = dir == null ? null : dir.listFiles();
        if (fs != null) {
            for (File f : fs) {
                if (f.isFile() && f.getName().endsWith(".dex")) {
                    count++;
                    size += f.length();
                }
            }
        }
        return new int[] { count, (int) Math.min(Integer.MAX_VALUE, size) };
    }

    /** 读取分析日志最后一行事件（+Ns tag: msg），带长度保护。 */
    private static String readLastEvent(File log) {
        try {
            if (!log.exists()) return null;
            byte[] b = new byte[(int) Math.min(log.length(), 4096)];
            java.io.RandomAccessFile raf = new java.io.RandomAccessFile(log, "r");
            try {
                raf.seek(Math.max(0, log.length() - b.length));
                raf.readFully(b);
            } finally {
                raf.close();
            }
            String tail = new String(b, "UTF-8");
            int i = tail.length() - 1;
            StringBuilder sb = new StringBuilder();
            int scans = 0;
            while (i >= 0 && scans < 8) {
                int end = tail.lastIndexOf('\n', i);
                if (end < 0) break;
                String line = tail.substring(end + 1, i + 1).trim();
                if (line.contains("]")) {
                    int k = line.indexOf(']');
                    String ev = line.substring(k + 1).trim();
                    if (!ev.isEmpty()) {
                        sb.insert(0, ev);
                        break;
                    }
                }
                i = end - 1;
                scans++;
            }
            return sb.length() == 0 ? null : sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0);
        return String.format(Locale.US, "%.2f GB", bytes / 1024.0 / 1024.0 / 1024.0);
    }
}
