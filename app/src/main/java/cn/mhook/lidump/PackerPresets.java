package cn.mhook.lidump;

/** 加固壳入口类预设表（用于主动调用前预热） */
public final class PackerPresets {

    public static final String[] PRESET_KEYS = { "ijiami", "360", "bangcle", "tencent", "nadu" };

    public static String[] entryClasses(String preset) {
        switch (preset == null ? "" : preset) {
            case "ijiami":
                return new String[] {
                        "com.shell.SuperApplication", "com.shell.NativeApplication",
                        "s.h.e.l.l.S", "com.ijiami.core.Stub", "com.security.core.ApplicationWrap"
                };
            case "360":
                return new String[] {
                        "com.stub.StubApp", "com.qihoo.util.StubApp",
                        "com.qihoo.util.StubApplication", "com.qihoo360.crypt.entry"
                };
            case "bangcle":
                return new String[] {
                        "com.secneo.apkwrapper.ApplicationWrapper", "com.secneo.apkwrapper.AW"
                };
            case "tencent":
                return new String[] {
                        "com.tencent.StubShell.TxAppEntry", "com.tencent.bugly.crashreport.CrashReport"
                };
            case "nadu":
                return new String[] { "com.nagain.NGApplication", "com.nagain.StubApp" };
            case "auto":
                return allEntryClasses();
            default:
                return new String[] { "com.stub.StubApp" };
        }
    }

    public static String[] allEntryClasses() {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        for (String k : PRESET_KEYS) {
            for (String s : entryClasses(k)) if (!out.contains(s)) out.add(s);
        }
        return out.toArray(new String[0]);
    }

    public static boolean skipClass(String name) {
        if (name == null) return true;
        if (name.startsWith("android.") || name.startsWith("java.") || name.startsWith("javax.")
                || name.startsWith("dalvik.") || name.startsWith("libcore.") || name.startsWith("sun.")
                || name.startsWith("kotlin.") || name.startsWith("androidx.")) return true;
        if (name.startsWith("com.android.") || name.startsWith("org.chromium.")) return true;
        if (name.startsWith("cn.mhook.lidump.")) return true;
        return false;
    }

    private PackerPresets() {}
}
