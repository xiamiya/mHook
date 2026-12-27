package dev.mhook.sigbypass;

import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * Agent Application injected into target APKs (replaces the manifest
 * android:name). Responsibilities, in attachBaseContext() first line order:
 *
 *  1. Load libmhook.so (native signature-check bypass: Dobby inline hooks that
 *     redirect open/stat of the process's own base.apk to a pristine copy of
 *     the ORIGINAL APK).
 *  2. Copy assets/origin.apk -> cacheDir/origin.apk, then call Mhook.init().
 *  3. Reflectively instantiate the original Application (meta-data
 *     mhook_origin_app) and attach it so the app boots normally.
 *
 * Fully self-contained: uses only android.* / java.* standard APIs so it can be
 * compiled to a standalone dex and injected into any APK.
 */
public class AgentApp extends Application {

    private static final String TAG = "mhook_agent";
    private static final String ASSET_ORIGIN = "origin.apk";
    private static final String ASSET_ORIGIN_APP = "mhook_origin_app.txt";

    private Application originalApp;

    static {
        try {
            System.loadLibrary("nesec");
            Log.i(TAG, "libnesec loaded");
        } catch (Throwable t) {
            Log.e(TAG, "loadLibrary(nesec) failed", t);
        }
        try {
            System.loadLibrary("mhook");
            Log.i(TAG, "libmhook loaded");
        } catch (Throwable t) {
            Log.e(TAG, "loadLibrary(mhook) failed", t);
        }
    }

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        try {
            File origin = copyOriginApk(base);
            if (origin != null) {
                Mhook.init(origin.getAbsolutePath());
                Log.i(TAG, "mhook native init done: " + origin.getAbsolutePath());
            } else {
                Log.w(TAG, "no assets/origin.apk found; native bypass inactive");
            }
        } catch (Throwable t) {
            Log.e(TAG, "native init failed", t);
        }

        attachOriginal(base);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if (originalApp != null) {
            try {
                originalApp.onCreate();
            } catch (Throwable t) {
                Log.e(TAG, "original onCreate failed", t);
            }
        }
    }

    /** Copy assets/origin.apk to cache. Returns the cache file, or null. */
    private File copyOriginApk(Context ctx) {
        try {
            File dir = ctx.getCacheDir();
            if (dir == null) return null;
            File out = new File(dir, "origin.apk");
            try (InputStream in = ctx.getAssets().open(ASSET_ORIGIN);
                 FileOutputStream fos = new FileOutputStream(out)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) fos.write(buf, 0, n);
            }
            return out;
        } catch (Throwable t) {
            Log.e(TAG, "copy origin.apk failed", t);
            return null;
        }
    }

    /** Look up the original application class name from assets/mhook_origin_app.txt */
    private String findOriginalAppName(Context ctx) {
        try {
            InputStream in = ctx.getAssets().open("mhook_origin_app.txt");
            try {
                byte[] buf = new byte[4096];
                int n = in.read(buf);
                if (n > 0) {
                    String s = new String(buf, 0, n, "UTF-8").trim();
                    if (s.length() > 0) return s;
                }
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            Log.e(TAG, "read mhook_origin_app.txt failed", t);
        }
        return null;
    }

    private void attachOriginal(Context base) {
        String name = findOriginalAppName(base);
        if (name == null || name.equals(getClass().getName())) {
            Log.w(TAG, "no original application to attach");
            return;
        }
        try {
            Class<?> cls = Class.forName(name);
            java.lang.Object inst = cls.getDeclaredConstructor().newInstance();
            if (!(inst instanceof Application)) {
                Log.e(TAG, "original app is not an Application: " + name);
                return;
            }
            originalApp = (Application) inst;
            attachViaApplication(originalApp, base);
            Log.i(TAG, "original Application attached: " + name);
        } catch (Throwable t) {
            Log.e(TAG, "attach original Application failed: " + name, t);
        }
    }

    /**
     * Attach the reflectively-created Application the same way
     * Instrumentation.newApplication() does. Prefer Application.attach()
     * (sets both attachBaseContext AND mLoadedApk); if the hidden-API gate
     * blocks it, fall back to ContextWrapper.attachBaseContext() (public API,
     * only sets the base context).
     */
    private static void attachViaApplication(Application app, Context base) throws Throwable {
        Throwable firstErr = null;
        try {
            java.lang.reflect.Method attach =
                    Application.class.getDeclaredMethod("attach", Context.class);
            attach.setAccessible(true);
            attach.invoke(app, base);
            Log.i(TAG, "attached via Application.attach()");
            return;
        } catch (Throwable t) {
            firstErr = t;
        }
        try {
            java.lang.reflect.Method attachBaseContext =
                    ContextWrapper.class.getDeclaredMethod("attachBaseContext", Context.class);
            attachBaseContext.setAccessible(true);
            attachBaseContext.invoke(app, base);
            Log.i(TAG, "attached via ContextWrapper.attachBaseContext() fallback");
        } catch (Throwable t) {
            Log.e(TAG, "attachBaseContext fallback failed", t);
            throw firstErr;
        }
    }
}
