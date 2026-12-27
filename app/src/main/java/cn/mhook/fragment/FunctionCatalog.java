package cn.mhook.fragment;

import android.app.Activity;
import android.content.Intent;

import com.tamsiree.rxkit.RxActivityTool;

import java.util.ArrayList;
import java.util.List;

import cn.mhook.activity.RootlessDumpActivity;
import cn.mhook.activity.SignBypassActivity;
import cn.mhook.activity.appxw.AppXWActivity;
import cn.mhook.activity.hook.HookActivity;
import cn.mhook.activity.mkfix.MKFixActivity;
import cn.mhook.mhook.R;

/**
 * 功能目录：主页与侧边栏共用同一份数据，避免两处各写一遍。
 */
public class FunctionCatalog {

    public static class Section {
        public final String title;
        public final List<NavEntry> entries = new ArrayList<>();

        public Section(String title) {
            this.title = title;
        }
    }

    public static List<Section> build(final Activity a) {
        List<Section> sections = new ArrayList<>();

        Section home = new Section("账户");
        home.entries.add(new NavEntry("console", "控制台", "产物、状态与快捷入口",
                R.drawable.ic_app_grid, null, HomePageBuilder.PAGE_CONSOLE, null));
        home.entries.add(new NavEntry("forum", "分享论坛", "帖子、评论，和工作台同一账号",
                R.drawable.ic_forum, "社区", HomePageBuilder.PAGE_FORUM, null));
        sections.add(home);

        Section dump = new Section("动态分析");
        dump.entries.add(new NavEntry("dump", "内存分析", "纯 Java 内存 dump 加固后的 dex",
                R.drawable.ic_memory, "Xposed", HomePageBuilder.PAGE_DUMP, null));
        dump.entries.add(new NavEntry("ebpf", "eBPF 深度调试", "内核态抓取已执行 dex 并回填抽取方法",
                R.drawable.ic_bug, "root", HomePageBuilder.PAGE_SANDBOX_EBPF, null));
        dump.entries.add(new NavEntry("sandbox", "沙箱分析", "装入沙箱运行并 dump，主动加载+补码回收",
                R.drawable.ic_archive, "免root", HomePageBuilder.PAGE_SANDBOX, null));
        dump.entries.add(new NavEntry("rootless", "重打包分析", "NPatch 注入分析模块，装完即自动 dump",
                R.drawable.ic_shield, "免root", HomePageBuilder.PAGE_ROOTLESS, null));
        dump.entries.add(new NavEntry("sign", "签名强度检测", "检测签名强度并按模式重签",
                R.drawable.ic_verified, "免root", HomePageBuilder.PAGE_SIGN, null));
        dump.entries.add(new NavEntry("sodump", "SoDump 内存脱壳", "root 直读进程内存，导出 SO 与 dex",
                R.drawable.ic_memory, "root", HomePageBuilder.PAGE_SODUMP, null));
        sections.add(dump);

        Section hook = new Section("Hook 与调试");
        hook.entries.add(new NavEntry("hook", "自定义 Hook", "添加和管理自定义 Hook 配置", R.drawable.ic_hook, "Xposed", HomePageBuilder.PAGE_HOOK_CFG, null));
        hook.entries.add(new NavEntry("appxw", "应用行为控制", "分析和控制应用的操作行为", R.drawable.ic_control, "Xposed", HomePageBuilder.PAGE_APPXW, null));
        sections.add(hook);

        Section fix = new Section("修复与保护");
        fix.entries.add(new NavEntry("mkfix", "MK 热修复", "无感知修复异常", R.drawable.ic_fix, "Xposed", HomePageBuilder.PAGE_MKFIX, null));
        sections.add(fix);

        // 云端服务分组（云脱壳 / 云脱修 / 压力测试）已从开源版本移除，不再提供入口。

        // 小工具：后续新增工具在此追加 NavEntry（PAGE_* 常量从 35 顺延），抽屉会自动排布
        Section tools = new Section("小工具");
        tools.entries.add(new NavEntry("wxmd", "公众号转 Markdown",
                "公众号文章转 Markdown，支持图床转存与 AI 改写",
                R.drawable.ic_doc, "实用", HomePageBuilder.PAGE_WXMD, null));
        sections.add(tools);

        // 设置与关于放最后，日常用不到
        Section settings = new Section("设置");
        settings.entries.add(new NavEntry("settings", "设置与关于", "调试开关、AI、MCP、更新",
                R.drawable.ic_setting, null, HomePageBuilder.PAGE_SETTINGS, null));
        sections.add(settings);

        return sections;
    }
}
