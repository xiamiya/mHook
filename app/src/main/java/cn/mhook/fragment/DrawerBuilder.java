package cn.mhook.fragment;

import android.app.Activity;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

import cn.mhook.mhook.R;

/**
 * 侧边栏渲染器：只负责把 {@link FunctionCatalog} 的分组画出来，点击交给外层处理。
 */
public class DrawerBuilder {

    public interface OnEntryClick {
        void onClick(NavEntry entry);
    }

    public static void render(Activity a, LinearLayout host, List<FunctionCatalog.Section> sections,
                              final OnEntryClick listener) {
        host.removeAllViews();
        for (FunctionCatalog.Section section : sections) {
            View head = LayoutInflater.from(a).inflate(R.layout.md_drawer_section, host, false);
            ((TextView) head.findViewById(R.id.md_section)).setText(section.title);
            host.addView(head);
            for (final NavEntry entry : section.entries) {
                View row = LayoutInflater.from(a).inflate(R.layout.md_drawer_item, host, false);
                ImageView icon = row.findViewById(R.id.md_row_icon);
                TextView title = row.findViewById(R.id.md_row_title);
                TextView badge = row.findViewById(R.id.md_row_badge);
                icon.setImageResource(entry.icon);
                title.setText(entry.title);
                if (entry.badge != null && !entry.badge.isEmpty()) {
                    badge.setVisibility(View.VISIBLE);
                    badge.setText(entry.badge);
                }
                row.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        listener.onClick(entry);
                    }
                });
                host.addView(row);
            }
        }
    }
}
