package cn.mhook.activity;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;

import cn.mhook.mhook.R;

/** IO 重定向签名强度检测配置页（复刻 SR方案 配置：强度/签名方案/开关/shareUserId）。 */
public class IoConfigActivity extends Activity {

    public static final String EXTRA_CONFIG = "io_config";

    /** 配置对象：签名强度检测活动据此调用 IoKiller + manifest 补丁。 */
    public static class IoConfig implements java.io.Serializable {
        private static final long serialVersionUID = 1L;
        public int level = 2;             // 1 PMS / 2 IO+PMS / 3 More / 4 SVC
        public boolean ibinder = true;    // 签名方案：true=IBinder 代理, false=Creator 代理
        public boolean io = true;         // 路径重定向
        public boolean reuse = true;      // 数据复用优化
        public boolean debuggable = false;// 可调试
        public String shareUserId = "";   // android:shareUserId（空=不改）

        public String levelName() {
            switch (level) {
                case 1: return "Lv.1 – PMS Hook";
                case 2: return "Lv.2 – IO Hook + PMS Hook";
                case 3: return "Lv.3 – More Hook";
                default: return "Lv.4 – SVC Hook";
            }
        }

        public String schemeName() {
            return ibinder ? "IBinder 代理" : "Creator 代理";
        }
    }

    private IoConfig cfg;
    private TextView optLevel, optScheme, optIo, optReuse, optDebug;
    private EditText shareUid;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_io_config);
        cfg = new IoConfig();
        if (getIntent() != null) {
            IoConfig in = (IoConfig) getIntent().getSerializableExtra(EXTRA_CONFIG);
            if (in != null) cfg = in;
        }

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        optLevel = findViewById(R.id.opt_level);
        optScheme = findViewById(R.id.opt_scheme);
        optIo = findViewById(R.id.opt_io);
        optReuse = findViewById(R.id.opt_reuse);
        optDebug = findViewById(R.id.opt_debug);
        shareUid = findViewById(R.id.opt_share_uid);
        shareUid.setText(cfg.shareUserId);

        optLevel.setOnClickListener(v -> {
            new AlertDialog.Builder(this)
                    .setTitle("选择强度")
                    .setSingleChoiceItems(new String[]{"Lv.1 – PMS Hook", "Lv.2 – IO Hook + PMS Hook",
                            "Lv.3 – More Hook", "Lv.4 – SVC Hook"}, cfg.level - 1,
                            (d, w) -> {
                                cfg.level = w + 1;
                                syncIoFromLevel();
                                render();
                                d.dismiss();
                            })
                    .setNegativeButton("取消", null)
                    .show();
        });
        optScheme.setOnClickListener(v -> {
            new AlertDialog.Builder(this)
                    .setTitle("签名验证方案")
                    .setSingleChoiceItems(new String[]{"IBinder 代理", "Creator 代理"},
                            cfg.ibinder ? 0 : 1,
                            (d, w) -> {
                                cfg.ibinder = w == 0;
                                render();
                                d.dismiss();
                            })
                    .setNegativeButton("取消", null)
                    .show();
        });
        optIo.setOnClickListener(v -> {
            cfg.io = !cfg.io;
            render();
        });
        optReuse.setOnClickListener(v -> {
            cfg.reuse = !cfg.reuse;
            render();
        });
        optDebug.setOnClickListener(v -> {
            cfg.debuggable = !cfg.debuggable;
            render();
        });
        findViewById(R.id.btn_ok).setOnClickListener(v -> {
            cfg.shareUserId = shareUid.getText().toString().trim();
            Intent it = new Intent();
            it.putExtra(EXTRA_CONFIG, cfg);
            setResult(RESULT_OK, it);
            finish();
        });

        render();
    }

    /** 强度等级联动方案开关：Lv.1=仅 PMS；Lv.2=IO+PMS；Lv.3=更多；Lv.4=SVC(尽力)。 */
    private void syncIoFromLevel() {
        if (cfg.level == 1) {
            cfg.io = false;
        } else if (cfg.level >= 2) {
            cfg.io = true;
        }
    }

    private void render() {
        optLevel.setText(cfg.levelName() + "   [点按修改]");
        optScheme.setText(cfg.schemeName() + "   [点按修改]");
        optIo.setText("路径重定向   [" + (cfg.io ? "开启" : "关闭") + "]");
        optReuse.setText("数据复用优化   [" + (cfg.reuse ? "开启" : "关闭") + "]");
        optDebug.setText("可调试(debuggable)   [" + (cfg.debuggable ? "开启" : "关闭") + "]");
    }
}