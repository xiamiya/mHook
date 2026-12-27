package cn.mhook.update;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;

import com.tamsiree.rxkit.view.RxToast;

/**
 * 更新检查统一入口：检查 GitHub Releases → 有新版弹窗。
 * 弹窗按钮：暂不更新 / 不再提示（忽略该版本）/ 下载更新（跳浏览器）。
 */
public class UpdateManager {

    private static final String PREFS = "update_prefs";
    private static final String KEY_IGNORED = "ignored_version";

    public static String ignoredVersion(Context c) {
        try {
            return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_IGNORED, null);
        } catch (Throwable t) {
            return null;
        }
    }

    public static void setIgnoredVersion(Context c, String v) {
        try {
            c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_IGNORED, v).apply();
        } catch (Throwable ignored) {
        }
    }

    public static String currentVersion(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "";
        }
    }

    /** 检查更新并弹窗。manual=true 来自设置页（无更新/失败都给反馈）；false 为启动自动检测（安静）。 */
    public static void checkAndShow(final Activity activity, final boolean manual) {
        checkAndShow(activity, manual, null);
    }

    /**
     * 带「弹窗结束」回调的版本。
     *
     * 为什么要这个：启动时更新弹窗和公告弹窗会同时出现，两个 AlertDialog 叠
     * 在一起很难看。调用方用这个回调把公告排在更新之后。
     *
     * onDone 的保证：
     * - **一定只回调一次**（检测失败、无更新、有更新后关闭，三种路径都覆盖）
     * - 在主线程执行
     * - Activity 已 finish/destroy 时也回调（由调用方自己判活），
     *   否则公告会因为一次失败的检测被永久卡住
     */
    public static void checkAndShow(final Activity activity, final boolean manual,
                                    final Runnable onDone) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final UpdateChecker.ReleaseInfo info;
                try {
                    info = UpdateChecker.fetchLatest();
                } catch (final Throwable t) {
                    activity.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (manual) showError(activity, t);
                        }
                    });
                    fireDone(activity, onDone);
                    return;
                }
                activity.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        showResult(activity, info, manual, onDone);
                    }
                });
            }
        }).start();
    }

    /** 主线程上执行收尾回调。调用方负责判活，这里不吞掉回调。 */
    private static void fireDone(Activity activity, final Runnable onDone) {
        if (onDone == null) return;
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                onDone.run();
            }
        });
    }

    /**
     * 根据版本比较结果决定弹什么，并在弹窗关闭后回调 onDone。
     * 没有弹窗时立刻回调。
     */
    private static void showResult(final Activity activity, UpdateChecker.ReleaseInfo info,
                                   boolean manual, final Runnable onDone) {
        String cur = currentVersion(activity);
        int cmp = UpdateChecker.compareVersion(info.tagName, "v" + cur);
        if (cmp <= 0) {
            if (manual) {
                showUpToDate(activity, cur, onDone);
            } else {
                fireDone(activity, onDone);
            }
            return;
        }
        // 仅启动自动检测支持"不再提示"；手动检测始终弹窗
        if (!manual && info.tagName != null && info.tagName.equals(ignoredVersion(activity))) {
            fireDone(activity, onDone);
            return;
        }
        showUpdate(activity, info, manual, onDone);
    }

    private static void showUpToDate(Activity activity, String cur, final Runnable onDone) {
        AlertDialog d = new AlertDialog.Builder(activity)
                .setTitle("已是最新版本")
                .setMessage("当前已是最新版本 v" + cur)
                .setPositiveButton("知道了", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        dialog.dismiss();
                    }
                })
                .create();
        // 无论点按钮、返回键还是点外部，都走 onDismiss，不会漏回调
        d.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                if (onDone != null) onDone.run();
            }
        });
        d.show();
    }

    private static void showError(Activity activity, Throwable t) {
        new AlertDialog.Builder(activity)
                .setTitle("检查更新失败")
                .setMessage("无法获取最新版本信息：" + t.getMessage() + "\n请检查网络后重试。")
                .setPositiveButton("重试", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        dialog.dismiss();
                        checkAndShow(activity, true);
                    }
                })
                .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        dialog.dismiss();
                    }
                })
                .create().show();
    }

    private static void showUpdate(final Activity activity, final UpdateChecker.ReleaseInfo info,
                                   final boolean manual, final Runnable onDone) {
        StringBuilder msg = new StringBuilder();
        msg.append("当前版本：v").append(currentVersion(activity)).append('\n');
        msg.append("最新版本：").append(info.tagName);
        if (info.publishedAt != null && info.publishedAt.length() >= 10) {
            msg.append("\n发布日期：").append(info.publishedAt.substring(0, 10));
        }
        if (info.body != null && !info.body.isEmpty()) {
            msg.append("\n\n── 更新日志 ──\n").append(info.body);
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle("发现新版本 " + info.tagName)
                .setMessage(msg.toString())
                .setNegativeButton("暂不更新", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        dialog.dismiss();
                    }
                });
        // 仅启动自动检测提供"不再提示"
        if (!manual) {
            builder.setNeutralButton("不再提示", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface dialog, int which) {
                    setIgnoredVersion(activity, info.tagName);
                    dialog.dismiss();
                    RxToast.info("已忽略该版本更新");
                }
            });
        }
        builder.setPositiveButton("下载更新", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                dialog.dismiss();
                if (info.apkUrl == null) {
                    RxToast.warning("该版本发布内容没有 APK 附件");
                    return;
                }
                openBrowser(activity, info.apkUrl);
            }
        });
        AlertDialog d = builder.create();
        d.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                if (onDone != null) onDone.run();
            }
        });
        d.show();
    }

    private static void openBrowser(Activity activity, String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Throwable t) {
            RxToast.error("无法打开浏览器：" + t.getMessage());
        }
    }
}
