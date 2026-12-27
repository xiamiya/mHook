package cn.mhook.widget;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ImageSpan;

import cn.mhook.mhook.R;

/**
 * 用户名 + VIP 徽章。
 *
 * <p>不用 {@code setCompoundDrawables*}：compound drawable 是按行高**垂直居中**画的，
 * 徽章上边缘会和文字上边缘看起来齐平（"上口平"），很丑。
 * 这里用 {@link ImageSpan#ALIGN_BASELINE}，让徽章**底边贴文字基线**（"下口平"）。
 */
public final class VipBadge {

    private VipBadge() {
    }

    public static CharSequence name(Context ctx, String name, boolean vip) {
        String text = name == null ? "" : name;
        if (!vip) {
            return text;
        }
        try {
            SpannableStringBuilder sb = new SpannableStringBuilder(text).append(" ");
            Drawable d = ctx.getResources().getDrawable(R.drawable.vip_badge, ctx.getTheme());
            if (d == null) {
                return text;
            }
            // 横幅式徽章：按原始宽高比缩放，避免被压扁
            // 与用户名文字同高（16sp ≈ 16dp）
            int h = (int) (16 * ctx.getResources().getDisplayMetrics().density);
            int iw = d.getIntrinsicWidth();
            int ih = d.getIntrinsicHeight();
            int w = (ih > 0 && iw > 0) ? (int) ((long) h * iw / ih) : h;
            d.setBounds(0, 0, w, h);
            sb.setSpan(new ImageSpan(d, ImageSpan.ALIGN_BASELINE),
                    sb.length() - 1, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            return sb;
        } catch (Throwable t) {
            return text;
        }
    }
}
