package cn.mhook.fragment.page;

import android.app.Activity;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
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
 * 账号与积分（内联版）：登录 mhook 账号、查看积分、兑换码充值。
 */
public class CloudAccountPage implements InlinePage {

    private final Activity host;
    private final View root;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private View loginBox;
    private View userBox;
    private EditText etUser;
    private EditText etPwd;
    private EditText etCode;
    private TextView tvMsg;
    private TextView tvMsgUser;
    private TextView tvUser;
    private TextView tvRole;
    private TextView tvCredits;
    private android.widget.ImageView ivVipBadge;
    private TextView tvVipState;
    private TextView tvVipNote;
    private EditText etVipCode;
    private TextView btnVipRedeem;


    public static CloudAccountPage create(Activity host, ViewGroup parent) {
        CloudAccountPage page = new CloudAccountPage(host, parent);
        page.initViews();
        return page;
    }

    private CloudAccountPage(Activity host, ViewGroup parent) {
        this.host = host;
        this.root = LayoutInflater.from(host).inflate(R.layout.page_cloud_account, parent, false);
    }

    @Override
    public View getView() {
        return root;
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, Intent data) {
    }

    private void initViews() {
        loginBox = root.findViewById(R.id.cloud_login_box);
        userBox = root.findViewById(R.id.cloud_user_box);
        etUser = root.findViewById(R.id.et_user);
        etPwd = root.findViewById(R.id.et_pwd);
        etCode = root.findViewById(R.id.et_code);
        tvMsg = root.findViewById(R.id.tv_msg);
        tvMsgUser = root.findViewById(R.id.tv_msg_user);
        tvUser = root.findViewById(R.id.tv_user);
        tvRole = root.findViewById(R.id.tv_role);
        tvCredits = root.findViewById(R.id.tv_credits);
        ivVipBadge = root.findViewById(R.id.iv_vip_badge);
        tvVipState = root.findViewById(R.id.tv_vip_state);
        tvVipNote = root.findViewById(R.id.tv_vip_note);
        etVipCode = root.findViewById(R.id.et_vip_code);
        btnVipRedeem = root.findViewById(R.id.btn_vip_redeem);
        if (btnVipRedeem != null) {
            btnVipRedeem.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    doRedeemVip();
                }
            });
        }


        root.findViewById(R.id.btn_login).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doLogin();
            }
        });
        root.findViewById(R.id.btn_redeem).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doRedeem();
            }
        });
        root.findViewById(R.id.btn_logout).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        CloudApi.logout(host);
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                // 退出后丢掉旧账号的开关配置，否则会沿用他的可见性
                                cn.mhook.cloud.FeatureGate.invalidate(host);
                                render();
                            }
                        });
                    }
                }).start();
            }
        });
        root.findViewById(R.id.btn_pwd).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showChangePwd();
            }
        });
        root.findViewById(R.id.btn_register).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (host instanceof cn.mhook.activity.MainActivity) {
                    ((cn.mhook.activity.MainActivity) host)
                            .openInlinePage(HomePageBuilder.PAGE_CLOUD_REGISTER);
                }
            }
        });
        render();
    }

    /** 按登录态切换「登录表单 / 账号信息」两块。 */
    private void render() {
        boolean logged = CloudApi.loggedIn(host);
        loginBox.setVisibility(logged ? View.GONE : View.VISIBLE);
        userBox.setVisibility(logged ? View.VISIBLE : View.GONE);
        if (!logged) {
            return;
        }
        tvUser.setText(CloudApi.userName(host));
        setRole(null);
        tvCredits.setText(String.valueOf(CloudApi.credits(host)));
        renderVip();
    }

    /** 角色文案：管理员 > VIP 会员 > 普通用户。 */
    private void setRole(String role) {
        if (tvRole == null) {
            return;
        }
        if ("admin".equals(role)) {
            tvRole.setText("管理员");
            return;
        }
        if (role != null && !role.isEmpty() && !"client".equals(role)) {
            tvRole.setText(role);
            return;
        }
        tvRole.setText(CloudApi.loggedIn(host) && CloudApi.vipActive(host) ? "VIP 会员" : "普通用户");
    }

    /** VIP 徽章 / 状态文案：非会员不显示徽章，只留兑换入口。 */
    private void renderVip() {
        boolean vip = CloudApi.loggedIn(host) && CloudApi.vipActive(host);
        if (ivVipBadge != null) {
            ivVipBadge.setVisibility(vip ? View.VISIBLE : View.GONE);
        }
        if (tvVipState != null) {
            tvVipState.setText(vip ? ("VIP 会员 · " + CloudApi.vipText(host)) : "未开通会员");
            tvVipState.setTextColor(host.getResources().getColor(
                    vip ? R.color.md_primary : R.color.md_text_secondary));
        }
        if (tvVipNote != null) {
            tvVipNote.setText(vip
                    ? "续费时长可叠加；会员权益按服务端策略执行"
                    : "输入 VIP 卡密开通 / 续费，续费时长可叠加");
        }
    }

    /** 兑换 VIP 卡密：成功后用响应里的 vip 直接刷新，不用再拉一次。 */
    private void doRedeemVip() {
        final String code = etVipCode == null ? "" : etVipCode.getText().toString().trim();
        if (code.isEmpty()) {
            GlassToast.warning(host, "请输入 VIP 卡密");
            return;
        }
        if (btnVipRedeem != null) {
            btnVipRedeem.setEnabled(false);
            btnVipRedeem.setText("兑换中");
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                JSONObject d = null;
                String err = null;
                try {
                    d = CloudApi.vipRedeem(host, code);
                } catch (Throwable t) {
                    err = t.getMessage() == null ? "兑换失败" : t.getMessage();
                }
                final JSONObject dR = d;
                final String errR = err;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (btnVipRedeem != null) {
                            btnVipRedeem.setEnabled(true);
                            btnVipRedeem.setText("兑换");
                        }
                        if (dR == null) {
                            GlassToast.warning(host, errR);
                            return;
                        }
                        if (etVipCode != null) {
                            etVipCode.setText("");
                        }
                        String kind = dR.getString("kind_label");
                        GlassToast.success(host, (kind == null ? "VIP" : kind) + " 已生效 · "
                                + CloudApi.vipText(host));
                        render();
                        // 会员身份会影响功能门槛，让下次开抽屉重新拉一次配置
                        cn.mhook.cloud.FeatureGate.markStale(host);
                    }
                });
            }
        }).start();
    }

    @Override
    public void onShow() {
        if (CloudApi.loggedIn(host)) {
            refreshMe();
        }
    }

    private void refreshMe() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONObject d = CloudApi.me(host);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            JSONObject u = d.getJSONObject("user");
                            if (u != null) {
                                tvUser.setText(u.getString("name"));
                                setRole(u.getString("role"));
                            }
                            tvCredits.setText(String.valueOf(CloudApi.credits(host)));
                            render();
                        }
                    });
                } catch (Exception ignored) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            render();
                        }
                    });
                }
            }
        }).start();
    }

    private void doLogin() {
        final String name = etUser.getText().toString().trim();
        final String pwd = etPwd.getText().toString();
        if (name.isEmpty() || pwd.isEmpty()) {
            toast("请填写用户名和密码");
            return;
        }
        toast(null);
        setBusy(true, "登录中…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    CloudApi.login(host, name, pwd, true);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            setBusy(false, null);
                            etPwd.setText("");
                            render();
                            GlassToast.success(host, "登录成功");
                            // 账号变了：功能开关可能按账号返回不同配置，标记过期后下次进前台拉一次
                            cn.mhook.cloud.FeatureGate.markStale(host);
                            refreshMe();
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            setBusy(false, null);
                            toast(e.getMessage());
                        }
                    });
                }
            }
        }).start();
    }

    /** 修改密码：弹窗填旧/新/确认，成功后强制重新登录。 */
    private void showChangePwd() {
        View content = LayoutInflater.from(host).inflate(R.layout.dialog_change_pwd, null, false);
        final EditText etOld = content.findViewById(R.id.et_old);
        final EditText etNew = content.findViewById(R.id.et_new);
        final EditText etNew2 = content.findViewById(R.id.et_new2);
        final TextView tvPwdMsg = content.findViewById(R.id.tv_pwd_msg);

        final android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(host)
                .setTitle("修改密码")
                .setView(content)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", null)
                .create();
        dlg.show();
        dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        final String oldPw = etOld.getText().toString();
                        final String newPw = etNew.getText().toString();
                        String newPw2 = etNew2.getText().toString();
                        if (oldPw.isEmpty()) {
                            pwdMsg(tvPwdMsg, "请输入当前密码");
                            return;
                        }
                        if (newPw.length() < 6) {
                            pwdMsg(tvPwdMsg, "新密码至少 6 位");
                            return;
                        }
                        if (!newPw.equals(newPw2)) {
                            pwdMsg(tvPwdMsg, "两次输入的新密码不一致");
                            return;
                        }
                        pwdMsg(tvPwdMsg, null);
                        new Thread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    CloudApi.changePassword(host, oldPw, newPw);
                                    CloudApi.logout(host);
                                    ui.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            dlg.dismiss();
                                            render();
                                            GlassToast.success(host, "密码已修改，请重新登录");
                                        }
                                    });
                                } catch (final Exception e) {
                                    ui.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            pwdMsg(tvPwdMsg, e.getMessage());
                                        }
                                    });
                                }
                            }
                        }).start();
                    }
                });
    }

    private void pwdMsg(TextView tv, String text) {
        if (tv == null) {
            return;
        }
        tv.setVisibility(text == null ? View.GONE : View.VISIBLE);
        if (text != null) {
            tv.setText(text);
        }
    }

    private void doRedeem() {
        final String code = etCode.getText().toString().trim();
        if (code.isEmpty()) {
            toastUser("请输入兑换码");
            return;
        }
        toastUser(null);
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONObject d = CloudApi.redeem(host, code);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            etCode.setText("");
                            tvCredits.setText(String.valueOf(CloudApi.credits(host)));
                            toastUser("充值成功 +" + d.getIntValue("credits")
                                    + "，当前 " + d.getIntValue("balance") + " 积分");
                            GlassToast.success(host, "充值成功");
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            toastUser(e.getMessage());
                        }
                    });
                }
            }
        }).start();
    }

    private void setBusy(boolean busy, String text) {
        View login = root.findViewById(R.id.btn_login);
        login.setEnabled(!busy);
        ((TextView) login).setText(busy && text != null ? text : "登录");
    }

    private void toast(String msg) {
        tvMsg.setVisibility(msg == null ? View.GONE : View.VISIBLE);
        if (msg != null) {
            tvMsg.setText(msg);
        }
    }

    private void toastUser(String msg) {
        tvMsgUser.setVisibility(msg == null ? View.GONE : View.VISIBLE);
        if (msg != null) {
            tvMsgUser.setText(msg);
        }
    }
}
