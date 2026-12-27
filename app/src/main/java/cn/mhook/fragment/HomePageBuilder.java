package cn.mhook.fragment;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.tamsiree.rxkit.RxActivityTool;
import com.tamsiree.rxkit.RxAppTool;
import com.tamsiree.rxkit.RxSPTool;

import java.util.ArrayList;
import java.util.List;

import cn.mhook.activity.DonateActivity;
import cn.mhook.activity.UserAgreementActivity;
import cn.mhook.activity.ThanksActivity;
import cn.mhook.activity.SandboxDumpActivity;
import cn.mhook.activity.RootlessDumpActivity;
import cn.mhook.activity.ai.AiActivity;
import cn.mhook.activity.appxw.AppXWActivity;
import cn.mhook.activity.dump.DumpActivity;
import cn.mhook.activity.hook.HookActivity;
import cn.mhook.activity.mkfix.MKFixActivity;
import cn.mhook.activity.xp.XpModuleAiActivity;
import cn.mhook.mhook.R;

public class HomePageBuilder {

    public static final int PAGE_SHELL = 0;
    public static final int PAGE_HOOK = 1;
    public static final int PAGE_PATCH = 2;
    public static final int PAGE_SETTINGS = 3;
    /** 控制台首页。 */
    public static final int PAGE_CONSOLE = 4;
    /** 内存分析内联页。 */
    public static final int PAGE_DUMP = 10;
    /** 编号 11 原为「加固强度检测」，功能已下线，勿复用。 */
    public static final int PAGE_SANDBOX = 12;
    public static final int PAGE_SANDBOX_EBPF = 13;
    public static final int PAGE_SIGN = 14;
    public static final int PAGE_ROOTLESS = 15;
    public static final int PAGE_PROTECT = 16;
    public static final int PAGE_AI = 17;
    public static final int PAGE_HOOK_CFG = 18;
    public static final int PAGE_APPXW = 19;
    public static final int PAGE_XP = 20;
    public static final int PAGE_FRIDA = 21;
    public static final int PAGE_AGREEMENT = 22;
    public static final int PAGE_THANKS = 23;
    public static final int PAGE_DONATE = 24;
    public static final int PAGE_MKFIX = 25;
    /** 账号与积分。 */
    public static final int PAGE_CLOUD_ACCOUNT = 27;
    /** 编号 28 原为「云脱壳」，功能已从开源版本移除，勿复用。 */
    /** 注册账号。 */
    public static final int PAGE_CLOUD_REGISTER = 29;

    /** SoDump 内存脱壳（root 直读进程内存）。 */
    public static final int PAGE_SODUMP = 30;

    /** 编号 31 原为「压力测试」，功能已从开源版本移除，勿复用。 */

    /** 分享论坛（开关 key = forum，缺省开启）。 */
    public static final int PAGE_FORUM = 32;
    /** 编号 33 原为「云脱修」，功能已从开源版本移除，勿复用。 */
    /** 小工具：公众号文章转 Markdown。 */
    public static final int PAGE_WXMD = 34;
    // 35–39 预留给后续小工具（抽屉「小工具」分组直接追加，见 FunctionCatalog）

    public static View build(Context context, ViewGroup parent, int page) {
        View root = LayoutInflater.from(context).inflate(R.layout.fragment_home, parent, false);

        RecyclerView recycler = root.findViewById(R.id.recycler);
        if (page == PAGE_SETTINGS) {
            recycler.setLayoutManager(new LinearLayoutManager(context));
            GlassListAdapter adapter = new GlassListAdapter(R.layout.item_glass_list, buildSettings(context));
            adapter.setToggleState(cn.mhook.App.enable("debug"));
            adapter.setToggleListener(new GlassListAdapter.ToggleListener() {
                @Override
                public boolean onToggle(boolean desired) {
                    cn.mhook.App.setEnable("debug", desired);
                    boolean ok = cn.mhook.App.enable("debug") == desired;
                    if (ok) {
                        cn.mhook.widget.GlassToast.info(context, desired ? "已启用调试" : "已禁用调试");
                    } else {
                        cn.mhook.widget.GlassToast.warning(context, desired ? "调试模式开启失败" : "调试模式关闭失败");
                    }
                    return ok;
                }
            });
            recycler.setAdapter(adapter);
        } else {
            GridLayoutManager grid = new GridLayoutManager(context, 2);
            recycler.setLayoutManager(grid);
            int spacing = (int) (8 * context.getResources().getDisplayMetrics().density);
            recycler.addItemDecoration(new GridSpacingDecoration(2, spacing));
            recycler.setPadding(dp(context, 4), dp(context, 8), dp(context, 4), dp(context, 96));
            recycler.setAdapter(new GlassCardAdapter(R.layout.item_glass_card, buildGrid(context, page)));
        }
        return root;
    }

    private static int dp(Context context, float value) {
        return (int) (value * context.getResources().getDisplayMetrics().density);
    }

    private static List<GlassItem> buildGrid(Context context, int page) {
        List<GlassItem> list = new ArrayList<>();
        int blue = context.getResources().getColor(R.color.md_primary);
        int green = context.getResources().getColor(R.color.md_success);
        int violet = context.getResources().getColor(R.color.md_primary);
        int indigo = context.getResources().getColor(R.color.md_primary);
        int orange = context.getResources().getColor(R.color.md_primary);
        int pink = context.getResources().getColor(R.color.md_danger);
        int cyan = context.getResources().getColor(R.color.md_primary);

        switch (page) {
            case PAGE_HOOK:
                list.add(new GlassItem("自定义Hook", "添加和管理自定义Hook",
                        R.drawable.ic_hook, blue, "需Xposed", orange, GlassItem.TYPE_NAV, new View.OnClickListener() {
                            @Override public void onClick(View v) { RxActivityTool.skipActivity(context, HookActivity.class); }
                        }));
                list.add(new GlassItem("应用行为控制", "分析和控制应用的操作行为",
                        R.drawable.ic_control, violet, "需Xposed", orange, GlassItem.TYPE_NAV, new View.OnClickListener() {
                            @Override public void onClick(View v) { RxActivityTool.skipActivity(context, AppXWActivity.class); }
                        }));
                list.add(new GlassItem("XP模块分析", "分析XP模块APK并导入Hook配置",
                        R.drawable.ic_xp, indigo, "AI", blue, GlassItem.TYPE_NAV, new View.OnClickListener() {
                            @Override public void onClick(View v) { RxActivityTool.skipActivity(context, XpModuleAiActivity.class); }
                        }));
                list.add(new GlassItem("动态调试", "托管 frida-server / 运行时调试",
                        R.drawable.ic_bug, cyan, "需Root", orange, GlassItem.TYPE_NAV, new View.OnClickListener() {
                            @Override public void onClick(View v) { RxActivityTool.skipActivity(context, cn.mhook.activity.debug.FridaDebugActivity.class); }
                        }));
                break;
            case PAGE_PATCH:
                list.add(new GlassItem("MK热修复", "无感知修复异常",
                        R.drawable.ic_fix, orange, "需Xposed", orange, GlassItem.TYPE_NAV, new View.OnClickListener() {
                            @Override public void onClick(View v) { RxActivityTool.skipActivity(context, MKFixActivity.class); }
                        }));
                list.add(new GlassItem("应用分析", "AI生成Hook配置 / 自动改包",
                        R.drawable.ic_analyze, pink, "AI", blue, GlassItem.TYPE_NAV, new View.OnClickListener() {
                            @Override public void onClick(View v) { RxActivityTool.skipActivity(context, AiActivity.class); }
                        }));
                list.add(new GlassItem("应用保护", "多档位加固：混淆 / 抽取 / VMP / 反调试 / 自校验，支持自有签名",
                        R.drawable.ic_shield, violet, "加固", orange, GlassItem.TYPE_NAV, new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                RxActivityTool.skipActivity(context, cn.mhook.protect.ProtectActivity.class);
                            }
                        }));
                break;
            case PAGE_SHELL:
            default:
                list.add(new GlassItem("内存分析", "纯Java内存分析，dump加固后的dex",
                        R.drawable.ic_shield, cyan, "需Xposed", orange, GlassItem.TYPE_NAV, new View.OnClickListener() {
                            @Override public void onClick(View v) { RxActivityTool.skipActivity(context, DumpActivity.class); }
                        }));
                list.add(new GlassItem("eBPF深度调试", "内核态 uprobe 被动抓取已执行的 dex 并回填抽取方法，适合抽取壳",
                        R.drawable.ic_bug, violet, "需root", orange, GlassItem.TYPE_NAV, new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                android.content.Intent i = new android.content.Intent(context, SandboxDumpActivity.class);
                                i.putExtra("ebpf", true);
                                context.startActivity(i);
                            }
                        }));
                list.add(new GlassItem("沙箱分析", "选APK自动装入沙箱运行并dump，主动加载+补码回收，全程免root",
                        R.drawable.ic_sandbox, green, "免root", green, GlassItem.TYPE_NAV, new View.OnClickListener() {
                            @Override public void onClick(View v) { RxActivityTool.skipActivity(context, SandboxDumpActivity.class); }
                        }));
                list.add(new GlassItem("重打包分析", "NPatch注入动态分析模块并重签名，安装运行即自动动态分析",
                        R.drawable.ic_sandbox, orange, "免root", orange, GlassItem.TYPE_NAV, new View.OnClickListener() {
                            @Override public void onClick(View v) { RxActivityTool.skipActivity(context, RootlessDumpActivity.class); }
                        }));
                list.add(new GlassItem("签名强度检测", "选APK选模式签名强度检测并重签名，输出Download/mhook_dump",
                        R.drawable.ic_shield, cyan, "免root", cyan, GlassItem.TYPE_NAV, new View.OnClickListener() {
                            @Override public void onClick(View v) { RxActivityTool.skipActivity(context, cn.mhook.activity.SignBypassActivity.class); }
                        }));
                break;
        }
        return list;
    }

    private static List<GlassItem> buildSettings(Context context) {
        List<GlassItem> list = new ArrayList<>();
        String version = "v" + RxAppTool.getAppVersionName(context, context.getPackageName());
        // 设置页图标统一用主色，避免彩色小块破坏蓝灰主题
        int accent = context.getResources().getColor(R.color.md_primary);
        int red = accent, blue = accent, violet = accent, pink = accent, orange = accent, cyan = accent;

        list.add(new GlassItem("检测更新", version, R.drawable.ic_fix, blue,
                null, 0, GlassItem.TYPE_NAV, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (context instanceof android.app.Activity) {
                            cn.mhook.update.UpdateManager.checkAndShow((android.app.Activity) context, true);
                        }
                    }
                }));
        list.add(new GlassItem("用户协议", "重新阅读用户协议与使用需知", R.drawable.ic_doc, violet,
                null, 0, GlassItem.TYPE_NAV, new View.OnClickListener() {
                    @Override public void onClick(View v) { openInlinePage(context, PAGE_AGREEMENT); }
                }));
        list.add(new GlassItem("感谢项目", "本应用基于以下开源项目构建", R.drawable.ic_heart, pink,
                null, 0, GlassItem.TYPE_NAV, new View.OnClickListener() {
                    @Override public void onClick(View v) { openInlinePage(context, PAGE_THANKS); }
                }));
        list.add(new GlassItem("推介-HookNext", "基于 LSPosed 的安卓 Hook 工具", R.drawable.ic_hook, blue,
                null, 0, GlassItem.TYPE_NAV, new View.OnClickListener() {
                    @Override public void onClick(View v) { openUrl(context, "https://hooknext.me"); }
                }));
        list.add(new GlassItem("打赏支持", null, R.drawable.ic_gift, orange,
                null, 0, GlassItem.TYPE_NAV, new View.OnClickListener() {
                    @Override public void onClick(View v) { openInlinePage(context, PAGE_DONATE); }
                }));
        list.add(new GlassItem("加入交流群", "点击加入 QQ 交流群", R.mipmap.ic_messaging_posttype_chat, blue,
                null, 0, GlassItem.TYPE_NAV, new View.OnClickListener() {
                    @Override public void onClick(View v) { openUrl(context, "https://qm.qq.com/q/OPyOkq7y4o"); }
                }));
        return list;
    }

    /** 设置页里的条目直接在主界面内容区打开，不再另起 Activity。 */
    private static void openInlinePage(Context context, int page) {
        if (context instanceof cn.mhook.activity.MainActivity) {
            ((cn.mhook.activity.MainActivity) context).openInlinePage(page);
        }
    }

    /** 用浏览器打开链接。 */
    public static void openUrl(Context context, String url) {
        try {
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse(url));
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
        } catch (Throwable t) {
            cn.mhook.widget.GlassToast.error(context, "无法打开链接：" + url);
        }
    }
}
