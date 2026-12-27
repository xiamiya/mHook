package cn.mhook.mhook.xposed.appxw;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Message;
import android.view.View;
import android.widget.Toast;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.io.File;

import cn.mhook.mhook.xposed.utils.H;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import static cn.mhook.mhook.xposed.Config.getAppCfg;
import static cn.mhook.mhook.xposed.Config.getEnable;
import static cn.mhook.mhook.xposed.utils.H.getStackTrace;
import static cn.mhook.mhook.xposed.utils.H.putDetail;

public class AppXWFX {
    private final XC_LoadPackage.LoadPackageParam lpparam;

    public AppXWFX(XC_LoadPackage.LoadPackageParam lpparam){
        this.lpparam = lpparam;
        if (!getEnable("appCfgEnable")){
            return;
        }
        if (getEnable("dialog")) hookDialog();
        if (getEnable("show_view")) hookPopup();
        if (getEnable("toast")) hookToast();
        if (getEnable("button")) hookOnClick();
        if (getEnable("activity_goto")) hookActivityOnCreate();
        if (getEnable("activity_finish")) hookActivitySkip();
        if (getEnable("file")) hookFiles();
        initMethodReturnProbe();
    }

    /** 自定义方法返回值探测：读取 appCfg 的 methodReturn 数组并 hook。 */
    private void initMethodReturnProbe(){
        try {
            com.alibaba.fastjson.JSONObject cfg = getAppCfg();
            if (cfg != null && cfg.getJSONArray("methodReturn") != null) {
                MethodReturnProbe.init(lpparam, cfg.getJSONArray("methodReturn"));
            }
        } catch (Throwable ignored) {
        }
    }

    private void hookDialog(){
        XposedBridge.hookAllMethods(Dialog.class, "show", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                super.beforeHookedMethod(param);
                H.p(H.msg("对话框弹出",param.thisObject.getClass().getName(),putDetail(param,getStackTrace())));
            }
        });
    }

    /**
     * 弹窗（show_view 开关）：把常见弹窗实现全部纳入记录，避免某一种实现漏记。
     * 覆盖：PopupWindow / Dialog（AlertDialog、AppCompat、Material、BottomSheet、自定义 Dialog）/
     *      DialogFragment（androidx & framework）/ WindowManager.addView（自定义悬浮窗，也是
     *      Dialog/PopupWindow 最终加窗的兜底路径）/ Dialog 样式 Activity / Snackbar / PopupMenu。
     */
    private void hookPopup(){
        hookPopupWindow();
        hookAnyDialog();
        hookDialogFragment("androidx.fragment.app.DialogFragment");
        hookDialogFragment("android.app.DialogFragment");
        if (!hookWindowAddView()) {
            hookWindowGlobalAddView();
        }
        hookDialogThemeActivity();
        hookSnackbar();
        hookPopupMenu("androidx.appcompat.widget.PopupMenu");
        hookPopupMenu("android.widget.PopupMenu");
    }

    private void logPopup(String tag, String target, XC_MethodHook.MethodHookParam param){
        H.p(H.msg("弹窗弹出", "[" + tag + "] " + target, popupDetail(param)));
    }

    /** 只记录参数类型/简单值，避免把 View、Context 等对象交给 fastjson 序列化（体积大或抛异常）。 */
    private static JSONObject popupDetail(XC_MethodHook.MethodHookParam param){
        JSONObject j = new JSONObject(true);
        try {
            if (param != null && param.args != null && param.args.length > 0) {
                JSONArray a = new JSONArray();
                for (Object o : param.args) {
                    if (o == null) {
                        a.add("null");
                    } else if (o instanceof Number || o instanceof Boolean || o instanceof CharSequence) {
                        a.add(o);
                    } else {
                        a.add(o.getClass().getName());
                    }
                }
                j.put("详情", a);
            }
        } catch (Throwable ignored) {
        }
        j.put("调用", getStackTrace());
        return j;
    }

    private void hookPopupWindow(){
        XC_MethodHook cb = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                super.beforeHookedMethod(param);
                logPopup("PopupWindow", param.thisObject.getClass().getName(), param);
            }
        };
        try {
            XposedBridge.hookAllMethods(android.widget.PopupWindow.class, "showAtLocation", cb);
            XposedBridge.hookAllMethods(android.widget.PopupWindow.class, "showAsDropDown", cb);
        } catch (Throwable ignored) {
        }
    }

    /** Dialog.show 覆盖 AlertDialog / AppCompatDialog / MaterialAlertDialog / BottomSheetDialog / 自定义 Dialog。 */
    private void hookAnyDialog(){
        try {
            XposedBridge.hookAllMethods(Dialog.class, "show", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    super.beforeHookedMethod(param);
                    logPopup("Dialog", param.thisObject.getClass().getName(), param);
                }
            });
        } catch (Throwable ignored) {
        }
        // AlertDialog.Builder.show()（未走 Dialog.show 的定制实现也兜住）
        try {
            XposedBridge.hookAllMethods(AlertDialog.Builder.class, "show", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    super.beforeHookedMethod(param);
                    logPopup("AlertDialog.Builder", "AlertDialog.Builder", param);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private void hookDialogFragment(final String className){
        try {
            Class<?> c = XposedHelpers.findClass(className, lpparam.classLoader);
            XC_MethodHook cb = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    super.beforeHookedMethod(param);
                    String tag = "";
                    try {
                        if (param.args != null && param.args.length > 1 && param.args[1] instanceof String) {
                            tag = " tag=" + param.args[1];
                        }
                    } catch (Throwable ignored) {
                    }
                    logPopup("DialogFragment", param.thisObject.getClass().getName() + tag, param);
                }
            };
            XposedBridge.hookAllMethods(c, "show", cb);
            XposedBridge.hookAllMethods(c, "showNow", cb);
        } catch (Throwable ignored) {
        }
    }

    /** 自定义悬浮窗 / Dialog/PopupWindow 最终加窗的通用路径（兜底，能抓到 override show 的实现）。 */
    private boolean hookWindowAddView(){
        try {
            Class<?> wmi = XposedHelpers.findClass("android.view.WindowManagerImpl", lpparam.classLoader);
            XposedBridge.hookAllMethods(wmi, "addView", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    super.beforeHookedMethod(param);
                    String view = "";
                    try {
                        if (param.args != null && param.args.length > 0 && param.args[0] != null) {
                            view = param.args[0].getClass().getName();
                        }
                    } catch (Throwable ignored) {
                    }
                    logPopup("WindowManager窗口", view, param);
                }
            });
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void hookWindowGlobalAddView(){
        try {
            Class<?> wmg = XposedHelpers.findClass("android.view.WindowManagerGlobal", lpparam.classLoader);
            XposedBridge.hookAllMethods(wmg, "addView", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    super.beforeHookedMethod(param);
                    String view = "";
                    try {
                        if (param.args != null && param.args.length > 0 && param.args[0] != null) {
                            view = param.args[0].getClass().getName();
                        }
                    } catch (Throwable ignored) {
                    }
                    logPopup("WindowManagerGlobal窗口", view, param);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** Dialog 样式（悬浮窗主题）的 Activity：某些“更新弹窗”实际是透明 Activity。 */
    private void hookDialogThemeActivity(){
        try {
            XposedBridge.hookAllMethods(Activity.class, "onCreate", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    super.beforeHookedMethod(param);
                    try {
                        Activity a = (Activity) param.thisObject;
                        // 不做启动页排除：按用户要求，Dialog 主题的 Activity 一律记录
                        // （界面启动开关开着时本来也会记录，这里多打一条 [Dialog样式Activity] 便于筛选）。
                        android.util.TypedValue tv = new android.util.TypedValue();
                        boolean floating = a.getTheme() != null
                                && a.getTheme().resolveAttribute(android.R.attr.windowIsFloating, tv, true)
                                && tv.data != 0;
                        if (floating) {
                            logPopup("Dialog样式Activity", a.getClass().getName(), param);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private void hookSnackbar(){
        try {
            Class<?> c = XposedHelpers.findClass("com.google.android.material.snackbar.Snackbar", lpparam.classLoader);
            XposedBridge.hookAllMethods(c, "show", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    super.beforeHookedMethod(param);
                    logPopup("Snackbar", param.thisObject.getClass().getName(), param);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private void hookPopupMenu(String className){
        try {
            Class<?> c = XposedHelpers.findClass(className, lpparam.classLoader);
            XposedBridge.hookAllMethods(c, "show", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    super.beforeHookedMethod(param);
                    logPopup("PopupMenu", param.thisObject.getClass().getName(), param);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private void hookToast(){
        XposedBridge.hookAllMethods(Toast.class, "show", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                super.beforeHookedMethod(param);
                H.p(H.msg("Toast弹出",param.thisObject.getClass().getName(),putDetail(param,getStackTrace())));
            }
        });
    }

    private void hookActivityOnCreate(){
        XposedBridge.hookAllMethods(Activity.class, "onCreate", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                super.beforeHookedMethod(param);
                H.p(H.msg("界面启动",param.thisObject.getClass().getName(),putDetail(param,getStackTrace())));
            }
        });
    }

    private void hookActivitySkip(){
        XposedBridge.hookAllMethods(Instrumentation.class, "execStartActivity", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                super.beforeHookedMethod(param);
                Context who = (Context)param.args[0];
                IBinder contextThread = (IBinder)param.args[1];
                IBinder token = (IBinder)param.args[2];
                Activity target = (Activity)param.args[3];
                Intent intent = (Intent)param.args[4];
                int requestCode = (int)param.args[5];
                Bundle options = (Bundle)param.args[6];
                H.p(H.msg("将要跳转界面", JSONObject.parseObject(JSONObject.toJSONString(intent)),putDetail(param,getStackTrace())));
            }
        });
    }

    /** 已上报过的路径，避免同一路径反复刷屏；有上限防止无限增长。 */
    private final java.util.Set<String> fileSeen = new java.util.HashSet<String>();
    private static final int FILE_SEEN_MAX = 500;

    private void hookFiles(){
        XposedBridge.hookAllConstructors(File.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                super.beforeHookedMethod(param);
                if (param == null || param.args == null || param.args.length == 0) return;
                Object a0 = param.args[0];
                String path;
                if (a0 instanceof String) {
                    path = (String) a0;
                } else if (a0 instanceof File) {
                    path = a0.toString();
                } else {
                    return; // URI 等其它构造变体不记录
                }
                if (path == null || path.isEmpty()) return;
                if (isNoisyPath(path)) return;
                synchronized (fileSeen) {
                    if (fileSeen.contains(path)) return;
                    if (fileSeen.size() >= FILE_SEEN_MAX) return;
                    fileSeen.add(path);
                }
                // File 构造极高频：不再抓整条调用栈（堆栈+JSON 会瞬间打爆目标进程内存），
                // 同一路径仅首次上报。
                H.p(H.msg("访问存储", path, putDetail(null, new JSONArray())));
            }
        });
    }

    /** 过滤系统 / 类路径 / 自身目录等高频且无意义的 File 构造，避免刷屏与内存爆涨。 */
    private static boolean isNoisyPath(String p){
        return p.startsWith("/system/") || p.startsWith("/proc/") || p.startsWith("/dev/")
                || p.startsWith("/sys/") || p.startsWith("/apex/")
                || p.startsWith("/data/app/") || p.startsWith("/data/dalvik-cache/")
                || p.startsWith("/data/misc/") || p.startsWith("/data/local/tmp/")
                || p.indexOf("/cache/") >= 0
                || p.endsWith(".dex") || p.endsWith(".apk") || p.endsWith(".odex") || p.endsWith(".vdex")
                || p.startsWith("/data/user/0/xm.mhook.pro");
    }

    private void hookOnClick(){
        XposedHelpers.findAndHookMethod(View.class, "setOnClickListener", View.OnClickListener.class, new ViewOnClickListenerHooker());
    }

    private class ViewOnClickListenerHooker extends XC_MethodHook {

        @Override
        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
            super.beforeHookedMethod(param);
            final View.OnClickListener listener = (View.OnClickListener) param.args[0];
            View.OnClickListener newListener=new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                        XposedBridge.hookAllMethods(listener.getClass(), "onClick", new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                                super.beforeHookedMethod(param);
                                if (!param.thisObject.getClass().getName().startsWith("cn.mhook.mhook.xposed")){
                                    H.p(H.msg("点击事件触发",param.thisObject.getClass().getName(),putDetail(null,getStackTrace())));
                                }
                            }
                        });
                    if (listener==null){
                        return ;
                    }else{
                        listener.onClick(v);
                    }
                }
            };
            param.args[0]=newListener;
        }
    }


}
