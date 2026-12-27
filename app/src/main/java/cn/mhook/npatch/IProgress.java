package cn.mhook.npatch;

/**
 * 付费引擎的进度回调（定义在 app 侧，引擎 dex 通过父类加载器使用它）。
 * 引擎本身放在加密 dex 里，签名里不能出现引擎自己的嵌套类型，否则 app 无法实现回调。
 */
public interface IProgress {
    void log(String s);
}
