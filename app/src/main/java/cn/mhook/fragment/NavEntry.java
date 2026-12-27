package cn.mhook.fragment;

/**
 * 功能条目：主页与侧边栏共用。
 *
 * <p>page >= 0 表示主页内联页（见 {@link HomePageBuilder} 的 PAGE_* 常量），
 * 点击后直接在主页内容区渲染；page < 0 表示还没有内联的重功能，
 * 先在主页显示说明页，由 {@link #action} 提供临时入口。
 *
 * <p>key 是服务端功能开关用的标识（见 {@code cn.mhook.cloud.FeatureGate}），
 * 为空表示不受远端开关控制。
 */
public class NavEntry {

    public final String key;
    public final String title;
    public final String subtitle;
    public final int icon;
    public final String badge;
    public final int page;
    public final Runnable action;

    public NavEntry(String key, String title, String subtitle, int icon, String badge,
                    int page, Runnable action) {
        this.key = key;
        this.title = title;
        this.subtitle = subtitle;
        this.icon = icon;
        this.badge = badge;
        this.page = page;
        this.action = action;
    }

    /** 不带远控 key 的条目（设置、关于等基础页）。 */
    public NavEntry(String title, String subtitle, int icon, String badge, int page, Runnable action) {
        this(null, title, subtitle, icon, badge, page, action);
    }
}
