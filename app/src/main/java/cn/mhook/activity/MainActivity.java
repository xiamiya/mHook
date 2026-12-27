package cn.mhook.activity;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.TextView;

import com.tamsiree.rxkit.RxAppTool;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import cn.mhook.fragment.ConsolePageBuilder;
import cn.mhook.fragment.DrawerBuilder;
import cn.mhook.fragment.FeaturePageBuilder;
import cn.mhook.fragment.FunctionCatalog;
import cn.mhook.fragment.HomePageBuilder;
import cn.mhook.fragment.NavEntry;
import cn.mhook.fragment.page.AppXWPage;
import cn.mhook.fragment.page.CloudAccountPage;
import cn.mhook.fragment.page.CloudRegisterPage;
import cn.mhook.fragment.page.DonatePage;
import cn.mhook.fragment.page.MKFixPage;
import cn.mhook.fragment.page.HookPage;
import cn.mhook.fragment.page.RootlessDumpPage;
import cn.mhook.fragment.page.DumpPage;
import cn.mhook.fragment.page.SandboxPage;
import cn.mhook.fragment.page.SignBypassPage;
import cn.mhook.fragment.page.SoDumpPage;
import cn.mhook.fragment.page.XpNoticePage;
import cn.mhook.fragment.page.TextPage;
import cn.mhook.fragment.page.InlinePage;
import cn.mhook.mData;
import cn.mhook.mhook.EventMessage;
import cn.mhook.mhook.R;

/**
 * 单页外壳：顶栏 + 侧边栏 + 内容区。
 * 侧边栏选中哪个功能，内容区就换成那个功能的界面，不再另起 Activity。
 */
public class MainActivity extends Activity {

    public static Activity activity;

    private View drawer;
    private View scrim;
    private FrameLayout contentHost;
    private TextView titleView;

    private boolean drawerOpened;
    private int drawerWidth;
    /** 上次画侧边栏时的远端配置版本，配置更新后重画。 */
    private int gateVersion = -1;

    private List<FunctionCatalog.Section> sections = new ArrayList<>();
    /** 当前内联页（需要接收 onActivityResult 的页面）。 */
    private InlinePage currentInline;
    /** 内容区返回栈：元素是 Integer（内联页）或 NavEntry（功能说明页）。 */
    private final List<Object> stack = new ArrayList<>();


    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        activity = this;
        setContentView(R.layout.activity_main);

        EventBus.getDefault().register(this);

        titleView = findViewById(R.id.md_title);
        contentHost = findViewById(R.id.md_content);
        drawer = findViewById(R.id.md_drawer);
        scrim = findViewById(R.id.md_scrim);
        drawerWidth = (int) (304 * getResources().getDisplayMetrics().density);
        drawer.setTranslationX(-drawerWidth);

        renderCatalog();
        setupAppBar();
        showPage(HomePageBuilder.PAGE_CONSOLE, true);

        new Handler().postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    if (MainActivity.this.isFinishing() || MainActivity.this.isDestroyed()) {
                        return;
                    }
                    // 只在启动时查更新；公告改到「控制台」页面里弹（NoticeManager 自己按
                    // 正文 version 去重，同一条公告不会重复打扰）。
                    cn.mhook.update.UpdateManager.checkAndShow(MainActivity.this, false, null);
                } catch (Throwable ignored) {
                }
            }
        }, 2500);

        startAppInfo();
        openPageFromIntent(getIntent());
    }

    /** 调试入口：am start ... --es page hook / appxw / rootless … 直接打开对应内联页。 */
    private void openPageFromIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        String name = intent.getStringExtra("page");
        if (name == null) {
            return;
        }
        int page;
        switch (name) {
            case "console": page = HomePageBuilder.PAGE_CONSOLE; break;
            case "settings": page = HomePageBuilder.PAGE_SETTINGS; break;
            case "dump": page = HomePageBuilder.PAGE_DUMP; break;
            case "sandbox": page = HomePageBuilder.PAGE_SANDBOX; break;
            case "ebpf": page = HomePageBuilder.PAGE_SANDBOX_EBPF; break;
            case "sign": page = HomePageBuilder.PAGE_SIGN; break;
            case "sodump": page = HomePageBuilder.PAGE_SODUMP; break;
            case "rootless": page = HomePageBuilder.PAGE_ROOTLESS; break;
            case "hook": page = HomePageBuilder.PAGE_HOOK_CFG; break;
            case "appxw": page = HomePageBuilder.PAGE_APPXW; break;
            case "agreement": page = HomePageBuilder.PAGE_AGREEMENT; break;
            case "thanks": page = HomePageBuilder.PAGE_THANKS; break;
            case "donate": page = HomePageBuilder.PAGE_DONATE; break;
            case "account": page = HomePageBuilder.PAGE_CLOUD_ACCOUNT; break;
            case "register": page = HomePageBuilder.PAGE_CLOUD_REGISTER; break;
            case "mkfix": page = HomePageBuilder.PAGE_MKFIX; break;
            case "forum": page = HomePageBuilder.PAGE_FORUM; break;
            case "wxmd": page = HomePageBuilder.PAGE_WXMD; break;
            default: return;
        }
        showPage(page, true);
    }

    private void setupAppBar() {
        View menu = findViewById(R.id.md_btn_menu);
        if (menu != null) {
            menu.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (drawerOpened) {
                        closeDrawer();
                    } else {
                        openDrawer();
                    }
                }
            });
        }
        View search = findViewById(R.id.md_btn_search);
        if (search != null) {
            search.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showSearch();
                }
            });
        }
        View more = findViewById(R.id.md_btn_more);
        if (more != null) {
            more.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showMoreMenu(v);
                }
            });
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 注意：这里**不**拉远端功能开关。控制台/设置页是纯本地页，
        // 进前台就请求服务器既费流量也没必要；配置只在“打开侧边栏”时刷新。
    }

    /** 侧边栏 + 搜索共用同一份目录。 */
    private void renderCatalog() {
        // 远端开关 + 积分门槛过滤：服务端关掉的功能不会出现在侧边栏，也不会被搜索到
        java.util.List<FunctionCatalog.Section> all = FunctionCatalog.build(this);
        java.util.List<FunctionCatalog.Section> shown = new java.util.ArrayList<>();
        for (FunctionCatalog.Section s : all) {
            FunctionCatalog.Section keep = new FunctionCatalog.Section(s.title);
            for (NavEntry e : s.entries) {
                if (cn.mhook.cloud.FeatureGate.visible(this, e.key)) {
                    keep.entries.add(e);
                }
            }
            if (!keep.entries.isEmpty()) {
                shown.add(keep);
            }
        }
        sections = shown;
        gateVersion = cn.mhook.cloud.FeatureGate.configVersion();
        View items = findViewById(R.id.md_drawer_items);
        if (!(items instanceof LinearLayout)) {
            return;
        }
        DrawerBuilder.render(this, (LinearLayout) items, sections, new DrawerBuilder.OnEntryClick() {
            @Override
            public void onClick(final NavEntry entry) {
                closeDrawer();
                contentHost.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        openEntry(entry, true);
                    }
                }, 180);
            }
        });

        TextView name = findViewById(R.id.md_user_name);
        TextView sub = findViewById(R.id.md_user_sub);
        View.OnClickListener toAccount = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeDrawer();
                openInlinePage(HomePageBuilder.PAGE_CLOUD_ACCOUNT);
            }
        };
        if (name != null) {
            name.setOnClickListener(toAccount);
            // 整个头像+账号块都可点，别只让文字可点
            View headerBlock = (View) name.getParent();
            if (headerBlock != null) {
                headerBlock.setOnClickListener(toAccount);
                View outer = (View) headerBlock.getParent();
                if (outer != null) {
                    outer.setOnClickListener(toAccount);
                }
            }
        }
        updateAccountHeader();
        if (scrim != null) {
            scrim.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    closeDrawer();
                }
            });
        }
    }

    /** 抽屉头部：账号 / 积分 / 激活状态（版本号不再展示）。 */
    private void updateAccountHeader() {
        TextView name = findViewById(R.id.md_user_name);
        TextView sub = findViewById(R.id.md_user_sub);
        boolean logged = cn.mhook.cloud.CloudApi.loggedIn(this);
        if (name != null) {
            boolean vip = logged && cn.mhook.cloud.CloudApi.vipActive(this);
            name.setCompoundDrawablesWithIntrinsicBounds(0, 0, 0, 0);
            name.setText(cn.mhook.widget.VipBadge.name(this,
                    logged ? cn.mhook.cloud.CloudApi.userName(this) : "未登录", vip));
        }
        if (sub != null) {
            sub.setText(logged
                    ? (cn.mhook.cloud.CloudApi.credits(this) + " 积分")
                    : "点此登录");
        }
    }

    /** 打开一条目录项：内联页直接换内容，未内联的功能显示说明页。 */
    private void openEntry(NavEntry entry, boolean push) {
        // 侧边栏可能是配置变更前画的，点的时候再校一次
        String reason = cn.mhook.cloud.FeatureGate.reason(this, entry.key);
        if (reason != null) {
            cn.mhook.widget.GlassToast.warning(this, reason);
            renderCatalog();
            return;
        }
        if (entry.page >= 0) {
            showPage(entry.page, push);
        } else {
            showFeature(entry, push);
        }
    }

    private void showPage(int page, boolean push) {
        if (contentHost == null) {
            return;
        }
        // 远端开关：服务端关闭 / 积分不够的功能，连深链跳转也拦住
        String gateReason = cn.mhook.cloud.FeatureGate.reason(
                this, cn.mhook.cloud.FeatureGate.keyForPage(page));
        if (gateReason != null) {
            cn.mhook.widget.GlassToast.warning(this, gateReason);
            return;
        }
        // 小工具独立 Activity：不占用主界面内联页栈，返回后仍停在原页面
        if (page == HomePageBuilder.PAGE_WXMD) {
            try {
                startActivity(new Intent(this, cn.mhook.tools.wxmd.WeChatToMdActivity.class));
            } catch (Throwable t) {
                cn.mhook.widget.GlassToast.warning(this, "打开失败：" + t.getClass().getSimpleName());
            }
            return;
        }
        // 未授权时：先回主页，再打开授权页，返回时落在控制台而不是上一个页面
        View v;
        if (currentInline != null) {
            try {
                currentInline.onRelease();
            } catch (Throwable ignored) {
            }
            currentInline = null;
        }
        if (page == HomePageBuilder.PAGE_CONSOLE) {
            v = ConsolePageBuilder.build(this, contentHost);
        } else {
            InlinePage inline = inlinePageFor(page);
            if (inline != null) {
                currentInline = inline;
                v = inline.getView();
            } else {
                v = HomePageBuilder.build(this, contentHost, page);
            }
        }
        contentHost.removeAllViews();
        // 模块状态只影响一条非阻断提示条，不再拦截功能页：
        // LSPosed 不允许把模块自身加入作用域，用「本进程是否被注入」拦截会把用户挡在功能外面。
        boolean needXpTip = isXpDependentPage(page) && !cn.mhook.xp.XpGuard.available();
        if (needXpTip) {
            int h = (int) (44 * getResources().getDisplayMetrics().density);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            lp.topMargin = h;
            contentHost.addView(v, lp);
            contentHost.addView(buildXpBanner(page),
                    new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, h, Gravity.TOP));
        } else {
            contentHost.addView(v, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        if (currentInline != null) {
            try {
                currentInline.onShow();
            } catch (Throwable ignored) {
            }
        }
        if (titleView != null) {
            titleView.setText(pageTitle(page));
        }
        if (push) {
            stack.add(page);
        }
    }

    /** 内联页工厂：所有已迁移的功能页都在这里按 page 常量实例化。 */
    /** 供设置页等内部入口直接在主界面打开内联页。 */
    public void openInlinePage(int page) {
        showPage(page, true);
    }

    /**
     * 模块状态不再拦截功能页：LSPosed 不允许把模块自身加入作用域，
     * 「本进程是否被注入」这个判据永远不成立，拿它拦截只会把用户挡在功能外面。
     * 功能页照常进入，未确认激活时由 showPage 在顶部叠一条非阻断提示条。
     */
    private InlinePage xpGuard(int page, String feature) {
        return null;
    }

    private InlinePage xpFallback(Throwable t, String feature) {
        return XpNoticePage.create(this, contentHost, feature, String.valueOf(t));
    }

    private static boolean isXpDependentPage(int page) {
        return page == HomePageBuilder.PAGE_DUMP
                || page == HomePageBuilder.PAGE_HOOK_CFG
                || page == HomePageBuilder.PAGE_APPXW
                || page == HomePageBuilder.PAGE_MKFIX;
    }

    private static String xpFeature(int page) {
        switch (page) {
            case HomePageBuilder.PAGE_DUMP:
                return "内存分析";
            case HomePageBuilder.PAGE_HOOK_CFG:
                return "自定义 Hook";
            case HomePageBuilder.PAGE_APPXW:
                return "应用行为控制";
            case HomePageBuilder.PAGE_MKFIX:
                return "MK 热修复";
            default:
                return "该功能";
        }
    }

    private View buildXpBanner(final int page) {
        TextView tip = new TextView(this);
        tip.setBackgroundResource(R.drawable.md_card_bg);
        tip.setTextColor(getResources().getColor(R.color.md_warning));
        tip.setTextSize(13f);
        tip.setGravity(Gravity.CENTER_VERTICAL);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        tip.setPadding(pad, 0, pad, 0);
        tip.setSingleLine(true);
        tip.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tip.setText("模块状态未确认 · 作用域只需勾选目标应用，点此查看说明");
        tip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showXpNotice(page);
            }
        });
        return tip;
    }

    private void showXpNotice(final int page) {
        if (currentInline != null) {
            try {
                currentInline.onRelease();
            } catch (Throwable ignored) {
            }
            currentInline = null;
        }
        final String feature = xpFeature(page);
        XpNoticePage notice = XpNoticePage.create(this, contentHost, feature, null,
                new Runnable() {
                    @Override
                    public void run() {
                        openInlinePage(page);
                    }
                });
        currentInline = notice;
        View v = notice.getView();
        contentHost.removeAllViews();
        contentHost.addView(v, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (titleView != null) {
            titleView.setText(feature + " · 模块状态");
        }
    }

    private InlinePage inlinePageFor(int page) {
        try {
            return inlinePageForInner(page);
        } catch (Throwable t) {
            return errorPage(page, t);
        }
    }

    /** 页面构建失败时的兜底页：宁可显示原因，也不要整个 App 闪退。 */
    private InlinePage errorPage(final int page, final Throwable t) {
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, pad);
        box.setBackgroundColor(getResources().getColor(R.color.md_bg));

        TextView t1 = new TextView(this);
        t1.setText(pageTitle(page) + " 打开失败");
        t1.setTextColor(getResources().getColor(R.color.md_text_primary));
        t1.setTextSize(16f);
        t1.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        box.addView(t1);

        TextView t2 = new TextView(this);
        t2.setText(t.getClass().getSimpleName() + "\n"
                + (t.getMessage() == null ? "（无详细信息）" : t.getMessage()));
        t2.setTextColor(getResources().getColor(R.color.md_text_secondary));
        t2.setTextSize(13f);
        t2.setPadding(0, pad / 2, 0, pad / 2);
        t2.setTextIsSelectable(true);
        box.addView(t2);

        TextView t3 = new TextView(this);
        t3.setText("已写入 Download/mhook_dump/crash_*.txt，可把该文件发给开发者定位。");
        t3.setTextColor(getResources().getColor(R.color.md_text_tertiary));
        t3.setTextSize(12f);
        box.addView(t3);

        return new InlinePage() {
            @Override
            public View getView() {
                return box;
            }

            @Override
            public void onActivityResult(int requestCode, int resultCode, Intent data) {
            }
        };
    }

    private InlinePage inlinePageForInner(int page) {
        InlinePage g;
        switch (page) {
            case HomePageBuilder.PAGE_DUMP:
                g = xpGuard(page, "内存分析");
                if (g != null) return g;
                try {
                    return DumpPage.create(this, contentHost);
                } catch (Throwable t) {
                    return xpFallback(t, "内存分析");
                }
            case HomePageBuilder.PAGE_SANDBOX:
                return SandboxPage.create(this, contentHost, false);
            case HomePageBuilder.PAGE_SANDBOX_EBPF:
                return SandboxPage.create(this, contentHost, true);
            case HomePageBuilder.PAGE_SIGN:
                return SignBypassPage.create(this, contentHost);
            case HomePageBuilder.PAGE_SODUMP:
                return SoDumpPage.create(this, contentHost);
            case HomePageBuilder.PAGE_ROOTLESS:
                return RootlessDumpPage.create(this, contentHost);
            case HomePageBuilder.PAGE_HOOK_CFG:
                g = xpGuard(page, "自定义 Hook");
                if (g != null) return g;
                try {
                    return HookPage.create(this, contentHost);
                } catch (Throwable t) {
                    return xpFallback(t, "自定义 Hook");
                }
            case HomePageBuilder.PAGE_APPXW:
                g = xpGuard(page, "应用行为控制");
                if (g != null) return g;
                try {
                    return AppXWPage.create(this, contentHost);
                } catch (Throwable t) {
                    return xpFallback(t, "应用行为控制");
                }
            case HomePageBuilder.PAGE_MKFIX:
                g = xpGuard(page, "MK 热修复");
                if (g != null) return g;
                try {
                    return MKFixPage.create(this, contentHost);
                } catch (Throwable t) {
                    return xpFallback(t, "MK 热修复");
                }
            case HomePageBuilder.PAGE_CLOUD_ACCOUNT:
                return CloudAccountPage.create(this, contentHost);
            case HomePageBuilder.PAGE_FORUM:
                return cn.mhook.fragment.page.ForumPage.create(this, contentHost);
            case HomePageBuilder.PAGE_CLOUD_REGISTER:
                return CloudRegisterPage.create(this, contentHost);
            case HomePageBuilder.PAGE_AGREEMENT:
                return TextPage.create(this, contentHost, getString(R.string.mianze));
            case HomePageBuilder.PAGE_THANKS:
                return TextPage.create(this, contentHost, ThanksActivity.buildThanks());
            case HomePageBuilder.PAGE_DONATE:
                return DonatePage.create(this, contentHost);
            default:
                return null;
        }
    }

    private void showFeature(NavEntry entry, boolean push) {
        if (contentHost == null) {
            return;
        }
        View v = FeaturePageBuilder.build(this, contentHost, entry);
        contentHost.removeAllViews();
        contentHost.addView(v, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (currentInline != null) {
            try {
                currentInline.onShow();
            } catch (Throwable ignored) {
            }
        }
        if (titleView != null) {
            titleView.setText(entry.title);
        }
        if (push) {
            stack.add(entry);
        }
    }

    private String pageTitle(int page) {
        switch (page) {
            case HomePageBuilder.PAGE_SHELL:
                return "动态分析";
            case HomePageBuilder.PAGE_PATCH:
                return "应用修复";
            case HomePageBuilder.PAGE_SETTINGS:
                return "设置";
            case HomePageBuilder.PAGE_DUMP:
                return "内存分析";
            case HomePageBuilder.PAGE_SANDBOX:
                return "沙箱分析";
            case HomePageBuilder.PAGE_SANDBOX_EBPF:
                return "eBPF 深度调试";
            case HomePageBuilder.PAGE_SIGN:
                return "签名强度检测";
            case HomePageBuilder.PAGE_SODUMP:
                return "SoDump 内存脱壳";
            case HomePageBuilder.PAGE_ROOTLESS:
                return "重打包分析";
            case HomePageBuilder.PAGE_HOOK_CFG:
                return "自定义 Hook";
            case HomePageBuilder.PAGE_APPXW:
                return "应用行为控制";
            case HomePageBuilder.PAGE_MKFIX:
                return "MK 热修复";
            case HomePageBuilder.PAGE_CLOUD_ACCOUNT:
                return "账号与积分";
            case HomePageBuilder.PAGE_CLOUD_REGISTER:
                return "注册账号";
            case HomePageBuilder.PAGE_AGREEMENT:
                return "用户协议";
            case HomePageBuilder.PAGE_THANKS:
                return "感谢项目";
            case HomePageBuilder.PAGE_DONATE:
                return "打赏支持";
            case HomePageBuilder.PAGE_WXMD:
                return "公众号转 Markdown";
            case HomePageBuilder.PAGE_FORUM:
                return "分享论坛";
            case HomePageBuilder.PAGE_CONSOLE:
            default:
                return "控制台";
        }
    }

    private void openDrawer() {
        if (drawerOpened) {
            return;
        }
        updateAccountHeader();
        // 网络可能刚变：先重判在线状态，离线时云端功能直接不显示
        cn.mhook.cloud.FeatureGate.invalidateNetwork();
        // 先把本地缓存/积分画出来（不发请求），再按需刷新远端配置
        renderCatalog();
        // 每次打开抽屉都强制拉一次远端开关（ETag 未变更只收 304，几乎不费流量）
        cn.mhook.cloud.FeatureGate.refreshAsync(this, true, new Runnable() {
            @Override
            public void run() {
                if (!isFinishing() && !isDestroyed()
                        && cn.mhook.cloud.FeatureGate.configVersion() != gateVersion) {
                    renderCatalog();
                }
            }
        });
        drawerOpened = true;
        scrim.setVisibility(View.VISIBLE);
        scrim.setAlpha(0f);
        scrim.animate().alpha(1f).setDuration(200).start();
        drawer.animate().translationX(0f).setDuration(220).start();
    }

    private void closeDrawer() {
        if (!drawerOpened) {
            return;
        }
        drawerOpened = false;
        drawer.animate().translationX(-drawerWidth).setDuration(220).start();
        scrim.animate().alpha(0f).setDuration(200).withEndAction(new Runnable() {
            @Override
            public void run() {
                scrim.setVisibility(View.GONE);
            }
        }).start();
    }

    /** 功能搜索：过滤目录里的全部条目。 */
    private void showSearch() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, 0);

        final EditText input = new EditText(this);
        input.setHint("搜索功能，例如：脱壳 / Hook / 过签");
        input.setSingleLine(true);
        box.addView(input, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        final ListView list = new ListView(this);
        final List<NavEntry> shown = new ArrayList<>();
        final ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_list_item_1, new ArrayList<String>());
        list.setAdapter(adapter);
        box.addView(list, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (int) (300 * getResources().getDisplayMetrics().density)));

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("搜索功能")
                .setView(box)
                .setNegativeButton("关闭", null)
                .create();

        final Runnable refresh = new Runnable() {
            @Override
            public void run() {
                String q = input.getText().toString().trim().toLowerCase(Locale.ROOT);
                shown.clear();
                adapter.clear();
                for (FunctionCatalog.Section s : sections) {
                    for (NavEntry e : s.entries) {
                        if (q.isEmpty() || e.title.toLowerCase(Locale.ROOT).contains(q)
                                || (e.subtitle != null && e.subtitle.toLowerCase(Locale.ROOT).contains(q))) {
                            shown.add(e);
                            adapter.add(e.title);
                        }
                    }
                }
                adapter.notifyDataSetChanged();
            }
        };
        input.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                refresh.run();
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> parent, View view, int position, long id) {
                if (position < 0 || position >= shown.size()) {
                    return;
                }
                NavEntry entry = shown.get(position);
                dialog.dismiss();
                openEntry(entry, true);
            }
        });
        refresh.run();
        dialog.show();
    }

    private void showMoreMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, "设置");
        menu.getMenu().add(0, 2, 1, "检查更新");
        menu.getMenu().add(0, 3, 2, "感谢项目");
        menu.getMenu().add(0, 4, 3, "打赏支持");
        menu.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(android.view.MenuItem item) {
                switch (item.getItemId()) {
                    case 1:
                        showPage(HomePageBuilder.PAGE_SETTINGS, true);
                        return true;
                    case 2:
                        cn.mhook.update.UpdateManager.checkAndShow(MainActivity.this, true);
                        return true;
                    case 3:
                        startActivity(new Intent(MainActivity.this, ThanksActivity.class));
                        return true;
                    case 4:
                        startActivity(new Intent(MainActivity.this, DonateActivity.class));
                        return true;
                    default:
                        return false;
                }
            }
        });
        menu.show();
    }

    private void startAppInfo() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                mData.appInfos = RxAppTool.getAllAppsInfo(MainActivity.this);
            }
        }).start();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        openPageFromIntent(intent);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (currentInline != null) {
            currentInline.onActivityResult(requestCode, resultCode, data);
        }
    }

    @Override
    public void onBackPressed() {
        if (drawerOpened) {
            closeDrawer();
            return;
        }
        // 内联页优先消费返回键（论坛 WebView 的历史后退）
        if (currentInline != null) {
            try {
                if (currentInline.onBackPressed()) {
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
        if (stack.size() > 1) {
            stack.remove(stack.size() - 1);
            Object top = stack.get(stack.size() - 1);
            if (top instanceof Integer) {
                showPage((Integer) top, false);
            } else if (top instanceof NavEntry) {
                showFeature((NavEntry) top, false);
            }
            return;
        }
        super.onBackPressed();
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onReceiveMsg(final EventMessage message) {
        if (message.getType() != null && message.getType().equals("goHome")) {
            showPage(HomePageBuilder.PAGE_CONSOLE, true);
        }
    }

    @Override
    protected void onDestroy() {
        try {
            EventBus.getDefault().unregister(this);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }
}
