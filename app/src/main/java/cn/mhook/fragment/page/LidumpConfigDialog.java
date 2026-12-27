package cn.mhook.fragment.page;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.res.Resources;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.tamsiree.rxkit.RxAppTool;

import java.io.File;

import cn.mhook.lidump.LidumpConfig;
import cn.mhook.mhook.R;
import cn.mhook.widget.GlassToast;

import static cn.mhook.mData.mDir;
import static cn.mhook.msu.su.exec;

/**
 * 原生脱壳配置弹窗：AlertDialog + 滚动表单，行样式复刻 AppSetCfg（行为控制配置页）。
 */
public class LidumpConfigDialog {

    public interface Listener {
        void onSaved(boolean analyzeNow);
        void onPickInject();
        void onShowLog();
    }

    private final Activity host;
    private final String pkg;
    private final Listener listener;
    private final File dumpDir;
    private final File cfgFile;
    private final LidumpConfig cfg;
    private AlertDialog dialog;
    private LinearLayout container;

    public LidumpConfigDialog(Activity host, String pkg, Listener listener) {
        this.host = host;
        this.pkg = pkg;
        this.listener = listener;
        this.dumpDir = new File(mDir + pkg + "/dump");
        this.cfgFile = new File(dumpDir, LidumpConfig.FILE_NAME);
        LidumpConfig loaded = cfgFile.exists() ? LidumpConfig.read(cfgFile) : null;
        this.cfg = loaded != null ? loaded : new LidumpConfig();
        if (!this.cfg.isNative()) this.cfg.mode = LidumpConfig.MODE_STANDARD;
    }

    public void show() {
        Resources res = host.getResources();
        container = new LinearLayout(host);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(20), dp(4), dp(20), dp(8));
        ScrollView scroll = new ScrollView(host);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        int maxH = (int) (host.getResources().getDisplayMetrics().heightPixels * 0.58f);
        scroll.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, maxH));
        scroll.addView(container, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        render();

        String appName;
        try {
            appName = RxAppTool.getAppName(host, pkg);
        } catch (Throwable t) {
            appName = pkg;
        }
        if (appName == null || appName.isEmpty()) appName = pkg;

        AlertDialog.Builder b = new AlertDialog.Builder(host);
        b.setTitle("分析配置 · " + appName);
        b.setView(scroll);
        b.setNegativeButton("仅保存", null);
        b.setNeutralButton("日志", null);
        b.setPositiveButton("保存并分析", null);
        dialog = b.create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (saveConfig()) {
                            dialog.dismiss();
                            listener.onSaved(true);
                        }
                    }
                });
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (saveConfig()) {
                            dialog.dismiss();
                            listener.onSaved(false);
                        }
                    }
                });
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        dialog.dismiss();
                        listener.onShowLog();
                    }
                });
            }
        });
        dialog.show();
    }

    /** 文件选择器返回的 so 路径（已由 UI 用 su 拷到目标可读目录） */
    public void setInjectPath(String path) {
        if (path == null || path.isEmpty()) return;
        cfg.injectPath = path;
        cfg.setHasMode(LidumpConfig.MODE_INJECT, true);
        render();
    }

    public String getPkg() { return pkg; }

    /** 校验 + 写入/删除配置；成功 true */
    private boolean saveConfig() {
        if (LidumpConfig.MODE_STANDARD.equals(cfg.mode)) {
            exec("rm -f '" + quote(cfgFile.getAbsolutePath()) + "'");
            if (cfgFile.exists()) {
                GlassToast.warning(host, "保存失败：需要 root 权限写入 /data/mHook");
                return false;
            }
            return true;
        }
        cfg.modes |= LidumpConfig.MODE_DEX;
        if (cfg.hasMode(LidumpConfig.MODE_MEMORY)) {
            if ("keyword".equals(cfg.memoryMode)) {
                if (cfg.memKeyword == null || cfg.memKeyword.trim().isEmpty()) {
                    GlassToast.warning(host, "请填写内存关键字");
                    return false;
                }
            } else if ("this".equals(cfg.memoryMode)) {
                if (cfg.memAddr == 0 || cfg.memLen <= 0 || cfg.memLen > (256L << 20)) {
                    GlassToast.warning(host, "请填写有效的内存地址与长度");
                    return false;
                }
            }
        }
        if (cfg.hasMode(LidumpConfig.MODE_INJECT)
                && (cfg.injectPath == null || cfg.injectPath.trim().isEmpty())) {
            GlassToast.warning(host, "请选择或填写要注入的 so 文件路径");
            return false;
        }
        String json = cfg.toJsonString();
        exec("mkdir -p '" + quote(dumpDir.getAbsolutePath()) + "'"
                + " && printf '%s' '" + json.replace("'", "'\\''") + "' > '"
                + quote(cfgFile.getAbsolutePath()) + "'"
                + " && chmod 666 '" + quote(cfgFile.getAbsolutePath()) + "'");
        if (!cfgFile.exists() || cfgFile.length() <= 0) {
            GlassToast.warning(host, "保存失败：需要 root 权限写入 /data/mHook");
            return false;
        }
        return true;
    }

    private void render() {
        if (container == null) return;
        container.removeAllViews();
        Resources res = host.getResources();

        section("分析模式");
        addPick("标准模式（现有 hook，最稳）", LidumpConfig.MODE_STANDARD.equals(cfg.mode), new View.OnClickListener() {
            @Override public void onClick(View v) {
                cfg.mode = LidumpConfig.MODE_STANDARD;
                render();
            }
        });
        addPick("原生扫描（叠加标准 hook，补内存匿名 dex）", LidumpConfig.MODE_NATIVE.equals(cfg.mode), new View.OnClickListener() {
            @Override public void onClick(View v) {
                cfg.mode = LidumpConfig.MODE_NATIVE;
                cfg.modes |= LidumpConfig.MODE_DEX;
                render();
            }
        });
        addPick("原生扫描 + 主动调用（抽取壳尝试回填）", LidumpConfig.MODE_NATIVE_ACTIVE.equals(cfg.mode), new View.OnClickListener() {
            @Override public void onClick(View v) {
                cfg.mode = LidumpConfig.MODE_NATIVE_ACTIVE;
                cfg.modes |= LidumpConfig.MODE_DEX;
                render();
            }
        });
        addInfo("输出目录：/data/mHook/" + pkg + "/dump/li/（原生产物与日志）");

        if (!cfg.isNative()) {
            section("说明");
            addInfo("标准模式沿用现有 Xposed 内存分析，无需额外配置。选择原生模式后保存，重启目标应用或点「立即分析」执行。");
            return;
        }

        if (cfg.isActive()) {
            section("主动调用");
            addValue("壳预设", presetLabel(cfg.preset), new View.OnClickListener() {
                @Override public void onClick(View v) { promptPreset(); }
            });
            addPick("调用强度 · 保守（推荐）", "conservative".equals(cfg.activeLevel), new View.OnClickListener() {
                @Override public void onClick(View v) { cfg.activeLevel = "conservative"; render(); }
            });
            addPick("调用强度 · 激进（可能闪退）", "aggressive".equals(cfg.activeLevel), new View.OnClickListener() {
                @Override public void onClick(View v) { cfg.activeLevel = "aggressive"; render(); }
            });
            if ("aggressive".equals(cfg.activeLevel)) {
                addWarn("激进模式会调用更多类与方法，可能引起目标应用闪退/卡死，建议只在测试样本上开启。", true);
            }
            addValue("时间预算", cfg.activeBudgetMs + " ms", new View.OnClickListener() {
                @Override public void onClick(View v) {
                    promptNumber("时间预算（毫秒，3000-30000）", String.valueOf(cfg.activeBudgetMs), new NumberCallback() {
                        @Override public void onValue(int val) {
                            if (val < 3000 || val > 30000) {
                                GlassToast.warning(host, "请输入 3000-30000 之间的值");
                                return;
                            }
                            cfg.activeBudgetMs = val;
                            render();
                        }
                    });
                }
            });
        }

        section("附加工具");
        addToggle("Dump So", cfg.hasMode(LidumpConfig.MODE_SO), new View.OnClickListener() {
            @Override public void onClick(View v) {
                cfg.setHasMode(LidumpConfig.MODE_SO, !cfg.hasMode(LidumpConfig.MODE_SO));
                render();
            }
        });
        if (cfg.hasMode(LidumpConfig.MODE_SO)) {
            addValue("So 过滤关键字", cfg.soFilter == null || cfg.soFilter.isEmpty() ? "（全部）" : cfg.soFilter,
                    new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            promptText("So 过滤关键字（留空=全部）", cfg.soFilter, new TextCallback() {
                                @Override public void onText(String s) { cfg.soFilter = s; render(); }
                            });
                        }
                    });
            addPick("仅业务 so", cfg.soSizeMode == 1, new View.OnClickListener() {
                @Override public void onClick(View v) { cfg.soSizeMode = 1; render(); }
            });
            addPick("含 system / vendor / apex", cfg.soSizeMode == 2, new View.OnClickListener() {
                @Override public void onClick(View v) { cfg.soSizeMode = 2; render(); }
            });
        }
        addToggle("Dump Maps", cfg.hasMode(LidumpConfig.MODE_MAPS), new View.OnClickListener() {
            @Override public void onClick(View v) {
                cfg.setHasMode(LidumpConfig.MODE_MAPS, !cfg.hasMode(LidumpConfig.MODE_MAPS));
                render();
            }
        });
        addToggle("Dump Memory", cfg.hasMode(LidumpConfig.MODE_MEMORY), new View.OnClickListener() {
            @Override public void onClick(View v) {
                cfg.setHasMode(LidumpConfig.MODE_MEMORY, !cfg.hasMode(LidumpConfig.MODE_MEMORY));
                render();
            }
        });
        if (cfg.hasMode(LidumpConfig.MODE_MEMORY)) {
            addPick("全部 rw- 段", "all".equals(cfg.memoryMode), new View.OnClickListener() {
                @Override public void onClick(View v) { cfg.memoryMode = "all"; render(); }
            });
            addPick("按关键字", "keyword".equals(cfg.memoryMode), new View.OnClickListener() {
                @Override public void onClick(View v) { cfg.memoryMode = "keyword"; render(); }
            });
            if ("keyword".equals(cfg.memoryMode)) {
                addValue("内存关键字", cfg.memKeyword == null || cfg.memKeyword.isEmpty() ? "（必填）" : cfg.memKeyword,
                        new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                promptText("内存关键字（如 libart.so）", cfg.memKeyword, new TextCallback() {
                                    @Override public void onText(String s) { cfg.memKeyword = s; render(); }
                                });
                            }
                        });
            }
            addPick("指定地址 + 长度", "this".equals(cfg.memoryMode), new View.OnClickListener() {
                @Override public void onClick(View v) { cfg.memoryMode = "this"; render(); }
            });
            if ("this".equals(cfg.memoryMode)) {
                addValue("地址（hex/dec）", LidumpConfig.hex(cfg.memAddr), new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        promptText("内存地址（如 0x7f00000000）", LidumpConfig.hex(cfg.memAddr), new TextCallback() {
                            @Override public void onText(String s) {
                                long v = LidumpConfig.parseAddr(s);
                                if (v <= 0) { GlassToast.warning(host, "地址格式不正确"); return; }
                                cfg.memAddr = v;
                                render();
                            }
                        });
                    }
                });
                addValue("长度（hex/dec）", LidumpConfig.hex(cfg.memLen), new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        promptText("长度（如 0x100000）", LidumpConfig.hex(cfg.memLen), new TextCallback() {
                            @Override public void onText(String s) {
                                long v = LidumpConfig.parseAddr(s);
                                if (v <= 0) { GlassToast.warning(host, "长度格式不正确"); return; }
                                cfg.memLen = v;
                                render();
                            }
                        });
                    }
                });
            }
        }
        addToggle("Inject So（仅当前目标进程）", cfg.hasMode(LidumpConfig.MODE_INJECT), new View.OnClickListener() {
            @Override public void onClick(View v) {
                cfg.setHasMode(LidumpConfig.MODE_INJECT, !cfg.hasMode(LidumpConfig.MODE_INJECT));
                render();
            }
        });
        if (cfg.hasMode(LidumpConfig.MODE_INJECT)) {
            addValue("so 文件", cfg.injectPath == null || cfg.injectPath.isEmpty()
                            ? "点击选择 / 填写路径" : cfg.injectPath,
                    new View.OnClickListener() {
                        @Override public void onClick(View v) { promptInjectPath(); }
                    });
            addInfo("文件会由 App 拷贝到 /data/mHook/" + pkg + "/inject/，仅对当前目标进程生效。");
        }

        section("其他");
        addToggle("修复 dex 头 / 校验和", cfg.fix, new View.OnClickListener() {
            @Override public void onClick(View v) { cfg.fix = !cfg.fix; render(); }
        });
        addToggle("去重", cfg.dedupe, new View.OnClickListener() {
            @Override public void onClick(View v) { cfg.dedupe = !cfg.dedupe; render(); }
        });
    }

    /* ---------------- 输入/选择弹窗 ---------------- */

    private void promptPreset() {
        final String[] labels = { "自动（跟随壳识别）", "爱加密 (ijiami)", "360 加固", "梆梆 (bangcle)", "乐固 / 腾讯 (tencent)", "娜迦 (nadu)" };
        final String[] vals = { "auto", "ijiami", "360", "bangcle", "tencent", "nadu" };
        int cur = 0;
        for (int i = 0; i < vals.length; i++) if (vals[i].equals(cfg.preset)) { cur = i; break; }
        new AlertDialog.Builder(host)
                .setTitle("壳预设")
                .setSingleChoiceItems(labels, cur, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        cfg.preset = vals[which];
                        d.dismiss();
                        render();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private interface TextCallback { void onText(String s); }
    private interface NumberCallback { void onValue(int v); }

    private EditText styleInput(EditText input, String hint, String text) {
        input.setHint(hint);
        input.setHintTextColor(host.getResources().getColor(R.color.md_text_tertiary));
        input.setTextColor(host.getResources().getColor(R.color.md_text_primary));
        input.setTextSize(14);
        if (text != null) input.setText(text);
        input.setSelection(input.getText().length());
        return input;
    }

    private void promptText(String title, String initial, final TextCallback cb) {
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), dp(4));
        final EditText input = styleInput(new EditText(host), "", initial == null ? "" : initial);
        box.addView(input);
        new AlertDialog.Builder(host)
                .setTitle(title)
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        cb.onText(input.getText().toString().trim());
                    }
                })
                .show();
    }

    private void promptNumber(String title, String initial, final NumberCallback cb) {
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), dp(4));
        final EditText input = styleInput(new EditText(host), "3000-30000", initial);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        box.addView(input);
        new AlertDialog.Builder(host)
                .setTitle(title)
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        try {
                            cb.onValue(Integer.parseInt(input.getText().toString().trim()));
                        } catch (Throwable t) {
                            GlassToast.warning(host, "请输入数字");
                        }
                    }
                })
                .show();
    }

    private void promptInjectPath() {
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), dp(4));
        final EditText input = styleInput(new EditText(host), "/sdcard/.../libxxx.so",
                cfg.injectPath == null ? "" : cfg.injectPath);
        box.addView(input);
        new AlertDialog.Builder(host)
                .setTitle("Inject So")
                .setView(box)
                .setNegativeButton("取消", null)
                .setNeutralButton("选择文件…", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        listener.onPickInject();
                    }
                })
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        cfg.injectPath = input.getText().toString().trim();
                        cfg.setHasMode(LidumpConfig.MODE_INJECT, true);
                        render();
                    }
                })
                .show();
    }

    /* ---------------- 行样式（复刻 AppSetCfg） ---------------- */

    private void section(String text) {
        TextView t = new TextView(host);
        t.setText(text);
        t.setTextColor(host.getResources().getColor(R.color.md_text_secondary));
        t.setTextSize(13);
        t.setTypeface(t.getTypeface(), Typeface.BOLD);
        t.setPadding(dp(4), dp(14), 0, dp(4));
        container.addView(t, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private LinearLayout newRow() {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setBackgroundResource(R.drawable.md_card_bg);
        row.setClickable(true);
        row.setFocusable(true);
        TypedValue outValue = new TypedValue();
        host.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, outValue, true);
        row.setForeground(androidx.core.content.res.ResourcesCompat.getDrawable(
                host.getResources(), outValue.resourceId, host.getTheme()));
        row.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        row.setLayoutParams(lp);
        return row;
    }

    private TextView addTitle(LinearLayout row, String text) {
        TextView t = new TextView(host);
        t.setText(text);
        t.setTextColor(host.getResources().getColor(R.color.md_text_primary));
        t.setTextSize(15);
        t.setTypeface(t.getTypeface(), Typeface.BOLD);
        row.addView(t, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return t;
    }

    private TextView addValueView(LinearLayout row, String text, int color) {
        TextView v = new TextView(host);
        v.setText(text);
        v.setTextColor(color);
        v.setTextSize(13);
        v.setMaxLines(1);
        v.setEllipsize(android.text.TextUtils.TruncateAt.END);
        v.setMaxWidth(dp(190));
        row.addView(v, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return v;
    }

    private void addPick(String title, boolean selected, View.OnClickListener click) {
        LinearLayout row = newRow();
        addTitle(row, title);
        addValueView(row, selected ? "● 已选" : "○",
                host.getResources().getColor(selected ? R.color.md_primary : R.color.md_text_tertiary));
        row.setOnClickListener(click);
        container.addView(row);
    }

    private void addToggle(String title, boolean on, View.OnClickListener click) {
        LinearLayout row = newRow();
        addTitle(row, title);
        addValueView(row, on ? "已开启" : "未开启",
                host.getResources().getColor(on ? R.color.md_success : R.color.md_text_tertiary));
        row.setOnClickListener(click);
        container.addView(row);
    }

    private void addValue(String title, String value, View.OnClickListener click) {
        LinearLayout row = newRow();
        addTitle(row, title);
        addValueView(row, value == null ? "" : value, host.getResources().getColor(R.color.md_text_secondary));
        row.setOnClickListener(click);
        container.addView(row);
    }

    private void addInfo(String text) {
        TextView t = new TextView(host);
        t.setText(text);
        t.setTextColor(host.getResources().getColor(R.color.md_text_secondary));
        t.setTextSize(12);
        t.setLineSpacing(2f, 1f);
        t.setBackgroundResource(R.drawable.md_card_bg);
        t.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        t.setLayoutParams(lp);
        container.addView(t);
    }

    private void addWarn(String text, boolean danger) {
        TextView t = new TextView(host);
        t.setText(text);
        t.setTextColor(host.getResources().getColor(danger ? R.color.md_danger : R.color.md_warning));
        t.setTextSize(12);
        t.setLineSpacing(2f, 1f);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(8));
        bg.setColor(host.getResources().getColor(danger ? R.color.md_danger_bg : R.color.md_warning_bg));
        t.setBackground(bg);
        t.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        t.setLayoutParams(lp);
        container.addView(t);
    }

    private static String presetLabel(String preset) {
        if ("ijiami".equals(preset)) return "爱加密";
        if ("360".equals(preset)) return "360 加固";
        if ("bangcle".equals(preset)) return "梆梆";
        if ("tencent".equals(preset)) return "乐固 / 腾讯";
        if ("nadu".equals(preset)) return "娜迦";
        return "自动（跟随壳识别）";
    }

    private static String quote(String s) {
        return s == null ? "" : s.replace("'", "'\\''");
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                host.getResources().getDisplayMetrics());
    }
}
