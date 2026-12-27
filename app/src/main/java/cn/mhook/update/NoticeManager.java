package cn.mhook.update;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;

import com.alibaba.fastjson.JSONObject;

import cn.mhook.cloud.CloudApi;

/**
 * 服务端弹窗公告。
 *
 * 与 {@link UpdateManager} 的区别：
 * - UpdateManager 查的是 GitHub 上的版本信息，和本服务端无关；
 * - 这里查的是我们自己的 {@code GET /api/notice}，运营在后台改完立刻生效。
 *
 * 两者都会在启动时弹窗，所以调用方要用 {@code UpdateManager.checkAndShow(...,
 * onDone)} 把公告排在更新之后，避免两个对话框叠在一起。
 *
 * 去重用服务端下发的 {@code version}（正文 sha1 前 12 位），而不是正文长度。
 * 用长度去重有个坑：正文改在第 40 字之后且总长度不变时会被误判成"同一条"。
 */
public class NoticeManager {

    private static final String PREFS = "notice_prefs";
    /** 已弹过的公告版本号。换版本才会重新弹。 */
    private static final String KEY_SEEN = "seen_version";
    /** 上次自动检查时间，避免控制台反复重建时重复请求。 */
    private static long lastAutoCheckAt;
    /** 上次关闭时间（秒），留给以后做"隔 N 天才再提醒"用。 */
    private static final String KEY_DISMISSED_AT = "dismissed_at";

    private NoticeManager() {
    }

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static String seenVersion(Context c) {
        try {
            return sp(c).getString(KEY_SEEN, "");
        } catch (Throwable t) {
            return "";
        }
    }

    public static long dismissedAt(Context c) {
        try {
            return sp(c).getLong(KEY_DISMISSED_AT, 0L);
        } catch (Throwable t) {
            return 0L;
        }
    }

    // ------------------------------------------------------------------ 拉取

    /**
     * 拉公告并弹窗。整个过程不阻塞 UI（网络在子线程）。
     *
     * 任何环节失败都安静退出：公告是附属信息，拉不到不该打扰用户，
     * 更不该影响启动流程。
     *
     * @param activity    当前 Activity
     * @param forceIgnore 为 true 时忽略"已读"记录强制弹（设置页手动查看用）
     */
    public static void checkAndShow(final Activity activity, final boolean forceIgnore) {
        // 控制台可能被反复重建，短时间内的自动检查只跑一次；手动查看(forceIgnore)不受限
        if (!forceIgnore) {
            long now = System.currentTimeMillis();
            if (now - lastAutoCheckAt < 60_000L) {
                return;
            }
            lastAutoCheckAt = now;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                JSONObject n = null;
                String err = null;
                try {
                    n = CloudApi.notice(activity);
                    err = CloudApi.lastNoticeError;
                } catch (Throwable t) {
                    err = t.getMessage();
                }
                if (n == null) {
                    // 自动检查时安静退出；手动查看（设置页）要给个原因，否则用户永远不知道坏在哪
                    if (forceIgnore) {
                        toast(activity, "公告拉取失败：" + (err == null || err.isEmpty() ? "无响应" : err));
                    }
                    return;
                }

                final String text = trim(str(n, "text"));
                final String rawVer = trim(str(n, "version"));
                final boolean on = isTrue(n.get("on"));
                if (!on || text.isEmpty() || rawVer.isEmpty()) {
                    if (forceIgnore) {
                        toast(activity, on ? "公告内容为空" : "后台当前没有开启公告");
                    }
                    return;
                }
                final String ver = rawVer;

                // 后台关掉又打开、正文没变 → version 相同，仍然算"读过"，
                // 这是刻意的：同一条公告不该因为开关拨了一下就再弹一遍。
                if (!forceIgnore && ver.equals(seenVersion(activity))) {
                    return;
                }

                activity.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        show(activity, text, ver);
                    }
                });
            }
        }).start();
    }

    private static void toast(final Activity activity, final String msg) {
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                cn.mhook.widget.GlassToast.warning(activity, msg);
            }
        });
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    /**
     * 取字符串字段。用 getString 而不是 optString —— 项目锁的是
     * fastjson 1.2.61，这一版的 JSONObject 没有 optString/optBoolean，
     * 只有 getString/getObject 这些基础方法。
     */
    private static String str(JSONObject o, String key) {
        try {
            String v = o.getString(key);
            return v == null ? "" : v;
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 宽松布尔：服务端 a.json 给的是 true/false，但万一被改成 1/0 或
     * "1"/"true" 也要能认，避免公告因为开关值的写法变化而永久不弹。
     */
    private static boolean isTrue(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return ((Number) v).intValue() != 0;
        String s = String.valueOf(v).trim();
        return "1".equals(s) || "true".equalsIgnoreCase(s) || "yes".equalsIgnoreCase(s);
    }

    // ------------------------------------------------------------------ 弹窗

    private static void show(final Activity activity, String text, final String ver) {
        AlertDialog d = new AlertDialog.Builder(activity)
                .setTitle("公告")
                .setMessage(text)
                // 公告只有一个按钮：用户看完了，不需要"稍后再说"这种选择
                .setPositiveButton("我知道了", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        dialog.dismiss();
                    }
                })
                .create();

        // 点按钮、按返回键、点外部关闭 —— 都算已读。
        // 挂在 onDismiss 上而不是按钮回调里，否则用户按返回键关掉下次还会弹。
        d.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                markSeen(activity, ver);
            }
        });
        d.show();
    }

    private static void markSeen(Context c, String ver) {
        try {
            sp(c).edit()
                    .putString(KEY_SEEN, ver)
                    .putLong(KEY_DISMISSED_AT, System.currentTimeMillis() / 1000L)
                    .apply();
        } catch (Throwable ignored) {
        }
    }
}
