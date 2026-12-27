package cn.mhook.fragment;

import android.app.Activity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import cn.mhook.mhook.R;

/**
 * 尚未内联的功能：在主页内容区显示说明卡 + 入口按钮，不再直接跳页。
 */
public class FeaturePageBuilder {

    public static View build(final Activity a, ViewGroup parent, final NavEntry entry) {
        View root = LayoutInflater.from(a).inflate(R.layout.fragment_feature, parent, false);

        ImageView icon = root.findViewById(R.id.feature_icon);
        TextView title = root.findViewById(R.id.feature_title);
        TextView sub = root.findViewById(R.id.feature_sub);
        TextView badge = root.findViewById(R.id.feature_badge);
        TextView start = root.findViewById(R.id.feature_start);

        icon.setImageResource(entry.icon);
        title.setText(entry.title);
        sub.setText(entry.subtitle);
        if (entry.badge != null && !entry.badge.isEmpty()) {
            badge.setVisibility(View.VISIBLE);
            badge.setText(entry.badge);
        }
        start.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (entry.action != null) {
                    entry.action.run();
                }
            }
        });
        return root;
    }
}
