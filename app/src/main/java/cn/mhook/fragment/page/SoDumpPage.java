package cn.mhook.fragment.page;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.tamsiree.rxkit.RxActivityTool;

import cn.mhook.activity.selectapp.SelectActivity;
import cn.mhook.mhook.R;
import cn.mhook.sodump.SoDumpHook;
import cn.mhook.sodump.SoDumpRunner;
import cn.mhook.widget.GlassToast;

/**
 * SoDump：root 直读目标进程内存，导出 SO / dex。各模式独立开关。
 */
public class SoDumpPage implements InlinePage {

    private static final int REQ_PICK = 9010;

    private final Activity host;
    private final View root;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private TextView tvTarget;
    private TextView tvStatus;
    private TextView tvLog;
    private ProgressBar pb;
    private View btnStart;
    private View btnStop;
    private CheckBox cbSo;
    private CheckBox cbDex;
    private CheckBox cbRepair;

    private String pkg;
    private volatile boolean running;
    private volatile boolean cancel;

    public static SoDumpPage create(Activity host, ViewGroup parent) {
        SoDumpPage page = new SoDumpPage(host, parent);
        page.initViews();
        return page;
    }

    private SoDumpPage(Activity host, ViewGroup parent) {
        this.host = host;
        this.root = LayoutInflater.from(host).inflate(R.layout.page_sodump, parent, false);
    }

    @Override
    public View getView() {
        return root;
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_PICK && resultCode == Activity.RESULT_OK && data != null) {
            String p = data.getStringExtra("pkg");
            if (p != null && !p.isEmpty()) {
                pkg = p;
                tvTarget.setText(p);
            }
        }
    }

    private void initViews() {
        tvTarget = root.findViewById(R.id.tv_target);
        tvStatus = root.findViewById(R.id.tv_status);
        tvLog = root.findViewById(R.id.tv_log);
        pb = root.findViewById(R.id.pb);
        btnStart = root.findViewById(R.id.btn_start);
        btnStop = root.findViewById(R.id.btn_stop);
        cbSo = root.findViewById(R.id.cb_so);
        cbDex = root.findViewById(R.id.cb_dex);
        cbRepair = root.findViewById(R.id.cb_repair);

        root.findViewById(R.id.btn_pick).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (running) {
                    return;
                }
                Bundle b = new Bundle();
                b.putString("appType", "all");
                RxActivityTool.skipActivityForResult(host, SelectActivity.class, b, REQ_PICK);
            }
        });

        btnStart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                start();
            }
        });

        btnStop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (running) {
                    cancel = true;
                    tvStatus.setText("正在停止…");
                }
            }
        });

        // 扫描 Dex 关掉时，修复 Dex 头必须联动取消（修复本身依赖扫出来的 dex）
        cbDex.setOnCheckedChangeListener((buttonView, isChecked) -> {
            cbRepair.setEnabled(isChecked);
            if (!isChecked) {
                cbRepair.setChecked(false);
            }
        });
    }

    private void start() {
        if (running) {
            return;
        }
        if (pkg == null || pkg.isEmpty()) {
            GlassToast.warning(host, "请先选择目标应用");
            return;
        }
        final SoDumpRunner.Config cfg = new SoDumpRunner.Config();
        cfg.pkg = pkg;
        cfg.so = cbSo.isChecked();
        cfg.dex = cbDex.isChecked();
        cfg.repair = cbDex.isChecked() && cbRepair.isChecked();
        if (!cfg.so && !cfg.dex) {
            GlassToast.warning(host, "至少开启一个模式");
            return;
        }

        running = true;
        cancel = false;
        tvLog.setText("");
        pb.setVisibility(View.VISIBLE);
        pb.setProgress(0);
        tvStatus.setText("准备中…");
        setButtonsEnabled(false);

        SoDumpHook.set(new SoDumpHook.Listener() {
            @Override
            public void onLog(final String line) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        append(line);
                    }
                });
            }

            @Override
            public void onProgress(final int done, final int total) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (total > 0) {
                            pb.setProgress(Math.min(100, done * 100 / total));
                        }
                    }
                });
            }

            @Override
            public boolean isCancelled() {
                return cancel;
            }
        });

        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final SoDumpRunner.Outcome r = SoDumpRunner.run(cfg);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            pb.setProgress(100);
                            tvStatus.setText("完成：SO " + r.soCount + " 个，dex " + r.dexCount
                                    + " 个 → Download/mhook_dump/" + r.zip.getName());
                            GlassToast.success(host, "已保存到 Download/mhook_dump/" + r.zip.getName());
                            finish();
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            String msg = e.getMessage() == null ? "执行失败" : e.getMessage();
                            tvStatus.setText(cancel ? "已停止" : ("失败：" + msg));
                            append("[错误] " + msg);
                            finish();
                        }
                    });
                } finally {
                    SoDumpHook.clear();
                }
            }

            private void finish() {
                running = false;
                setButtonsEnabled(true);
            }
        }).start();
    }

    private void append(String line) {
        if (line == null) {
            return;
        }
        CharSequence old = tvLog.getText();
        if (old != null && old.length() > 12000) {
            tvLog.setText(old.subSequence(0, 4000));
        }
        tvLog.append(line + "\n");
    }

    private void setButtonsEnabled(boolean enabled) {
        btnStart.setEnabled(enabled);
        btnStart.setAlpha(enabled ? 1f : 0.5f);
        btnStop.setEnabled(!enabled);
        btnStop.setAlpha(enabled ? 0.5f : 1f);
        root.findViewById(R.id.btn_pick).setEnabled(enabled);
    }
}
