package cn.mhook.fragment.page;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import cn.mhook.cloud.ForumApi;
import cn.mhook.mhook.R;
import cn.mhook.widget.GlassToast;

/**
 * 分享论坛：内嵌浏览器形态。
 *
 * <p>为什么是 WebView：论坛是 React 站点，网页版的排版、编辑器、图片都比原生页成熟，
 * 而且论坛改版时 App 不用跟着改。之前的全原生实现已废弃。
 *
 * <p>自动登录：App 手里有 XM 的 {@code sid}，先走一遍全原生 OIDC
 * （{@link ForumApi#forumLogin}）拿到论坛 {@code bbsgo_token}，写进
 * {@link CookieManager} 后再 loadUrl —— 打开即是已登录状态。
 * token 失效时回落到站点自己的登录页，用户手动登录也能用。
 *
 * <p>UA 用普通手机 Chrome（不带 {@code wv} 标记），站点按移动端渲染。
 */
public class ForumPage implements InlinePage {

    private static final String HOME = ForumApi.BASE + "/";

    /** 论坛站点主机名：站内链接留在 WebView，外链交系统浏览器。 */
    private static final String FORUM_HOST = Uri.parse(ForumApi.BASE).getHost();

    /** 手机 UA：带 wv 会被某些站点判定为内嵌浏览器而限制功能，这里去掉。 */
    private static final String UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/120.0.0.0 Mobile Safari/537.36";

    private static final int REQ_FILE = 0x5A01;

    private final Activity host;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private ViewGroup root;
    private FrameLayout container;
    private WebView web;
    private ProgressBar progress;

    private boolean prepared;
    private boolean destroyed;
    private ValueCallback<Uri[]> fileCallback;

    public static ForumPage create(Activity host, ViewGroup parent) {
        return new ForumPage(host, parent);
    }

    private ForumPage(Activity host, ViewGroup parent) {
        this.host = host;
        this.root = (ViewGroup) View.inflate(host, R.layout.page_forum_web, null);
        this.root.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        bindChrome();
    }

    @Override
    public View getView() {
        return root;
    }

    @Override
    public void onShow() {
        if (!prepared) {
            prepared = true;
            prepareLogin();
        }
    }

    @Override
    public boolean onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
            return true;
        }
        return false;
    }

    @Override
    public void onRelease() {
        destroyed = true;
        try {
            if (web != null) {
                web.stopLoading();
                ViewParent p = web.getParent();
                if (p instanceof ViewGroup) {
                    ((ViewGroup) p).removeView(web);
                }
                web.destroy();
                web = null;
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE && fileCallback != null) {
            Uri[] result = null;
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                result = new Uri[]{data.getData()};
            }
            fileCallback.onReceiveValue(result);
            fileCallback = null;
        }
    }

    // ------------------------------------------------------------------ 登录

    /**
     * 拿到论坛 token 并写进 Cookie，然后才 loadUrl。
     * 失败也照常打开：站点会显示自己的登录页，比白屏好。
     */
    private void prepareLogin() {
        showLoading(true);
        new Thread(new Runnable() {
            @Override
            public void run() {
                String token = "";
                try {
                    token = ForumApi.token(host);
                    boolean alive = token != null && !token.isEmpty()
                            && ForumApi.currentUser(host) != null;
                    if (!alive) {
                        ForumApi.forumLogin(host);      // sid → OIDC → bbsgo_token
                        token = ForumApi.token(host);
                    }
                } catch (Throwable ignored) {
                }
                final String t = token == null ? "" : token;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed) {
                            return;
                        }
                        applyCookie(t);
                        load();
                    }
                });
            }
        }).start();
    }

    /** 论坛从 Cookie 读 token，key 是 bbsgo_token。 */
    private void applyCookie(String token) {
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            if (token != null && !token.isEmpty()) {
                cm.setCookie(ForumApi.BASE, "bbsgo_token=" + token + "; path=/");
                cm.setCookie(ForumApi.BASE,
                        "bbsgo_token=" + token + "; path=/; domain=" + FORUM_HOST);
                cm.flush();
            }
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ WebView

    private void load() {
        if (web != null) {
            web.loadUrl(HOME);
            return;
        }
        WebView v = new WebView(host);
        v.setBackgroundColor(host.getResources().getColor(R.color.md_bg));

        WebSettings s = v.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setTextZoom(100);
        s.setUserAgentString(UA);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setMediaPlaybackRequiresUserGesture(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        try {
            CookieManager.getInstance().setAcceptThirdPartyCookies(v, true);
        } catch (Throwable ignored) {
        }

        v.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                showLoading(true);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                showLoading(false);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (u == null || u.getScheme() == null) {
                    return false;
                }
                String scheme = u.getScheme();
                if (scheme.startsWith("http")) {
                    String h = u.getHost();
                    if (h != null && FORUM_HOST != null
                            && (h.equals(FORUM_HOST) || h.endsWith("." + FORUM_HOST))) {
                        return false;          // 站内链接留在 WebView
                    }
                    openExternal(u);
                    return true;
                }
                openExternal(u);
                return true;
            }
        });

        v.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (progress != null) {
                    progress.setProgress(newProgress);
                    progress.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
                }
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (fileCallback != null) {
                    fileCallback.onReceiveValue(null);
                }
                fileCallback = callback;
                try {
                    Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    host.startActivityForResult(Intent.createChooser(i, "选择文件"), REQ_FILE);
                    return true;
                } catch (Throwable t) {
                    fileCallback = null;
                    return false;
                }
            }
        });

        v.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimeType, long contentLength) {
                openExternal(Uri.parse(url));
            }
        });

        web = v;
        if (container != null) {
            container.addView(v, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        v.loadUrl(HOME);
    }

    private void openExternal(Uri uri) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, uri);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            host.startActivity(i);
        } catch (ActivityNotFoundException e) {
            GlassToast.warning(host, "没有可打开该链接的应用");
        } catch (Throwable ignored) {
        }
    }

    private void showLoading(boolean on) {
        if (progress == null) {
            return;
        }
        progress.setVisibility(on ? View.VISIBLE : View.GONE);
        if (!on) {
            progress.setProgress(0);
        }
    }

    private void bindChrome() {
        container = root.findViewById(R.id.forum_web_container);
        progress = root.findViewById(R.id.forum_web_progress);
    }
}
