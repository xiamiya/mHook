package cn.mhook.lidump;

/** 内存三件套 JNI 封装 */
public final class MemUtil {
    static { NativeDumper.touch(); }

    public static final int PROT_NONE  = 0;
    public static final int PROT_READ  = 1;
    public static final int PROT_WRITE = 2;
    public static final int PROT_EXEC  = 4;

    public static native boolean isValid(long addr);
    public static native boolean protect(long addr, long len, int prot);
    public static native int dumpToFile(String path, long addr, long len, boolean append);

    private MemUtil() {}
}
