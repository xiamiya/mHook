package cn.mhook.fragment.page;

import android.app.Activity;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import com.alibaba.fastjson.JSONObject;

import cn.mhook.cloud.CloudApi;
import cn.mhook.fragment.HomePageBuilder;
import cn.mhook.mhook.R;
import cn.mhook.widget.GlassToast;

/**
 * 注册（内联版）：16 位邀请码 + 用户名 + 密码。
 *
 * <p>注册成功后服务端直接下发会话，等于已登录，这里跳回「账号与积分」。
 */
public class CloudRegisterPage implements InlinePage {

    private final Activity host;
    private final View root;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private EditText etCode;
    private EditText etName;
    private EditText etPwd;
    private EditText etPwd2;
    private TextView tvCodeHint;
    private TextView tvMsg;
    private android.widget.ProgressBar pwBar;
    private TextView tvPwHint;

    public static CloudRegisterPage create(Activity host, ViewGroup parent) {
        CloudRegisterPage page = new CloudRegisterPage(host, parent);
        page.initViews();
        return page;
    }

    private CloudRegisterPage(Activity host, ViewGroup parent) {
        this.host = host;
        this.root = LayoutInflater.from(host).inflate(R.layout.page_cloud_register, parent, false);
    }

    @Override
    public View getView() {
        return root;
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, Intent data) {
    }

    private void initViews() {
        etCode = root.findViewById(R.id.et_code);
        etName = root.findViewById(R.id.et_name);
        etPwd = root.findViewById(R.id.et_pwd);
        etPwd2 = root.findViewById(R.id.et_pwd2);
        tvCodeHint = root.findViewById(R.id.tv_code_hint);
        tvMsg = root.findViewById(R.id.tv_msg);
        pwBar = root.findViewById(R.id.pw_bar);
        tvPwHint = root.findViewById(R.id.tv_pw_hint);

        etCode.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                String raw = CloudApi.normInvite(s.toString());
                if (raw.length() > 16) {
                    raw = raw.substring(0, 16);
                }
                String pretty = raw.replaceAll("(.{4})(?=.)", "$1-");
                if (!pretty.equals(s.toString())) {
                    etCode.setText(pretty);
                    etCode.setSelection(pretty.length());
                }
                hintCode(null, 0);
            }
        });
        etCode.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                if (!hasFocus) {
                    checkInvite();
                }
            }
        });

        etPwd.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                applyPwStrength(s.toString());
            }
        });

        root.findViewById(R.id.btn_register).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doRegister();
            }
        });
        root.findViewById(R.id.btn_to_login).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (host instanceof cn.mhook.activity.MainActivity) {
                    ((cn.mhook.activity.MainActivity) host)
                            .openInlinePage(HomePageBuilder.PAGE_CLOUD_ACCOUNT);
                }
            }
        });
    }

    /** 密码强度：长度 / 大小写 / 数字 / 符号，1~4 档（与网页版一致）。 */
    private void applyPwStrength(String p) {
        if (pwBar == null || tvPwHint == null) {
            return;
        }
        if (p == null || p.isEmpty()) {
            pwBar.setProgress(0);
            tvPwHint.setText("至少 6 位");
            tvPwHint.setTextColor(host.getResources().getColor(R.color.md_text_tertiary));
            return;
        }
        int score = 0;
        if (p.length() >= 6) {
            score++;
        }
        if (p.length() >= 10) {
            score++;
        }
        if (p.matches(".*[a-z].*") && p.matches(".*[A-Z].*")) {
            score++;
        }
        if (p.matches(".*\\d.*")) {
            score++;
        }
        if (p.matches(".*[^\\w\\s].*")) {
            score++;
        }
        score = Math.max(1, Math.min(4, score));
        pwBar.setProgress(score);

        int color;
        String label;
        if (score == 1) {
            color = R.color.md_danger;
            label = "很弱";
        } else if (score == 2) {
            color = R.color.md_warning;
            label = "一般";
        } else if (score == 3) {
            color = R.color.md_success;
            label = "不错";
        } else {
            color = R.color.md_success;
            label = "很强";
        }
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            pwBar.setProgressTintList(android.content.res.ColorStateList.valueOf(
                    host.getResources().getColor(color)));
        }
        tvPwHint.setText(p.length() < 6 ? "至少 6 位" : label);
        tvPwHint.setTextColor(host.getResources().getColor(
                p.length() < 6 ? R.color.md_danger : color));
    }

    /** 失焦时校验邀请码可用性（不核销）。 */
    private void checkInvite() {
        final String code = CloudApi.normInvite(etCode.getText().toString());
        if (code.length() != 16) {
            if (!code.isEmpty()) {
                hintCode("邀请码需要 16 位", R.color.md_danger);
            }
            return;
        }
        hintCode("检查中…", R.color.md_text_tertiary);
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONObject d = CloudApi.checkInvite(host, code);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            boolean usable = d.getBooleanValue("usable");
                            if (d.getBooleanValue("ok") && usable) {
                                hintCode("邀请码可用", R.color.md_success);
                            } else {
                                String err = d.getString("error");
                                if (err == null) {
                                    err = d.getString("msg");
                                }
                                hintCode(err == null ? "邀请码无效" : err, R.color.md_danger);
                            }
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            hintCode("网络异常，提交时会再校验", R.color.md_text_tertiary);
                        }
                    });
                }
            }
        }).start();
    }

    private void doRegister() {
        final String code = CloudApi.normInvite(etCode.getText().toString());
        final String name = etName.getText().toString().trim();
        final String pwd = etPwd.getText().toString();
        String pwd2 = etPwd2.getText().toString();
        if (code.length() != 16) {
            msg("邀请码需要 16 位");
            return;
        }
        if (name.isEmpty()) {
            msg("请填写用户名");
            return;
        }
        if (pwd.length() < 6) {
            msg("密码至少 6 位");
            return;
        }
        if (!pwd.equals(pwd2)) {
            msg("两次输入的密码不一致");
            return;
        }
        msg(null);
        setBusy(true);
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    CloudApi.register(host, code, name, pwd);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            setBusy(false);
                            GlassToast.success(host, "注册成功，已自动登录");
                            if (host instanceof cn.mhook.activity.MainActivity) {
                                ((cn.mhook.activity.MainActivity) host)
                                        .openInlinePage(HomePageBuilder.PAGE_CLOUD_ACCOUNT);
                            }
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            setBusy(false);
                            msg(e.getMessage());
                        }
                    });
                }
            }
        }).start();
    }

    private void setBusy(boolean busy) {
        TextView b = root.findViewById(R.id.btn_register);
        b.setEnabled(!busy);
        b.setText(busy ? "注册中…" : "注册并登录");
    }

    private void hintCode(String text, int colorRes) {
        if (text == null) {
            tvCodeHint.setVisibility(View.GONE);
            return;
        }
        tvCodeHint.setVisibility(View.VISIBLE);
        tvCodeHint.setText(text);
        if (colorRes != 0) {
            tvCodeHint.setTextColor(host.getResources().getColor(colorRes));
        }
    }

    private void msg(String text) {
        tvMsg.setVisibility(text == null ? View.GONE : View.VISIBLE);
        if (text != null) {
            tvMsg.setText(text);
        }
    }
}
