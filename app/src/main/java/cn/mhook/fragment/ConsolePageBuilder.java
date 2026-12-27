package cn.mhook.fragment;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.content.FileProvider;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import cn.mhook.mhook.R;

/**
 * 控制台页：状态卡 + 最近产物。
 *
 * <p>刷新策略：
 * <ul>
 *   <li>手动：下拉刷新（SwipeRefreshLayout），会同时拉一次账号信息；</li>
 *   <li>自动：每 {@link #AUTO_REFRESH_MS} 毫秒静默扫一次产物目录，**不显示任何刷新动画**；</li>
 *   <li>自动刷新走「增量对比」——不 removeAllViews、不动滚动位置，新增项插到对应位置后
 *       按新增高度补偿 scrollY，用户滑到中间/底部时不会被拉回顶部。</li>
 * </ul>
 */
public class ConsolePageBuilder {

    /** 自动刷新间隔：静默扫描产物目录。 */
    private static final long AUTO_REFRESH_MS = 15_000L;
    /** 账号信息（积分）最短刷新间隔，避免每 15 秒打一次网络。 */
    private static final long ACCOUNT_REFRESH_MS = 120_000L;

    public static View build(Activity a, ViewGroup parent) {
        View v = new ConsolePage(a, parent).root;
        // 公告只在控制台弹一次：同一条公告（按服务端 version）弹过就不再弹。
        try {
            cn.mhook.update.NoticeManager.checkAndShow(a, false);
        } catch (Throwable ignored) {
        }
        return v;
    }

    // ------------------------------------------------------------------ 页面实例

    private static final class ConsolePage {

        final Activity a;
        final View root;
        final SwipeRefreshLayout swipe;
        final ScrollView scroll;
        final LinearLayout content;
        final LinearLayout list;
        final TextView empty;
        final TextView title;
        final TextView sub;
        final TextView pill;

        final Handler handler = new Handler(Looper.getMainLooper());
        /** path → 卡片 View，用于增量对比。 */
        final LinkedHashMap<String, View> cards = new LinkedHashMap<>();

        boolean scanning;
        boolean manualRefreshing;
        boolean accountLoading;
        long lastAccountAt;

        ConsolePage(Activity a, ViewGroup parent) {
            this.a = a;
            root = LayoutInflater.from(a).inflate(R.layout.fragment_console, parent, false);
            swipe = root.findViewById(R.id.console_refresh);
            scroll = root.findViewById(R.id.console_scroll);
            content = (LinearLayout) scroll.getChildAt(0);
            list = root.findViewById(R.id.console_recent);
            empty = root.findViewById(R.id.console_empty);
            title = root.findViewById(R.id.console_title);
            sub = root.findViewById(R.id.console_sub);
            pill = root.findViewById(R.id.console_license_pill);

            bindHeader();
            bindSwipe();
            root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                    startAuto();
                }

                @Override
                public void onViewDetachedFromWindow(View v) {
                    stopAuto();
                }
            });

            // 首屏：直接扫，不显示下拉动画
            refresh(false);
            if (root.isAttachedToWindow()) {
                startAuto();
            }
        }

        // -------------------------------------------------------------- 顶部账号卡

        private void bindHeader() {
            View brand = root.findViewById(R.id.console_brand);
            if (brand != null) {
                brand.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (a instanceof cn.mhook.activity.MainActivity) {
                            ((cn.mhook.activity.MainActivity) a)
                                    .openInlinePage(HomePageBuilder.PAGE_CLOUD_ACCOUNT);
                        }
                    }
                });
            }
            // 控制台不发任何自动网络请求：只显示本地缓存的账号/积分，
            // 需要最新数据时用户下拉刷新（明确的手动操作）。
            bindAccountTexts();
        }

        private void bindAccountTexts() {
            boolean logged = cn.mhook.cloud.CloudApi.loggedIn(a);
            if (title != null) {
                boolean vip = logged && cn.mhook.cloud.CloudApi.vipActive(a);
                title.setCompoundDrawablesWithIntrinsicBounds(0, 0, 0, 0);
                title.setText(cn.mhook.widget.VipBadge.name(a,
                        logged ? cn.mhook.cloud.CloudApi.userName(a) : "未登录", vip));
            }
            if (sub != null) {
                sub.setText(logged ? (cn.mhook.cloud.CloudApi.credits(a) + " 积分") : "点此登录账号");
            }
            if (pill != null) {
                // 授权体系已随脱壳引擎下线，这里只保留登录态提示
                pill.setText(logged ? "已登录" : "未登录");
                pill.setTextColor(a.getResources().getColor(
                        logged ? R.color.md_success : R.color.md_text_tertiary));
                pill.setBackgroundResource(
                        logged ? R.drawable.md_pill_success : R.drawable.md_badge_bg);
            }
        }

        private void refreshAccount(boolean force) {
            if (!cn.mhook.cloud.CloudApi.loggedIn(a) || accountLoading) {
                return;
            }
            if (!force && System.currentTimeMillis() - lastAccountAt < ACCOUNT_REFRESH_MS) {
                return;
            }
            accountLoading = true;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        cn.mhook.cloud.CloudApi.me(a);
                    } catch (Throwable ignored) {
                    }
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            accountLoading = false;
                            lastAccountAt = System.currentTimeMillis();
                            bindAccountTexts();
                        }
                    });
                }
            }).start();
        }

        // -------------------------------------------------------------- 下拉刷新

        private void bindSwipe() {
            if (swipe == null) {
                return;
            }
            swipe.setColorSchemeColors(
                    a.getResources().getColor(R.color.md_primary),
                    a.getResources().getColor(R.color.md_primary_light));
            swipe.setProgressBackgroundColorSchemeColor(
                    a.getResources().getColor(R.color.md_card));
            swipe.setDistanceToTriggerSync(dp(56));
            swipe.setOnRefreshListener(new SwipeRefreshLayout.OnRefreshListener() {
                @Override
                public void onRefresh() {
                    refresh(true);
                    refreshAccount(true);
                }
            });
        }

        // -------------------------------------------------------------- 定时静默刷新

        private final Runnable autoTick = new Runnable() {
            @Override
            public void run() {
                if (!root.isAttachedToWindow()) {
                    return;
                }
                // 页面不可见（被切走 / 应用在后台）就不做无谓扫描，但定时继续挂着
                if (visible()) {
                    // 只重扫本地产物，不碰网络：积分等账号信息靠下拉刷新/进入账号页时更新，
                    // 否则控制台常驻会每两分钟打一次 /api/me。
                    refresh(false);
                }
                handler.postDelayed(this, AUTO_REFRESH_MS);
            }
        };

        private boolean visible() {
            try {
                if (!root.isShown()) {
                    return false;
                }
                return a.getWindow().getDecorView().getWindowVisibility() == View.VISIBLE;
            } catch (Throwable t) {
                return true;
            }
        }

        private void startAuto() {
            handler.removeCallbacks(autoTick);
            handler.postDelayed(autoTick, AUTO_REFRESH_MS);
        }

        private void stopAuto() {
            handler.removeCallbacks(autoTick);
        }

        // -------------------------------------------------------------- 扫描与增量更新

        /**
         * @param manual true=下拉触发（显示动画、拉账号）；false=自动/首屏（完全静默）
         */
        private void refresh(boolean manual) {
            if (manual) {
                manualRefreshing = true;
                if (swipe != null) {
                    swipe.setRefreshing(true);
                }
            }
            if (scanning) {
                // 已有一轮在扫，等它结束时统一收尾，避免重复扫盘
                return;
            }
            scanning = true;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    final List<File> files = scanOutputs();
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            scanning = false;
                            apply(files);
                            finishManual();
                        }
                    });
                }
            }).start();
        }

        private void finishManual() {
            if (!manualRefreshing) {
                return;
            }
            manualRefreshing = false;
            if (swipe != null && swipe.isRefreshing()) {
                swipe.setRefreshing(false);
            }
        }

        /** 把最新扫描结果合并进现有列表：只增删差异项，不重建、不跳顶。 */
        private void apply(List<File> files) {
            if (empty != null) {
                empty.setVisibility(files.isEmpty() ? View.VISIBLE : View.GONE);
            }
            if (list == null) {
                return;
            }

            // 1) 删除已不存在的产物
            boolean changed = false;
            Iterator<Map.Entry<String, View>> it = cards.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, View> e = it.next();
                boolean alive = false;
                for (File f : files) {
                    if (pathOf(f).equals(e.getKey())) {
                        alive = true;
                        break;
                    }
                }
                if (!alive) {
                    list.removeView(e.getValue());
                    it.remove();
                    changed = true;
                }
            }

            final int prevHeight = content == null ? 0 : content.getHeight();
            final int prevScroll = scroll == null ? 0 : scroll.getScrollY();

            // 2) 新增 + 就地更新（原有卡片只改文字，绝不 removeAllViews）
            for (int i = 0; i < files.size(); i++) {
                File f = files.get(i);
                String path = pathOf(f);
                View v = cards.get(path);
                if (v == null) {
                    v = card(f);
                    cards.put(path, v);
                    list.addView(v, Math.min(i, list.getChildCount()));
                    changed = true;
                } else {
                    updateCard(v, f);
                }
            }

            // 3) 顺序校正（时间戳变化可能导致排序变化）
            for (int i = 0; i < files.size(); i++) {
                View want = cards.get(pathOf(files.get(i)));
                if (want != null && list.getChildAt(i) != want) {
                    list.removeView(want);
                    list.addView(want, i);
                    changed = true;
                }
            }

            // 4) 内容高度变化时补偿 scrollY：用户正看的那一条保持不动；
            //    只有本来就在顶部（prevScroll==0）才跟着新内容走，不会"弹回顶部"。
            if (changed && scroll != null && prevScroll > 0) {
                list.post(new Runnable() {
                    @Override
                    public void run() {
                        int dy = content.getHeight() - prevHeight;
                        if (dy != 0) {
                            scroll.scrollBy(0, dy);
                        }
                    }
                });
            }
        }

        // -------------------------------------------------------------- 卡片

        private View card(final File f) {
            View v = LayoutInflater.from(a).inflate(R.layout.item_recent_output, list, false);
            updateCard(v, f);
            v.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    // 点的时候重新取一次文件，避免卡片持有的是旧对象
                    openFile(a, new File(pathOf(f)));
                }
            });
            return v;
        }

        /** 只更新文字，不动布局结构；用于自动刷新时"无感"更新。 */
        private void updateCard(View v, File f) {
            String name = f.getName();
            int dot = name.lastIndexOf('.');
            String ext = dot > 0 ? name.substring(dot + 1).toUpperCase(Locale.ROOT) : "FILE";

            TextView title = v.findViewById(R.id.recent_title);
            TextView path = v.findViewById(R.id.recent_path);
            TextView time = v.findViewById(R.id.recent_time);
            TextView tag = v.findViewById(R.id.recent_tag);
            TextView size = v.findViewById(R.id.recent_size);
            TextView status = v.findViewById(R.id.recent_status);

            if (title != null) {
                title.setText(name);
            }
            if (path != null) {
                File p = f.getParentFile();
                path.setText(p == null ? "" : p.getAbsolutePath().replace("/storage/emulated/0/", ""));
            }
            if (time != null) {
                time.setText(relative(f.lastModified()));
            }
            if (tag != null) {
                tag.setText(ext);
            }
            if (size != null) {
                size.setText(readable(f.length()));
            }
            if (status != null) {
                long age = System.currentTimeMillis() - f.lastModified();
                status.setText(age < 3600_000L ? "刚生成" : "产物已生成");
            }
        }

        private static String pathOf(File f) {
            return f.getAbsolutePath();
        }

        private int dp(float value) {
            return (int) (value * a.getResources().getDisplayMetrics().density);
        }
    }

    // ------------------------------------------------------------------ 扫描

    /** 扫描 Download/mhook_dump 与 /sdcard/mHookDump 下的产物，按时间倒序。 */
    private static List<File> scanOutputs() {
        List<File> found = new ArrayList<>();
        try {
            File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            collect(new File(dl, "mhook_dump"), found, 0);
            collect(new File("/sdcard/mHookDump"), found, 0);
        } catch (Throwable ignored) {
        }
        Collections.sort(found, new Comparator<File>() {
            @Override
            public int compare(File o1, File o2) {
                return Long.compare(o2.lastModified(), o1.lastModified());
            }
        });
        if (found.size() > 15) {
            return new ArrayList<>(found.subList(0, 15));
        }
        return found;
    }

    private static void collect(File dir, List<File> out, int depth) {
        if (dir == null || depth > 3 || !dir.isDirectory()) {
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File f : children) {
            if (f.isDirectory()) {
                collect(f, out, depth + 1);
                continue;
            }
            String n = f.getName().toLowerCase(Locale.ROOT);
            if ((n.endsWith(".apk") || n.endsWith(".zip")) && f.length() > 0) {
                out.add(f);
            }
        }
    }

    // ------------------------------------------------------------------ 打开与格式化

    private static void openFile(Activity a, File f) {
        try {
            Uri uri = FileProvider.getUriForFile(a, a.getPackageName() + ".fileProvider", f);
            String n = f.getName().toLowerCase(Locale.ROOT);
            Intent i;
            if (n.endsWith(".apk")) {
                i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(uri, "application/vnd.android.package-archive");
            } else {
                i = new Intent(Intent.ACTION_SEND);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_STREAM, uri);
            }
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            a.startActivity(Intent.createChooser(i, "打开 " + f.getName()));
        } catch (Throwable t) {
            cn.mhook.widget.GlassToast.error(a, "无法打开：" + f.getAbsolutePath());
        }
    }

    private static String relative(long time) {
        long d = System.currentTimeMillis() - time;
        if (d < 60_000L) return "刚刚";
        if (d < 3600_000L) return (d / 60_000L) + " 分钟前";
        if (d < 86400_000L) return (d / 3600_000L) + " 小时前";
        if (d < 7 * 86400_000L) return (d / 86400_000L) + " 天前";
        if (d < 30 * 86400_000L) return (d / (7 * 86400_000L)) + " 周前";
        return new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(new Date(time));
    }

    private static String readable(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.CHINA, "%.0f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format(Locale.CHINA, "%.1f MB", bytes / 1048576.0);
        return String.format(Locale.CHINA, "%.2f GB", bytes / 1073741824.0);
    }
}
