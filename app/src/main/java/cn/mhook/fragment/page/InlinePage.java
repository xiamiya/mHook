package cn.mhook.fragment.page;

import android.content.Intent;
import android.view.View;

/**
 * 内联页：直接渲染在主界面内容区里的功能页（不另起 Activity）。
 */
public interface InlinePage {

    View getView();

    /** 页内发起的 startActivityForResult 结果会转到这里。 */
    void onActivityResult(int requestCode, int resultCode, Intent data);

    /** 页面显示后调用（相当于原来的 onResume）。 */
    default void onShow() {
    }

    /** 页面被替换/销毁时调用（用于停线程、断连接）。 */
    default void onRelease() {
    }

    /**
     * 返回键：页面自己能处理（比如内嵌浏览器的历史返回）就吃掉这次返回。
     *
     * @return true 表示已处理，宿主不要再弹栈
     */
    default boolean onBackPressed() {
        return false;
    }
}
