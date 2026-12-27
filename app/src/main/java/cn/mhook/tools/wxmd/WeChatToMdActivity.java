package cn.mhook.tools.wxmd;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.InputMethodManager;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 公众号文章转 Markdown：输入文章链接 -> 解析 -> 保存 .md 到系统 Download 文件夹。
 */
public class WeChatToMdActivity extends Activity {

    private static final int C_PRIMARY = 0xFF4C7591;
    private static final int C_DARK = 0xFF3F6379;
    private static final int C_TEXT = 0xFF20242A;
    private static final int C_SUB = 0xFF68717D;
    private static final int C_BG = 0xFFF4F6F8;
    private static final int C_ERROR = 0xFFE5484D;

    private static final String PREFS = "wxmd_prefs";
    private static final String KEY_HISTORY = "history";
    private static final int REQ_STORAGE = 1001;
    private static final int MAX_HISTORY = 8;

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private EditText urlInput;
    private TextView convertBtn;
    private TextView statusText;
    private TextView resTitle;
    private TextView resMeta;
    private TextView resStats;
    private TextView resPath;
    private TextView resImages;
    private ProgressBar progress;
    private LinearLayout resultCard;
    private LinearLayout historyList;
    private TextView resultLabel;

    private Switch imgBedSwitch;
    private RadioGroup imgBedGroup;
    private LinearLayout imgBedOptions;
    private boolean imgBedEnabled = true;
    private String imgBedProvider = "auto";
    private final String[] providerKeys = {"auto", "picui", "imgchr", "boltp"};

    private Switch aiSwitch;
    private LinearLayout aiOptions;
    private TextView aiStatus;
    private TextView aiStyleBtn;
    private TextView aiInfo;
    private TextView aiRewriteBtn;
    private boolean aiEnabled = false;
    private String aiBaseUrl = "https://api.openai.com/v1";
    private String aiApiKey = "";
    private String aiModel = "";
    private String aiStyleKey = "tech";
    private String aiCustomStyle = "";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private ExecutorService executor;

    private String lastMarkdown = "";
    private String lastDisplayName = "";
    private String lastBaseMarkdown = "";
    private String lastTitleForAi = "";
    private String lastOrigPath = "";
    private String lastAiPath = "";
    private Pending pending;
    private PendingAi pendingAi;
    private final ArrayList<HistoryItem> history = new ArrayList<>();

    private static class AiOutcome {
        String markdown;
        String error = "";
        String styleKey = "";
        String styleLabel = "";
        String styleShort = "";
        String model = "";
    }

    private static class PendingAi {
        String md;
        String title;
        String styleKey;
        String styleLabel;
        String styleShort;
    }

    private static class Pending {
        final ArticleConverter.Result res;
        final ImageBed.TransferResult transfer;
        final AiOutcome ai;

        Pending(ArticleConverter.Result res, ImageBed.TransferResult transfer, AiOutcome ai) {
            this.res = res;
            this.transfer = transfer;
            this.ai = ai;
        }
    }

    private static class SaveOutcome {
        String displayName;
        String displayPath;
        String uriString;
    }

    private static class HistoryItem {
        String title;
        String displayName;
        String displayPath;
        String uriString;
        long ts;
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(0xFF4C7591);
        getWindow().setNavigationBarColor(0xFF4C7591);
        getWindow().getDecorView().setSystemUiVisibility(0);
        executor = Executors.newSingleThreadExecutor();
        loadSettings();
        loadHistory();
        setContentView(buildUi());
        refreshHistory();
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // 界面构建
    // ------------------------------------------------------------------

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private GradientDrawable roundRect(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundRect(Color.WHITE, 16));
        card.setElevation(dp(1.5f));
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.bottomMargin = dp(14);
        card.setLayoutParams(lp);
        return card;
    }

    private TextView makeButton(String text, int textColor, int bgColor, int rippleColor, int strokeColor) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextSize(14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(textColor);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setSingleLine(true);
        GradientDrawable base = roundRect(bgColor, 12);
        if (strokeColor != 0) {
            base.setStroke(dp(1), strokeColor);
        }
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), base, null));
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    private TextView makePrimaryButton(String text) {
        return makeButton(text, Color.WHITE, C_PRIMARY, 0x40FFFFFF, 0);
    }

    private TextView makeGhostButton(String text) {
        return makeButton(text, 0xFF3F6379, 0xFFEAF2F8, 0x334C7591, 0xFFC4D7E4);
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);

        // 顶部标题栏
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(22), dp(24), dp(22), dp(22));
        header.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0xFF5A84A0, 0xFF4C7591}));
        TextView back = new TextView(this);
        back.setText("‹ 返回");
        back.setTextColor(0xE6FFFFFF);
        back.setTextSize(13);
        back.setPadding(0, 0, 0, dp(10));
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        header.addView(back);
        TextView h1 = new TextView(this);
        h1.setText("公众号文章转 Markdown");
        h1.setTextColor(Color.WHITE);
        h1.setTextSize(23);
        h1.setTypeface(Typeface.DEFAULT_BOLD);
        TextView h2 = new TextView(this);
        h2.setText("粘贴文章链接，一键保存 .md 文件到手机 Download 文件夹");
        h2.setTextColor(0xDEFFFFFF);
        h2.setTextSize(12.5f);
        h2.setPadding(0, dp(7), 0, 0);
        header.addView(h1);
        header.addView(h2);
        root.addView(header, new LinearLayout.LayoutParams(MATCH, WRAP));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(16), dp(16), dp(28));
        scroll.addView(content, new ScrollView.LayoutParams(MATCH, WRAP));
        root.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1f));

        // 输入卡片
        LinearLayout inputCard = makeCard();
        TextView label = new TextView(this);
        label.setText("文章链接");
        label.setTextColor(C_TEXT);
        label.setTextSize(14);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        inputCard.addView(label);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        rowLp.topMargin = dp(10);
        inputCard.addView(row, rowLp);

        urlInput = new EditText(this);
        urlInput.setHint("https://mp.weixin.qq.com/s/...");
        urlInput.setHintTextColor(0xFF9CA3AF);
        urlInput.setTextColor(C_TEXT);
        urlInput.setTextSize(14);
        urlInput.setBackground(roundRect(0xFFF3F4F6, 12));
        urlInput.setPadding(dp(14), dp(13), dp(14), dp(13));
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        urlInput.setMaxLines(3);
        urlInput.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        urlInput.setHighlightColor(0x334C7591);
        row.addView(urlInput, new LinearLayout.LayoutParams(0, WRAP, 1f));

        TextView pasteBtn = makeGhostButton("粘贴");
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(WRAP, dp(48));
        plp.leftMargin = dp(10);
        row.addView(pasteBtn, plp);
        pasteBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onPasteClick();
            }
        });

        convertBtn = makePrimaryButton("转换为 Markdown");
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(MATCH, dp(50));
        clp.topMargin = dp(14);
        inputCard.addView(convertBtn, clp);
        convertBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startConvert();
            }
        });

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setIndeterminateTintList(ColorStateList.valueOf(C_PRIMARY));
        progress.setVisibility(View.GONE);
        LinearLayout.LayoutParams prlp = new LinearLayout.LayoutParams(MATCH, dp(4));
        prlp.topMargin = dp(14);
        inputCard.addView(progress, prlp);

        statusText = new TextView(this);
        statusText.setTextSize(13);
        statusText.setTextColor(C_SUB);
        statusText.setVisibility(View.GONE);
        statusText.setLineSpacing(0, 1.2f);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        stlp.topMargin = dp(10);
        inputCard.addView(statusText, stlp);

        content.addView(inputCard);

        // 图片转存选项卡片
        LinearLayout optCard = makeCard();
        LinearLayout swRow = new LinearLayout(this);
        swRow.setOrientation(LinearLayout.HORIZONTAL);
        swRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView optTitle = new TextView(this);
        optTitle.setText("图片转存到图床");
        optTitle.setTextColor(C_TEXT);
        optTitle.setTextSize(14);
        optTitle.setTypeface(Typeface.DEFAULT_BOLD);
        swRow.addView(optTitle, new LinearLayout.LayoutParams(0, WRAP, 1f));
        imgBedSwitch = new Switch(this);
        imgBedSwitch.setChecked(imgBedEnabled);
        swRow.addView(imgBedSwitch);
        optCard.addView(swRow, new LinearLayout.LayoutParams(MATCH, WRAP));

        TextView optSub = new TextView(this);
        optSub.setText("转换后自动下载文章图片并上传到公益图床，Markdown 里的图片链接会替换成图床外链，适合发布到自己的网站。");
        optSub.setTextColor(C_SUB);
        optSub.setTextSize(12);
        optSub.setLineSpacing(0, 1.2f);
        LinearLayout.LayoutParams oslp = new LinearLayout.LayoutParams(MATCH, WRAP);
        oslp.topMargin = dp(4);
        optCard.addView(optSub, oslp);

        imgBedOptions = new LinearLayout(this);
        imgBedOptions.setOrientation(LinearLayout.VERTICAL);
        imgBedOptions.setVisibility(imgBedEnabled ? View.VISIBLE : View.GONE);
        LinearLayout.LayoutParams oblp = new LinearLayout.LayoutParams(MATCH, WRAP);
        oblp.topMargin = dp(8);
        optCard.addView(imgBedOptions, oblp);

        imgBedGroup = new RadioGroup(this);
        imgBedGroup.setOrientation(RadioGroup.VERTICAL);
        String[] radioTexts = {
                "自动选择（PicUI → 路过图床 → 闪电图床 依次尝试）",
                "PicUI 图床（免登录，推荐）",
                "路过图床（免登录，游客图片约 30 天有效）",
                "闪电图床（免登录，游客图片约 30 天有效）"
        };
        int checkedIdx = 0;
        for (int i = 0; i < providerKeys.length; i++) {
            if (providerKeys[i].equals(imgBedProvider)) {
                checkedIdx = i;
            }
        }
        for (int i = 0; i < radioTexts.length; i++) {
            RadioButton rb = new RadioButton(this);
            rb.setId(View.generateViewId());
            rb.setText(radioTexts[i]);
            rb.setTextColor(C_TEXT);
            rb.setTextSize(13);
            rb.setPadding(0, dp(2), 0, dp(2));
            imgBedGroup.addView(rb);
            if (i == checkedIdx) {
                imgBedGroup.check(rb.getId());
            }
        }
        imgBedOptions.addView(imgBedGroup);

        TextView optHint = new TextView(this);
        optHint.setText("公益图床由第三方免费运营，容量、有效期与限额以其站点规则为准（路过图床、闪电图床的游客图片约 30 天后失效）。上传失败的图片会自动保留原微信链接。");
        optHint.setTextColor(0xFF9AA3AF);
        optHint.setTextSize(11.5f);
        optHint.setLineSpacing(0, 1.2f);
        LinearLayout.LayoutParams ohlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        ohlp.topMargin = dp(8);
        imgBedOptions.addView(optHint, ohlp);

        imgBedSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                imgBedEnabled = isChecked;
                imgBedOptions.setVisibility(isChecked ? View.VISIBLE : View.GONE);
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("imgbed_on", isChecked).apply();
            }
        });
        imgBedGroup.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup group, int checkedId) {
                View v = group.findViewById(checkedId);
                int idx = v == null ? -1 : group.indexOfChild(v);
                if (idx >= 0 && idx < providerKeys.length) {
                    imgBedProvider = providerKeys[idx];
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("imgbed_provider", imgBedProvider).apply();
                }
            }
        });
        content.addView(optCard);

        // AI 改写卡片
        LinearLayout aiCard = makeCard();
        LinearLayout aiSwRow = new LinearLayout(this);
        aiSwRow.setOrientation(LinearLayout.HORIZONTAL);
        aiSwRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView aiTitle = new TextView(this);
        aiTitle.setText("AI 改写文章");
        aiTitle.setTextColor(C_TEXT);
        aiTitle.setTextSize(14);
        aiTitle.setTypeface(Typeface.DEFAULT_BOLD);
        aiSwRow.addView(aiTitle, new LinearLayout.LayoutParams(0, WRAP, 1f));
        aiSwitch = new Switch(this);
        aiSwitch.setChecked(aiEnabled);
        aiSwRow.addView(aiSwitch);
        aiCard.addView(aiSwRow, new LinearLayout.LayoutParams(MATCH, WRAP));

        TextView aiSub = new TextView(this);
        aiSub.setText("使用 OpenAI 兼容接口（OpenAI / DeepSeek / Kimi / 通义千问 / OpenRouter 等），用你自己的 API Key 按所选风格改写正文；图片链接和代码块保持不变。");
        aiSub.setTextColor(C_SUB);
        aiSub.setTextSize(12);
        aiSub.setLineSpacing(0, 1.2f);
        LinearLayout.LayoutParams aslp = new LinearLayout.LayoutParams(MATCH, WRAP);
        aslp.topMargin = dp(4);
        aiCard.addView(aiSub, aslp);

        aiOptions = new LinearLayout(this);
        aiOptions.setOrientation(LinearLayout.VERTICAL);
        aiOptions.setVisibility(aiEnabled ? View.VISIBLE : View.GONE);
        LinearLayout.LayoutParams aolp = new LinearLayout.LayoutParams(MATCH, WRAP);
        aolp.topMargin = dp(10);
        aiCard.addView(aiOptions, aolp);

        aiStatus = new TextView(this);
        aiStatus.setTextColor(C_SUB);
        aiStatus.setTextSize(12);
        aiStatus.setLineSpacing(0, 1.2f);
        aiStatus.setBackground(roundRect(0xFFF5F7FA, 10));
        aiStatus.setPadding(dp(12), dp(9), dp(12), dp(9));
        aiOptions.addView(aiStatus, new LinearLayout.LayoutParams(MATCH, WRAP));

        aiStyleBtn = makeGhostButton("改写风格");
        LinearLayout.LayoutParams asblp = new LinearLayout.LayoutParams(MATCH, dp(42));
        asblp.topMargin = dp(10);
        aiOptions.addView(aiStyleBtn, asblp);
        aiStyleBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showStylePicker(false);
            }
        });

        TextView aiConfigBtn = makePrimaryButton("配置接口与模型");
        LinearLayout.LayoutParams aclp = new LinearLayout.LayoutParams(MATCH, dp(44));
        aclp.topMargin = dp(10);
        aiOptions.addView(aiConfigBtn, aclp);
        aiConfigBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showAiConfigDialog();
            }
        });

        TextView aiHint = new TextView(this);
        aiHint.setText("开启后，转换并完成图片转存会自动按所选风格改写，另存为「标题-风格版.md」，原稿一并保留；也可在转换结果里手动点击「AI 改写当前文章」。API Key 仅保存在本机；长文改写可能需要 1–3 分钟。");
        aiHint.setTextColor(0xFF9AA3AF);
        aiHint.setTextSize(11.5f);
        aiHint.setLineSpacing(0, 1.2f);
        LinearLayout.LayoutParams ahlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        ahlp.topMargin = dp(8);
        aiOptions.addView(aiHint, ahlp);

        aiSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                aiEnabled = isChecked;
                aiOptions.setVisibility(isChecked ? View.VISIBLE : View.GONE);
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("ai_on", isChecked).apply();
                if (isChecked && !aiConfigured()) {
                    Toast.makeText(WeChatToMdActivity.this, "请先配置接口地址、API Key 和模型", Toast.LENGTH_SHORT).show();
                    showAiConfigDialog();
                }
            }
        });
        content.addView(aiCard);

        // 结果卡片
        resultCard = makeCard();
        resultCard.setVisibility(View.GONE);
        resultLabel = new TextView(this);
        resultLabel.setText("转换成功");
        resultLabel.setTextColor(C_DARK);
        resultLabel.setTextSize(13);
        resultLabel.setTypeface(Typeface.DEFAULT_BOLD);
        resultCard.addView(resultLabel);

        resTitle = new TextView(this);
        resTitle.setTextColor(C_TEXT);
        resTitle.setTextSize(17);
        resTitle.setTypeface(Typeface.DEFAULT_BOLD);
        resTitle.setLineSpacing(0, 1.15f);
        LinearLayout.LayoutParams rtlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        rtlp.topMargin = dp(8);
        resultCard.addView(resTitle, rtlp);

        resMeta = new TextView(this);
        resMeta.setTextColor(C_SUB);
        resMeta.setTextSize(12.5f);
        LinearLayout.LayoutParams rmlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        rmlp.topMargin = dp(6);
        resultCard.addView(resMeta, rmlp);

        resStats = new TextView(this);
        resStats.setTextColor(0xFF4B5563);
        resStats.setTextSize(12.5f);
        resStats.setBackground(roundRect(0xFFF5F7FA, 10));
        resStats.setPadding(dp(12), dp(10), dp(12), dp(10));
        resStats.setLineSpacing(0, 1.25f);
        LinearLayout.LayoutParams rslp = new LinearLayout.LayoutParams(MATCH, WRAP);
        rslp.topMargin = dp(10);
        resultCard.addView(resStats, rslp);

        resPath = new TextView(this);
        resPath.setTextColor(C_DARK);
        resPath.setTextSize(12.5f);
        LinearLayout.LayoutParams rplp = new LinearLayout.LayoutParams(MATCH, WRAP);
        rplp.topMargin = dp(8);
        resultCard.addView(resPath, rplp);

        resImages = new TextView(this);
        resImages.setTextColor(C_DARK);
        resImages.setTextSize(12.5f);
        resImages.setVisibility(View.GONE);
        resImages.setLineSpacing(0, 1.2f);
        LinearLayout.LayoutParams rilp = new LinearLayout.LayoutParams(MATCH, WRAP);
        rilp.topMargin = dp(6);
        resultCard.addView(resImages, rilp);

        aiInfo = new TextView(this);
        aiInfo.setTextColor(C_SUB);
        aiInfo.setTextSize(12.5f);
        aiInfo.setVisibility(View.GONE);
        aiInfo.setLineSpacing(0, 1.2f);
        LinearLayout.LayoutParams ailp = new LinearLayout.LayoutParams(MATCH, WRAP);
        ailp.topMargin = dp(6);
        resultCard.addView(aiInfo, ailp);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams brlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        brlp.topMargin = dp(14);
        resultCard.addView(btnRow, brlp);

        aiRewriteBtn = makeGhostButton("AI 改写当前文章");
        LinearLayout.LayoutParams arlp = new LinearLayout.LayoutParams(MATCH, dp(42));
        arlp.topMargin = dp(10);
        resultCard.addView(aiRewriteBtn, arlp);
        aiRewriteBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onAiRewriteClick();
            }
        });

        final TextView viewBtn = makePrimaryButton("查看 Markdown");
        LinearLayout.LayoutParams vblp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        vblp.rightMargin = dp(10);
        btnRow.addView(viewBtn, vblp);
        viewBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!lastMarkdown.isEmpty()) {
                    showMarkdownDialog(lastDisplayName.isEmpty() ? "Markdown" : lastDisplayName, lastMarkdown);
                }
            }
        });

        final TextView copyBtn = makeGhostButton("复制全文");
        btnRow.addView(copyBtn, new LinearLayout.LayoutParams(dp(96), dp(44)));
        copyBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!lastMarkdown.isEmpty()) {
                    copyText(lastMarkdown, "已复制 Markdown 到剪贴板");
                }
            }
        });

        content.addView(resultCard);

        // 历史记录卡片
        LinearLayout histCard = makeCard();
        TextView histTitle = new TextView(this);
        histTitle.setText("最近转换");
        histTitle.setTextColor(C_TEXT);
        histTitle.setTextSize(14);
        histTitle.setTypeface(Typeface.DEFAULT_BOLD);
        histCard.addView(histTitle);

        historyList = new LinearLayout(this);
        historyList.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams hllp = new LinearLayout.LayoutParams(MATCH, WRAP);
        hllp.topMargin = dp(6);
        histCard.addView(historyList, hllp);
        content.addView(histCard);

        TextView hint = new TextView(this);
        hint.setText("提示：生成的文件保存在手机「Download」文件夹，可在系统文件管理器中找到；点击历史记录可再次查看内容。");
        hint.setTextColor(0xFF9AA3AF);
        hint.setTextSize(12);
        hint.setLineSpacing(0, 1.25f);
        hint.setPadding(dp(4), 0, dp(4), 0);
        content.addView(hint, new LinearLayout.LayoutParams(MATCH, WRAP));

        refreshAiUi();
        return root;
    }

    // ------------------------------------------------------------------
    // 输入与转换
    // ------------------------------------------------------------------

    private void onPasteClick() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip() || cm.getPrimaryClip() == null
                || cm.getPrimaryClip().getItemCount() == 0) {
            Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show();
            return;
        }
        CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
        String text = cs == null ? "" : cs.toString().trim();
        if (text.isEmpty()) {
            Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show();
            return;
        }
        Matcher m = Pattern.compile("https?://[^\\s]+").matcher(text);
        if (m.find()) {
            String u = m.group();
            while (u.length() > 0 && ")。，,;）\"'".indexOf(u.charAt(u.length() - 1)) >= 0) {
                u = u.substring(0, u.length() - 1);
            }
            text = u;
        }
        urlInput.setText(text);
        urlInput.setSelection(text.length());
        Toast.makeText(this, "已粘贴", Toast.LENGTH_SHORT).show();
    }

    private void hideKeyboard() {
        View focus = getCurrentFocus();
        if (focus != null) {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
            }
            focus.clearFocus();
        }
    }

    private void showLoading(boolean loading) {
        progress.setVisibility(loading ? View.VISIBLE : View.GONE);
        convertBtn.setEnabled(!loading);
        convertBtn.setAlpha(loading ? 0.6f : 1f);
        if (loading) {
            statusText.setVisibility(View.VISIBLE);
            statusText.setTextColor(C_SUB);
        }
    }

    private void showError(String msg) {
        showLoading(false);
        statusText.setVisibility(View.VISIBLE);
        statusText.setTextColor(C_ERROR);
        statusText.setText(msg);
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }

    private void startConvert() {
        if (!convertBtn.isEnabled()) {
            return;
        }
        final String raw = urlInput.getText().toString();
        hideKeyboard();
        try {
            ArticleConverter.normalizeUrl(raw);
        } catch (ArticleConverter.ConvertError e) {
            showError(e.getMessage());
            return;
        }
        showLoading(true);
        statusText.setText("正在抓取文章…");
        resultCard.setVisibility(View.GONE);
        final boolean doTransfer = imgBedEnabled;
        final String providerChoice = imgBedProvider;
        final boolean doAi = aiEnabled;
        final boolean aiReady = aiConfigured();
        final String aiBaseSnap = aiBaseUrl;
        final String aiKeySnap = aiApiKey;
        final String aiModelSnap = aiModel;
        final String aiStyleKeySnap = aiStyleKey;
        final String aiStyleLabelSnap = currentStyleLabel();
        final String aiStyleShortSnap = AiRewriter.styleShort(aiStyleKeySnap);
        final String aiStylePromptSnap = AiRewriter.stylePrompt(aiStyleKeySnap, aiCustomStyle);
        executor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    String url = ArticleConverter.normalizeUrl(raw);
                    final ArticleConverter.FetchResult fr = ArticleConverter.fetchHtml(url);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isFinishing()) {
                                statusText.setText("正在解析正文并转换为 Markdown…");
                            }
                        }
                    });
                    final ArticleConverter.Result res = ArticleConverter.parseArticle(fr.html, fr.finalUrl);
                    final ImageBed.TransferResult transfer;
                    if (doTransfer) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!isFinishing()) {
                                    statusText.setVisibility(View.VISIBLE);
                                    statusText.setTextColor(C_SUB);
                                    statusText.setText("正在下载并转存文章图片…");
                                }
                            }
                        });
                        transfer = ImageBed.transfer(res.markdown, providerChoice, new ImageBed.Progress() {
                            @Override
                            public void onProgress(final int done, final int total) {
                                final String msg = done >= total ? "正在完成图片转存…" : "正在转存图片 " + done + "/" + total + "…";
                                ui.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (!isFinishing()) {
                                            statusText.setText(msg);
                                        }
                                    }
                                });
                            }
                        });
                        res.markdown = transfer.markdown;
                        ArticleConverter.recomputeStats(res);
                    } else {
                        transfer = null;
                    }
                    final AiOutcome ai;
                    if (doAi) {
                        ai = new AiOutcome();
                        ai.styleKey = aiStyleKeySnap;
                        ai.styleLabel = aiStyleLabelSnap;
                        ai.styleShort = aiStyleShortSnap;
                        ai.model = aiModelSnap;
                        if (!aiReady) {
                            ai.error = "未配置接口地址或模型，请先点击「配置接口与模型」";
                        } else {
                            ui.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (!isFinishing()) {
                                        statusText.setVisibility(View.VISIBLE);
                                        statusText.setTextColor(C_SUB);
                                        statusText.setText("AI 正在改写文章（" + aiStyleLabelSnap + "），长文可能需 1–3 分钟…");
                                    }
                                }
                            });
                            try {
                                ai.markdown = AiRewriter.rewrite(aiBaseSnap, aiKeySnap, aiModelSnap,
                                        aiStyleKeySnap, aiStylePromptSnap, res.markdown);
                            } catch (AiRewriter.AiError e) {
                                ai.error = e.getMessage();
                            } catch (Throwable t) {
                                ai.error = "AI 改写出错：" + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
                            }
                        }
                    } else {
                        ai = null;
                    }
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing()) {
                                return;
                            }
                            showLoading(false);
                            statusText.setVisibility(View.VISIBLE);
                            statusText.setTextColor(C_SUB);
                            statusText.setText("正在保存文件…");
                            pending = new Pending(res, transfer, ai);
                            if (needStoragePermission()) {
                                requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
                                return;
                            }
                            finishSave(res, transfer, ai);
                        }
                    });
                } catch (final ArticleConverter.ConvertError e) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isFinishing()) {
                                showError(e.getMessage());
                            }
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isFinishing()) {
                                showError("转换失败：" + (t.getMessage() == null ? "未知错误" : t.getMessage()));
                            }
                        }
                    });
                }
            }
        });
    }

    private boolean needStoragePermission() {
        return Build.VERSION.SDK_INT < 29
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_STORAGE) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (granted && pending != null) {
                finishSave(pending.res, pending.transfer, pending.ai);
            } else if (granted && pendingAi != null) {
                PendingAi pa = pendingAi;
                pendingAi = null;
                runManualAi(pa.md, pa.title, pa.styleKey, pa.styleLabel, pa.styleShort);
            } else {
                pending = null;
                pendingAi = null;
                showError("未授予存储权限，无法保存到 Download 文件夹");
            }
        }
    }

    private void finishSave(ArticleConverter.Result res, ImageBed.TransferResult transfer, AiOutcome ai) {
        pending = null;
        try {
            SaveOutcome so = saveMarkdown(res.title, res.markdown);
            lastMarkdown = res.markdown;
            lastDisplayName = so.displayName;
            lastBaseMarkdown = res.markdown;
            lastTitleForAi = res.title;
            lastOrigPath = so.displayPath;
            lastAiPath = "";

            resultCard.setVisibility(View.VISIBLE);
            resultLabel.setText("转换成功");
            resTitle.setText(res.title);
            StringBuilder meta = new StringBuilder();
            if (res.account != null && !res.account.isEmpty()) {
                meta.append("公众号「").append(res.account).append("」");
            }
            if (res.author != null && !res.author.isEmpty()) {
                if (meta.length() > 0) {
                    meta.append(" · ");
                }
                meta.append("作者 ").append(res.author);
            }
            if (res.publishTime != null && !res.publishTime.isEmpty()) {
                if (meta.length() > 0) {
                    meta.append(" · ");
                }
                meta.append(res.publishTime);
            }
            resMeta.setText(meta.toString());
            resMeta.setVisibility(meta.length() > 0 ? View.VISIBLE : View.GONE);
            resStats.setText(buildStats(res));
            resPath.setText("已保存到：" + so.displayPath);

            if (transfer == null) {
                resImages.setVisibility(View.GONE);
            } else if (transfer.total == 0) {
                resImages.setVisibility(View.VISIBLE);
                resImages.setTextColor(C_SUB);
                resImages.setText("正文中没有图片，无需转存");
            } else if (transfer.failed == 0) {
                resImages.setVisibility(View.VISIBLE);
                resImages.setTextColor(C_DARK);
                resImages.setText("图片已转存至 " + transfer.providerLabel + "：" + transfer.uploaded + "/" + transfer.total + " 张，Markdown 链接已替换");
            } else if (transfer.uploaded > 0) {
                resImages.setVisibility(View.VISIBLE);
                resImages.setTextColor(0xFFB45309);
                resImages.setText("图片转存 " + transfer.uploaded + "/" + transfer.total + " 张成功（" + transfer.providerLabel + "），" + transfer.failed + " 张失败并保留原微信链接" + (transfer.lastError.isEmpty() ? "" : "（" + transfer.lastError + "）"));
            } else {
                resImages.setVisibility(View.VISIBLE);
                resImages.setTextColor(0xFFB45309);
                resImages.setText("图片未能转存（" + (transfer.lastError.isEmpty() ? "图床不可用" : transfer.lastError) + "），已保留原微信链接");
            }

            aiInfo.setVisibility(View.GONE);
            aiInfo.setText("");
            addHistory(res.title, so);

            boolean aiSaved = false;
            if (ai != null && ai.markdown != null && !ai.markdown.trim().isEmpty()) {
                SaveOutcome aiSo = null;
                try {
                    aiSo = saveMarkdown(res.title + "-" + ai.styleShort + "版", ai.markdown);
                } catch (Exception e) {
                    aiInfo.setVisibility(View.VISIBLE);
                    aiInfo.setTextColor(0xFFB45309);
                    aiInfo.setText("AI 改写完成，但保存改写稿失败：" + (e.getMessage() == null ? "未知错误" : e.getMessage()));
                }
                if (aiSo != null) {
                    aiSaved = true;
                    lastAiPath = aiSo.displayPath;
                    lastMarkdown = ai.markdown;
                    lastDisplayName = aiSo.displayName;
                    ArticleConverter.Result shown = buildAiShown(res, ai.markdown);
                    String h1 = extractH1(ai.markdown);
                    String displayTitle = h1.isEmpty() ? res.title : h1;
                    resultLabel.setText("AI 改写完成");
                    resTitle.setText(displayTitle);
                    resStats.setText(buildStats(shown));
                    resPath.setText(renderPaths());
                    aiInfo.setVisibility(View.VISIBLE);
                    aiInfo.setTextColor(C_DARK);
                    aiInfo.setText("AI 改写风格：" + ai.styleLabel + " · 模型 " + ai.model);
                    addHistory(displayTitle, aiSo);
                }
            }
            if (!aiSaved && ai != null && ai.error != null && !ai.error.isEmpty()) {
                aiInfo.setVisibility(View.VISIBLE);
                aiInfo.setTextColor(0xFFB45309);
                aiInfo.setText("AI 改写未执行：" + ai.error);
            }

            statusText.setVisibility(View.VISIBLE);
            statusText.setTextColor(C_DARK);
            if (aiSaved) {
                statusText.setText("转换并 AI 改写完成，文件已保存到 Download 文件夹");
                Toast.makeText(this, "AI 改写完成：" + lastDisplayName, Toast.LENGTH_LONG).show();
            } else if (ai != null && ai.markdown != null && !ai.markdown.trim().isEmpty()) {
                statusText.setText("转换完成，但 AI 改写稿保存失败，原稿已保存到 Download 文件夹");
                Toast.makeText(this, "已保存：" + so.displayName, Toast.LENGTH_LONG).show();
            } else {
                statusText.setText("转换完成，文件已保存到 Download 文件夹");
                Toast.makeText(this, "已保存：" + so.displayName, Toast.LENGTH_LONG).show();
            }
        } catch (Exception e) {
            showError("保存失败：" + (e.getMessage() == null ? "未知错误" : e.getMessage()));
        }
    }

    private String formatChars(int chars) {
        if (chars >= 10000) {
            return String.format(Locale.US, "%.1f 万字", chars / 10000.0);
        }
        return chars + " 字";
    }

    private String buildStats(ArticleConverter.Result r) {
        StringBuilder sb = new StringBuilder();
        sb.append(formatChars(r.chars)).append(" · ").append(r.headings).append(" 个标题 · ")
                .append(r.codeBlocks).append(" 个代码块");
        if (r.tables > 0) {
            sb.append(" · ").append(r.tables).append(" 张表格");
        }
        if (r.images > 0) {
            sb.append(" · ").append(r.images).append(" 张图片");
        }
        sb.append(" · ").append(r.lines).append(" 行");
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 保存到 Download 文件夹
    // ------------------------------------------------------------------

    private SaveOutcome saveMarkdown(String title, String md) throws Exception {
        byte[] data = md.getBytes("UTF-8");
        if (Build.VERSION.SDK_INT >= 29) {
            return saveApi29(title, data);
        }
        return saveLegacy(title, data);
    }

    private boolean existsInDownloads(ContentResolver cr, Uri collection, String relPath, String name) {
        Cursor c = null;
        try {
            c = cr.query(collection, new String[]{MediaStore.MediaColumns._ID},
                    MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                    new String[]{name, relPath}, null);
            return c != null && c.getCount() > 0;
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) {
                c.close();
            }
        }
    }

    private SaveOutcome saveApi29(String title, byte[] data) throws Exception {
        ContentResolver cr = getContentResolver();
        Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        String relPath = Environment.DIRECTORY_DOWNLOADS + "/";
        String base = ArticleConverter.safeFilename(title);
        for (int n = 1; n <= 999; n++) {
            String name = n == 1 ? base + ".md" : base + "-" + n + ".md";
            if (existsInDownloads(cr, collection, relPath, name)) {
                continue;
            }
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, "text/markdown");
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, relPath);
            cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = cr.insert(collection, cv);
            if (uri == null) {
                throw new IOException("无法在 Download 文件夹创建文件");
            }
            OutputStream os = null;
            try {
                os = cr.openOutputStream(uri);
                if (os == null) {
                    throw new IOException("无法写入文件");
                }
                os.write(data);
                os.flush();
            } catch (Exception e) {
                try {
                    cr.delete(uri, null, null);
                } catch (Exception ignored) {
                }
                throw e;
            } finally {
                if (os != null) {
                    try {
                        os.close();
                    } catch (IOException ignored) {
                    }
                }
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, done, null, null);

            String actual = name;
            Cursor c = null;
            try {
                c = cr.query(uri, new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null);
                if (c != null && c.moveToFirst()) {
                    String dn = c.getString(0);
                    if (dn != null && !dn.isEmpty()) {
                        actual = dn;
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) {
                    c.close();
                }
            }
            SaveOutcome so = new SaveOutcome();
            so.displayName = actual;
            so.displayPath = "Download/" + actual;
            so.uriString = uri.toString();
            return so;
        }
        throw new IOException("同名文件过多，请先清理 Download 文件夹");
    }

    @SuppressWarnings("deprecation")
    private SaveOutcome saveLegacy(String title, byte[] data) throws Exception {
        File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("无法创建 Download 文件夹");
        }
        String base = ArticleConverter.safeFilename(title);
        for (int n = 1; n <= 999; n++) {
            String name = n == 1 ? base + ".md" : base + "-" + n + ".md";
            File f = new File(dir, name);
            if (f.exists()) {
                continue;
            }
            FileOutputStream fos = new FileOutputStream(f);
            try {
                fos.write(data);
                fos.flush();
            } finally {
                fos.close();
            }
            SaveOutcome so = new SaveOutcome();
            so.displayName = name;
            so.displayPath = "Download/" + name;
            so.uriString = f.getAbsolutePath();
            return so;
        }
        throw new IOException("同名文件过多，请先清理 Download 文件夹");
    }

    private String readMarkdown(String uriString) {
        InputStream in = null;
        try {
            if (uriString.startsWith("content://")) {
                in = getContentResolver().openInputStream(Uri.parse(uriString));
            } else {
                in = new FileInputStream(uriString);
            }
            if (in == null) {
                return null;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 历史记录
    // ------------------------------------------------------------------

    private void loadSettings() {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        imgBedEnabled = sp.getBoolean("imgbed_on", true);
        imgBedProvider = sp.getString("imgbed_provider", "auto");
        boolean valid = false;
        for (String k : providerKeys) {
            if (k.equals(imgBedProvider)) {
                valid = true;
                break;
            }
        }
        if (!valid) {
            imgBedProvider = "auto";
        }
        aiEnabled = sp.getBoolean("ai_on", false);
        aiBaseUrl = sp.getString("ai_base", "https://api.openai.com/v1");
        aiApiKey = sp.getString("ai_key", "");
        aiModel = sp.getString("ai_model", "");
        aiStyleKey = sp.getString("ai_style", "tech");
        aiCustomStyle = sp.getString("ai_custom", "");
        if (AiRewriter.styleIndex(aiStyleKey) == 1 && !"tech".equals(aiStyleKey)) {
            aiStyleKey = "tech";
        }
    }

    private String sanitize(String s) {
        return s == null ? "" : s.replace("\n", " ").replace("\u0001", " ");
    }

    private void loadHistory() {
        history.clear();
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        String raw = sp.getString(KEY_HISTORY, "");
        if (raw == null || raw.isEmpty()) {
            return;
        }
        for (String line : raw.split("\n")) {
            String[] p = line.split("\u0001", -1);
            if (p.length >= 5) {
                HistoryItem h = new HistoryItem();
                h.title = p[0];
                h.displayName = p[1];
                h.displayPath = p[2];
                h.uriString = p[3];
                try {
                    h.ts = Long.parseLong(p[4]);
                } catch (Exception e) {
                    h.ts = 0;
                }
                history.add(h);
            }
        }
    }

    private void saveHistory() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < history.size(); i++) {
            HistoryItem h = history.get(i);
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(sanitize(h.title)).append('\u0001')
                    .append(sanitize(h.displayName)).append('\u0001')
                    .append(sanitize(h.displayPath)).append('\u0001')
                    .append(sanitize(h.uriString)).append('\u0001')
                    .append(h.ts);
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_HISTORY, sb.toString()).apply();
    }

    private void addHistory(String title, SaveOutcome so) {
        for (int i = 0; i < history.size(); i++) {
            if (history.get(i).uriString.equals(so.uriString)) {
                history.remove(i);
                break;
            }
        }
        HistoryItem h = new HistoryItem();
        h.title = title;
        h.displayName = so.displayName;
        h.displayPath = so.displayPath;
        h.uriString = so.uriString;
        h.ts = System.currentTimeMillis();
        history.add(0, h);
        while (history.size() > MAX_HISTORY) {
            history.remove(history.size() - 1);
        }
        saveHistory();
        refreshHistory();
    }

    private String formatTime(long ts) {
        if (ts <= 0) {
            return "";
        }
        return new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(ts));
    }

    private void refreshHistory() {
        if (historyList == null) {
            return;
        }
        historyList.removeAllViews();
        if (history.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("还没有转换记录，转换成功后会自动出现在这里");
            empty.setTextColor(0xFF9AA3AF);
            empty.setTextSize(12.5f);
            empty.setPadding(0, dp(10), 0, dp(4));
            historyList.addView(empty);
            return;
        }
        for (int i = 0; i < history.size(); i++) {
            final HistoryItem h = history.get(i);
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setPadding(dp(12), dp(11), dp(12), dp(11));
            item.setBackground(new RippleDrawable(ColorStateList.valueOf(0x1F4C7591), roundRect(0xFFF7F8FA, 12), null));
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(MATCH, WRAP);
            if (i > 0) {
                ilp.topMargin = dp(8);
            }
            item.setLayoutParams(ilp);

            TextView t = new TextView(this);
            t.setText(h.title);
            t.setTextColor(C_TEXT);
            t.setTextSize(14);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);

            String sub = h.displayName + " · " + formatTime(h.ts);
            TextView s = new TextView(this);
            s.setText(sub);
            s.setTextColor(C_SUB);
            s.setTextSize(11.5f);
            s.setPadding(0, dp(4), 0, 0);
            s.setSingleLine(true);
            s.setEllipsize(TextUtils.TruncateAt.MIDDLE);

            item.addView(t);
            item.addView(s);
            item.setClickable(true);
            item.setFocusable(true);
            item.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openHistory(h);
                }
            });
            historyList.addView(item);
        }
    }

    private void openHistory(HistoryItem h) {
        String md = readMarkdown(h.uriString);
        if (md == null) {
            Toast.makeText(this, "文件已不存在或无法读取", Toast.LENGTH_SHORT).show();
            return;
        }
        showMarkdownDialog(h.displayName, md);
    }

    // ------------------------------------------------------------------
    // 弹窗与复制
    // ------------------------------------------------------------------

    private void copyText(String text, String toast) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) {
            return;
        }
        cm.setPrimaryClip(ClipData.newPlainText("Markdown", text));
        Toast.makeText(this, toast, Toast.LENGTH_SHORT).show();
    }

    private void showMarkdownDialog(String name, final String md) {
        TextView tv = new TextView(this);
        tv.setText(md);
        tv.setTextSize(12);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextColor(C_TEXT);
        tv.setTextIsSelectable(true);
        tv.setLineSpacing(dp(2), 1.0f);
        tv.setPadding(dp(4), dp(8), dp(4), dp(8));

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Color.WHITE);
        sv.setPadding(dp(16), 0, dp(16), 0);
        sv.addView(tv, new ViewGroup.LayoutParams(MATCH, WRAP));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(name)
                .setView(sv)
                .setPositiveButton("关闭", null)
                .setNeutralButton("复制", null)
                .create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyText(md, "已复制 Markdown 到剪贴板");
            }
        });
        Window w = dialog.getWindow();
        if (w != null) {
            int sw = getResources().getDisplayMetrics().widthPixels;
            int sh = getResources().getDisplayMetrics().heightPixels;
            w.setLayout((int) (sw * 0.92f), (int) (sh * 0.78f));
        }
    }

    // ------------------------------------------------------------------
    // AI 改写
    // ------------------------------------------------------------------

    private boolean aiConfigured() {
        return aiBaseUrl != null && !aiBaseUrl.trim().isEmpty()
                && aiModel != null && !aiModel.trim().isEmpty();
    }

    private String currentStyleLabel() {
        if ("custom".equals(aiStyleKey)) {
            return "自定义风格";
        }
        return AiRewriter.styleLabel(aiStyleKey);
    }

    private String maskKey(String k) {
        if (k == null || k.isEmpty()) {
            return "未填写（本地接口可留空）";
        }
        if (k.length() <= 8) {
            return "已保存";
        }
        return k.substring(0, 3) + "****" + k.substring(k.length() - 4);
    }

    private void refreshAiUi() {
        if (aiStatus == null || aiStyleBtn == null) {
            return;
        }
        if (!aiConfigured()) {
            aiStatus.setTextColor(C_SUB);
            aiStatus.setText("未配置：点击下方「配置接口与模型」，填写接口地址、API Key 并选择或获取模型\n常用地址：OpenAI、DeepSeek、Kimi、通义千问、OpenRouter 等均可");
        } else {
            aiStatus.setTextColor(C_TEXT);
            aiStatus.setText("接口：" + aiBaseUrl + "\n模型：" + aiModel + "\nKey：" + maskKey(aiApiKey));
        }
        String label = currentStyleLabel();
        if ("custom".equals(aiStyleKey)) {
            String c = aiCustomStyle == null ? "" : aiCustomStyle.trim();
            label = "自定义风格" + (c.isEmpty() ? "（未填写说明）" : "：" + c);
            if (label.length() > 22) {
                label = label.substring(0, 22) + "…";
            }
        }
        aiStyleBtn.setText("改写风格：" + label);
    }

    private void showStylePicker(final boolean startRewrite) {
        final String[][] styles = AiRewriter.STYLES;
        final String[] labels = new String[styles.length];
        int checked = 0;
        for (int i = 0; i < styles.length; i++) {
            labels[i] = styles[i][1];
            if ("custom".equals(styles[i][0])) {
                labels[i] = "自定义风格…（自行填写要求）";
            }
            if (styles[i][0].equals(aiStyleKey)) {
                checked = i;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle("选择改写风格")
                .setSingleChoiceItems(labels, checked, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        dialog.dismiss();
                        onStyleChosen(which, startRewrite);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void onStyleChosen(int which, boolean startRewrite) {
        String key = AiRewriter.STYLES[which][0];
        if ("custom".equals(key)) {
            showCustomStyleDialog(startRewrite);
            return;
        }
        aiStyleKey = key;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("ai_style", aiStyleKey).apply();
        refreshAiUi();
        if (startRewrite) {
            onAiRewriteConfirmed();
        }
    }

    private void showCustomStyleDialog(final boolean startRewrite) {
        final EditText input = new EditText(this);
        input.setHint("例如：像资深产品经理写的行业观察，克制、有洞见，多用短句");
        input.setText(aiCustomStyle);
        input.setTextSize(14);
        input.setTextColor(C_TEXT);
        input.setBackground(roundRect(0xFFF3F4F6, 10));
        input.setPadding(dp(12), dp(10), dp(12), dp(10));
        input.setMinLines(3);
        input.setGravity(Gravity.TOP | Gravity.START);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), dp(4));
        TextView tip = new TextView(this);
        tip.setText("写下你希望的语气、读者对象、结构或禁忌，AI 会按此改写。");
        tip.setTextColor(C_SUB);
        tip.setTextSize(12);
        box.addView(tip);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(MATCH, WRAP);
        ilp.topMargin = dp(10);
        box.addView(input, ilp);

        final AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("自定义改写风格")
                .setView(box)
                .setPositiveButton("确定", null)
                .setNegativeButton("取消", null)
                .create();
        d.show();
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String t = input.getText().toString().trim();
                if (t.isEmpty()) {
                    Toast.makeText(WeChatToMdActivity.this, "请填写风格说明，例如语气、读者和结构要求", Toast.LENGTH_SHORT).show();
                    return;
                }
                aiStyleKey = "custom";
                aiCustomStyle = t;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putString("ai_style", aiStyleKey)
                        .putString("ai_custom", aiCustomStyle).apply();
                refreshAiUi();
                d.dismiss();
                if (startRewrite) {
                    onAiRewriteConfirmed();
                }
            }
        });
    }

    private void showAiConfigDialog() {
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));

        TextView baseLabel = new TextView(this);
        baseLabel.setText("接口地址（Base URL）");
        baseLabel.setTextColor(C_TEXT);
        baseLabel.setTextSize(13);
        baseLabel.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(baseLabel);

        final EditText baseInput = new EditText(this);
        baseInput.setHint("https://api.openai.com/v1");
        baseInput.setText(aiBaseUrl);
        baseInput.setTextSize(13.5f);
        baseInput.setTextColor(C_TEXT);
        baseInput.setHintTextColor(0xFF9CA3AF);
        baseInput.setBackground(roundRect(0xFFF3F4F6, 10));
        baseInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        baseInput.setSingleLine(true);
        baseInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(MATCH, WRAP);
        blp.topMargin = dp(6);
        box.addView(baseInput, blp);

        TextView presetLink = new TextView(this);
        presetLink.setText("从常用地址选择：OpenAI / DeepSeek / Kimi / 通义 / 智谱 / OpenRouter / 硅基流动 ▾");
        presetLink.setTextColor(0xFF3F6379);
        presetLink.setTextSize(12);
        presetLink.setPadding(0, dp(7), 0, dp(2));
        presetLink.setClickable(true);
        box.addView(presetLink);

        TextView keyLabel = new TextView(this);
        keyLabel.setText("API Key");
        keyLabel.setTextColor(C_TEXT);
        keyLabel.setTextSize(13);
        keyLabel.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(MATCH, WRAP);
        klp.topMargin = dp(10);
        box.addView(keyLabel, klp);

        final EditText keyInput = new EditText(this);
        keyInput.setHint("sk-...（本地接口可留空）");
        keyInput.setText(aiApiKey);
        keyInput.setTextSize(13.5f);
        keyInput.setTextColor(C_TEXT);
        keyInput.setHintTextColor(0xFF9CA3AF);
        keyInput.setBackground(roundRect(0xFFF3F4F6, 10));
        keyInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        keyInput.setSingleLine(true);
        keyInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        LinearLayout.LayoutParams kilp = new LinearLayout.LayoutParams(MATCH, WRAP);
        kilp.topMargin = dp(6);
        box.addView(keyInput, kilp);

        TextView modelLabel = new TextView(this);
        modelLabel.setText("模型");
        modelLabel.setTextColor(C_TEXT);
        modelLabel.setTextSize(13);
        modelLabel.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        mlp.topMargin = dp(10);
        box.addView(modelLabel, mlp);

        final EditText modelInput = new EditText(this);
        modelInput.setHint("例如 gpt-4o-mini / deepseek-chat");
        modelInput.setText(aiModel);
        modelInput.setTextSize(13.5f);
        modelInput.setTextColor(C_TEXT);
        modelInput.setHintTextColor(0xFF9CA3AF);
        modelInput.setBackground(roundRect(0xFFF3F4F6, 10));
        modelInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        modelInput.setSingleLine(true);
        LinearLayout.LayoutParams milp = new LinearLayout.LayoutParams(MATCH, WRAP);
        milp.topMargin = dp(6);
        box.addView(modelInput, milp);

        final TextView fetchBtn = makeGhostButton("从接口获取模型");
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(MATCH, dp(40));
        flp.topMargin = dp(8);
        box.addView(fetchBtn, flp);

        TextView note = new TextView(this);
        note.setText("提示：填写接口地址和 API Key 后点击「从接口获取模型」，会调用 {Base URL}/models 拉取可用模型并校验 Key；也可以手动填写模型名。接口走 OpenAI 兼容协议的 /chat/completions。API Key 只保存在本机，发送给你填写的接口地址。");
        note.setTextColor(0xFF9AA3AF);
        note.setTextSize(11.5f);
        note.setLineSpacing(0, 1.2f);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(MATCH, WRAP);
        nlp.topMargin = dp(8);
        box.addView(note, nlp);

        final ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Color.WHITE);
        sv.addView(box, new ViewGroup.LayoutParams(MATCH, WRAP));

        presetLink.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final String[] labels = {
                        "OpenAI 官方", "DeepSeek 官方", "Kimi（月之暗面）", "通义千问（兼容模式）",
                        "智谱 GLM", "OpenRouter", "硅基流动 SiliconFlow"
                };
                final String[] urls = {
                        "https://api.openai.com/v1",
                        "https://api.deepseek.com/v1",
                        "https://api.moonshot.cn/v1",
                        "https://dashscope.aliyuncs.com/compatible-mode/v1",
                        "https://open.bigmodel.cn/api/paas/v4",
                        "https://openrouter.ai/api/v1",
                        "https://api.siliconflow.cn/v1"
                };
                new AlertDialog.Builder(WeChatToMdActivity.this)
                        .setTitle("常用接口地址")
                        .setItems(labels, new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                baseInput.setText(urls[which]);
                                baseInput.setSelection(urls[which].length());
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            }
        });

        fetchBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final String baseRaw = baseInput.getText().toString().trim();
                final String keyRaw = keyInput.getText().toString().trim();
                try {
                    AiRewriter.normalizeBaseUrl(baseRaw);
                } catch (AiRewriter.AiError e) {
                    Toast.makeText(WeChatToMdActivity.this, e.getMessage(), Toast.LENGTH_SHORT).show();
                    return;
                }
                if (baseRaw.isEmpty()) {
                    Toast.makeText(WeChatToMdActivity.this, "请先填写接口地址", Toast.LENGTH_SHORT).show();
                    return;
                }
                fetchBtn.setEnabled(false);
                fetchBtn.setAlpha(0.6f);
                fetchBtn.setText("正在获取模型…");
                executor.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            final List<String> models = AiRewriter.fetchModels(baseRaw, keyRaw);
                            ui.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (isFinishing()) {
                                        return;
                                    }
                                    fetchBtn.setEnabled(true);
                                    fetchBtn.setAlpha(1f);
                                    fetchBtn.setText("从接口获取模型");
                                    showModelPicker(models, modelInput);
                                }
                            });
                        } catch (final AiRewriter.AiError e) {
                            ui.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (isFinishing()) {
                                        return;
                                    }
                                    fetchBtn.setEnabled(true);
                                    fetchBtn.setAlpha(1f);
                                    fetchBtn.setText("从接口获取模型");
                                    Toast.makeText(WeChatToMdActivity.this, e.getMessage(), Toast.LENGTH_LONG).show();
                                }
                            });
                        } catch (final Throwable t) {
                            ui.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (isFinishing()) {
                                        return;
                                    }
                                    fetchBtn.setEnabled(true);
                                    fetchBtn.setAlpha(1f);
                                    fetchBtn.setText("从接口获取模型");
                                    Toast.makeText(WeChatToMdActivity.this, "获取模型失败：" + (t.getMessage() == null ? "未知错误" : t.getMessage()), Toast.LENGTH_LONG).show();
                                }
                            });
                        }
                    }
                });
            }
        });

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("AI 接口配置")
                .setView(sv)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    String base = AiRewriter.normalizeBaseUrl(baseInput.getText().toString());
                    String key = keyInput.getText().toString().trim();
                    String model = modelInput.getText().toString().trim();
                    if (model.isEmpty()) {
                        Toast.makeText(WeChatToMdActivity.this, "请填写模型，或点击「从接口获取模型」选择", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    aiBaseUrl = base;
                    aiApiKey = key;
                    aiModel = model;
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                            .putString("ai_base", aiBaseUrl)
                            .putString("ai_key", aiApiKey)
                            .putString("ai_model", aiModel)
                            .apply();
                    refreshAiUi();
                    dialog.dismiss();
                    Toast.makeText(WeChatToMdActivity.this, "已保存 AI 配置", Toast.LENGTH_SHORT).show();
                } catch (AiRewriter.AiError e) {
                    Toast.makeText(WeChatToMdActivity.this, e.getMessage(), Toast.LENGTH_SHORT).show();
                }
            }
        });
        Window w = dialog.getWindow();
        if (w != null) {
            int sw = getResources().getDisplayMetrics().widthPixels;
            int sh = getResources().getDisplayMetrics().heightPixels;
            w.setLayout((int) (sw * 0.92f), (int) (sh * 0.80f));
        }
    }

    private void showModelPicker(List<String> models, final EditText modelInput) {
        final String[] arr = models.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle("选择模型（共 " + arr.length + " 个）")
                .setItems(arr, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        modelInput.setText(arr[which]);
                        modelInput.setSelection(arr[which].length());
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void onAiRewriteClick() {
        if (lastBaseMarkdown == null || lastBaseMarkdown.trim().isEmpty()) {
            Toast.makeText(this, "请先转换一篇文章", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!aiConfigured()) {
            Toast.makeText(this, "请先配置接口地址、API Key 和模型", Toast.LENGTH_SHORT).show();
            showAiConfigDialog();
            return;
        }
        if (!convertBtn.isEnabled()) {
            Toast.makeText(this, "正在处理中，请稍候", Toast.LENGTH_SHORT).show();
            return;
        }
        showStylePicker(true);
    }

    private void onAiRewriteConfirmed() {
        if (!aiConfigured()) {
            Toast.makeText(this, "请先配置接口地址、API Key 和模型", Toast.LENGTH_SHORT).show();
            showAiConfigDialog();
            return;
        }
        if (!convertBtn.isEnabled()) {
            Toast.makeText(this, "正在处理中，请稍候", Toast.LENGTH_SHORT).show();
            return;
        }
        String styleKey = aiStyleKey;
        String styleLabel = currentStyleLabel();
        String styleShort = AiRewriter.styleShort(styleKey);
        if (needStoragePermission()) {
            pendingAi = new PendingAi();
            pendingAi.md = lastBaseMarkdown;
            pendingAi.title = lastTitleForAi;
            pendingAi.styleKey = styleKey;
            pendingAi.styleLabel = styleLabel;
            pendingAi.styleShort = styleShort;
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
            return;
        }
        runManualAi(lastBaseMarkdown, lastTitleForAi, styleKey, styleLabel, styleShort);
    }

    private void runManualAi(final String baseMd, final String title, final String styleKey,
                             final String styleLabel, final String styleShort) {
        if (!convertBtn.isEnabled()) {
            Toast.makeText(this, "正在处理中，请稍候", Toast.LENGTH_SHORT).show();
            return;
        }
        final String baseSnap = aiBaseUrl;
        final String keySnap = aiApiKey;
        final String modelSnap = aiModel;
        final String promptSnap = AiRewriter.stylePrompt(styleKey, aiCustomStyle);
        showLoading(true);
        statusText.setVisibility(View.VISIBLE);
        statusText.setTextColor(C_SUB);
        statusText.setText("AI 正在改写文章（" + styleLabel + "），长文可能需 1–3 分钟…");
        executor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final String md = AiRewriter.rewrite(baseSnap, keySnap, modelSnap, styleKey, promptSnap, baseMd);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing()) {
                                return;
                            }
                            try {
                                SaveOutcome so = saveMarkdown(title + "-" + styleShort + "版", md);
                                ArticleConverter.Result temp = new ArticleConverter.Result();
                                temp.markdown = md;
                                ArticleConverter.recomputeStats(temp);
                                lastMarkdown = md;
                                lastDisplayName = so.displayName;
                                lastBaseMarkdown = baseMd;
                                lastTitleForAi = title;
                                lastAiPath = so.displayPath;
                                String h1 = extractH1(md);
                                String displayTitle = h1.isEmpty() ? title : h1;
                                resultLabel.setText("AI 改写完成");
                                resTitle.setText(displayTitle);
                                resStats.setText(buildStats(temp));
                                resPath.setText(renderPaths());
                                aiInfo.setVisibility(View.VISIBLE);
                                aiInfo.setTextColor(C_DARK);
                                aiInfo.setText("AI 改写风格：" + styleLabel + " · 模型 " + modelSnap);
                                addHistory(displayTitle, so);
                                showLoading(false);
                                statusText.setVisibility(View.VISIBLE);
                                statusText.setTextColor(C_DARK);
                                statusText.setText("AI 改写完成，改写稿已保存到 Download 文件夹");
                                Toast.makeText(WeChatToMdActivity.this, "已保存：" + so.displayName, Toast.LENGTH_LONG).show();
                            } catch (Exception e) {
                                showError("保存改写稿失败：" + (e.getMessage() == null ? "未知错误" : e.getMessage()));
                            }
                        }
                    });
                } catch (final AiRewriter.AiError e) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing()) {
                                return;
                            }
                            showLoading(false);
                            statusText.setVisibility(View.VISIBLE);
                            statusText.setTextColor(C_ERROR);
                            statusText.setText("AI 改写失败：" + e.getMessage());
                            aiInfo.setVisibility(View.VISIBLE);
                            aiInfo.setTextColor(0xFFB45309);
                            aiInfo.setText("AI 改写失败：" + e.getMessage());
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing()) {
                                return;
                            }
                            showLoading(false);
                            statusText.setVisibility(View.VISIBLE);
                            statusText.setTextColor(C_ERROR);
                            statusText.setText("AI 改写失败：" + (t.getMessage() == null ? "未知错误" : t.getMessage()));
                        }
                    });
                }
            }
        });
    }

    private ArticleConverter.Result buildAiShown(ArticleConverter.Result res, String md) {
        ArticleConverter.Result r = new ArticleConverter.Result();
        r.title = res.title;
        r.account = res.account;
        r.author = res.author;
        r.publishTime = res.publishTime;
        r.sourceUrl = res.sourceUrl;
        r.markdown = md;
        ArticleConverter.recomputeStats(r);
        return r;
    }

    private String extractH1(String md) {
        if (md == null) {
            return "";
        }
        Matcher m = Pattern.compile("^#\\s+(.+)$", Pattern.MULTILINE).matcher(md);
        if (m.find()) {
            String t = m.group(1).trim().replace("#", "").trim();
            if (t.length() > 60) {
                t = t.substring(0, 60);
            }
            return t;
        }
        return "";
    }

    private String renderPaths() {
        if (lastAiPath == null || lastAiPath.isEmpty()) {
            return "已保存到：" + lastOrigPath;
        }
        return "原稿：" + lastOrigPath + "\n改写稿：" + lastAiPath;
    }

    // ------------------------------------------------------------------
    // 分享/打开链接进入
    // ------------------------------------------------------------------

    private void handleIntent(Intent intent) {
        if (intent == null || urlInput == null) {
            return;
        }
        String action = intent.getAction();
        String text = null;
        if (Intent.ACTION_SEND.equals(action)) {
            text = intent.getStringExtra(Intent.EXTRA_TEXT);
        } else if (Intent.ACTION_VIEW.equals(action) && intent.getData() != null) {
            text = intent.getData().toString();
        }
        if (text == null) {
            return;
        }
        Matcher m = Pattern.compile("https?://[^\\s]+").matcher(text);
        if (m.find()) {
            String u = m.group();
            while (u.length() > 0 && ")。，,;）\"'".indexOf(u.charAt(u.length() - 1)) >= 0) {
                u = u.substring(0, u.length() - 1);
            }
            urlInput.setText(u);
            urlInput.setSelection(u.length());
        }
    }
}
