package cn.mhook.fragment.page;

import android.app.Activity;
import android.content.Intent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import cn.mhook.mhook.R;

/**
 * 打赏支持（内联版）：展示支付宝 / 微信收款码。
 */
public class DonatePage implements InlinePage {

    private final View root;

    public static DonatePage create(Activity host, ViewGroup parent) {
        return new DonatePage(host, parent);
    }

    private DonatePage(Activity host, ViewGroup parent) {
        root = LayoutInflater.from(host).inflate(R.layout.page_donate, parent, false);
    }

    @Override
    public View getView() {
        return root;
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, Intent data) {
    }
}
