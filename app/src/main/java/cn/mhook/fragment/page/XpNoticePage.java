package cn.mhook.fragment.page;

import android.app.Activity;
import android.content.Intent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import cn.mhook.mhook.R;
import cn.mhook.widget.GlassToast;
import cn.mhook.xp.XpGuard;

/**
 * Xposed 未激活时的占位页：正常进入功能，但提示需要激活模块，避免直接闪退。
 */
public class XpNoticePage implements InlinePage {

    private final Activity host;
    private final View root;
    private final String feature;
    private final String detail;
    private final Runnable onBack;

    public static XpNoticePage create(Activity host, ViewGroup parent, String feature, String detail) {
        return create(host, parent, feature, detail, null);
    }

    public static XpNoticePage create(Activity host, ViewGroup parent, String feature,
                                      String detail, Runnable onBack) {
        XpNoticePage page = new XpNoticePage(host, parent, feature, detail, onBack);
        page.initViews();
        return page;
    }

    private XpNoticePage(Activity host, ViewGroup parent, String feature, String detail,
                         Runnable onBack) {
        this.host = host;
        this.feature = feature;
        this.detail = detail;
        this.onBack = onBack;
        this.root = LayoutInflater.from(host).inflate(R.layout.page_xp_notice, parent, false);
    }

    @Override
    public View getView() {
        return root;
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, Intent data) {
    }

    private void initViews() {
        TextView title = root.findViewById(R.id.title);
        if (title != null) {
            title.setText(feature + " · 模块状态");
        }
        TextView reason = root.findViewById(R.id.tv_reason);
        TextView steps = root.findViewById(R.id.tv_steps);
        boolean framework = XpGuard.frameworkPresent();
        reason.setText("「" + feature + "」的功能需要在目标应用进程里由 Xposed 模块注入才能生效。"
                + (framework
                ? "已检测到 Xposed 框架，但暂时无法确认本模块已被框架加载。"
                : "未检测到 Xposed 框架，或本模块尚未启用。")
                + "\n\n注意：LSPosed 不允许把模块自身加入作用域，本应用无需、也不能勾选自己；"
                + "只要在作用域里勾选你要操作的目标应用即可。"
                + (detail == null || detail.isEmpty() ? "" : "\n\n诊断信息：" + detail));
        steps.setText("1. 打开 LSPosed 管理器\n"
                + "2. 模块列表里启用「mhook Pro」（包名 xm.mhook.pro）\n"
                + "3. 作用域只勾选要操作的目标应用，不要勾选本应用\n"
                + "4. 强制停止目标应用后重新启动它\n"
                + "5. 重启本应用，回到这里点「重新检测」");
        root.findViewById(R.id.btn_retry).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (XpGuard.recheck()) {
                    GlassToast.success(host, "模块已激活");
                    if (onBack != null) {
                        onBack.run();
                    }
                } else {
                    GlassToast.warning(host, "仍未检测到模块，请确认已在管理器中启用并重启本应用");
                }
            }
        });
        View btnBack = root.findViewById(R.id.btn_enter);
        if (btnBack != null) {
            if (onBack == null) {
                btnBack.setVisibility(View.GONE);
            } else {
                btnBack.setVisibility(View.VISIBLE);
                btnBack.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        onBack.run();
                    }
                });
            }
        }
    }
}
