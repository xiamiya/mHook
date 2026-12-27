package cn.mhook.activity;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.TextView;

import java.nio.charset.StandardCharsets;

import cn.mhook.mhook.R;
import cn.mhook.widget.GlassToast;

/**
 * 通用纯文本编辑器（全屏、等宽、不限行数）。
 *
 * <p>用于编辑自解压脚本的外层 shell 头部；保存时把文本回传给调用方。
 */
public class TextEditorActivity extends Activity {

    public static final String EXTRA_TEXT = "te_text";
    public static final String EXTRA_TITLE = "te_title";
    /** 保存结果（文本）。 */
    public static final String EXTRA_RESULT = "te_result";

    private EditText et;
    private TextView tvStatus;
    private TextView btnWrap;
    private HorizontalScrollView hscroll;
    private String original = "";
    private boolean wrapped = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_text_editor);

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());

        TextView tvTitle = findViewById(R.id.tv_title);
        et = findViewById(R.id.et_text);
        tvStatus = findViewById(R.id.tv_status);
        btnWrap = findViewById(R.id.btn_wrap);
        hscroll = findViewById(R.id.hscroll);

        Intent it = getIntent();
        String title = it == null ? null : it.getStringExtra(EXTRA_TITLE);
        String text = it == null ? null : it.getStringExtra(EXTRA_TEXT);
        if (title != null && !title.isEmpty()) tvTitle.setText(title);
        original = text == null ? "" : text;
        et.setText(original);
        et.setSelection(0);
        et.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(android.text.Editable s) { updateStatus(); }
        });

        findViewById(R.id.btn_save).setOnClickListener(v -> {
            String t = et.getText().toString();
            Intent r = new Intent();
            r.putExtra(EXTRA_RESULT, t);
            setResult(RESULT_OK, r);
            finish();
        });

        findViewById(R.id.btn_reset).setOnClickListener(v -> {
            et.setText(original);
            GlassToast.info(this, "已恢复为原始内容（未保存）");
        });

        btnWrap.setOnClickListener(v -> {
            wrapped = !wrapped;
            et.setHorizontallyScrolling(!wrapped);
            if (wrapped) {
                hscroll.setFillViewport(true);
                et.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT));
                et.setMinWidth(0);
            } else {
                et.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT));
                et.setMinWidth(dp(320));
            }
            btnWrap.setText(wrapped ? "横向滚动" : "自动换行");
            updateStatus();
        });

        updateStatus();
    }

    private void updateStatus() {
        String s = et.getText().toString();
        int lines = s.split("\n", -1).length;
        int bytes = s.getBytes(StandardCharsets.UTF_8).length;
        boolean dirty = !s.equals(original);
        tvStatus.setText((dirty ? "● 已修改   " : "未修改   ")
                + lines + " 行 · " + bytes + " 字节"
                + (wrapped ? " · 自动换行" : " · 横向滚动"));
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
