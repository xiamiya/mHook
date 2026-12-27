package cn.mhook.fragment.page;

import android.app.Activity;
import android.content.Intent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import cn.mhook.mhook.R;

/**
 * 通用文本页（用户协议 / 感谢项目）：直接渲染在主界面内容区。
 */
public class TextPage implements InlinePage {

    private final View root;

    public static TextPage create(Activity host, ViewGroup parent, CharSequence content) {
        return new TextPage(host, parent, content);
    }

    private TextPage(Activity host, ViewGroup parent, CharSequence content) {
        root = LayoutInflater.from(host).inflate(R.layout.page_text, parent, false);
        TextView tv = root.findViewById(R.id.text_content);
        if (tv != null) {
            tv.setText(content);
        }
    }

    @Override
    public View getView() {
        return root;
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, Intent data) {
    }
}
