package cn.mhook.npatch;

/** 过签方式常量（免费/付费流程共用；原来在 DeShellRepack 里）。 */
public final class BypassModes {

    public static final int BYPASS_STATIC_BASIC = 0;
    public static final int BYPASS_STATIC_ADV = 1;
    public static final int BYPASS_NPATCH = 2;
    public static final int BYPASS_IO = 3;
    public static final int BYPASS_DPATCH = 4;
    public static final int BYPASS_SRPATCH = 5;
    /** Fux 方案 A（通用过签）：内嵌原包 + Binder/Parcel/Java 三层签名伪造；不动壳、不走脱壳引擎。 */
    public static final int BYPASS_FUX = 6;
    /** Fux 方案 B（叠加脱壳 dex）：原包原样保留，把脱出的真实 dex 按顺序追加为 classesN.dex 后再过签。 */
    public static final int BYPASS_FUX_STACK = 7;
    /** Fux 方案 C（完整脱修）：先去壳重打包，再对无壳包过签（证书仍取原包）；失败回退 A。 */
    public static final int BYPASS_FUX_DESHELL = 8;
    /** 兼容旧调用：= IO 重定向 */
    public static final int BYPASS_NATIVE = 3;

    private BypassModes() {
    }
}
