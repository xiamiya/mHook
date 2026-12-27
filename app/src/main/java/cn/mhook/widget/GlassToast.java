package cn.mhook.widget;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 统一提示 Toast：白底圆角卡片 + 类型色描边，与 App 的蓝白风格一致。
 */
public final class GlassToast {

    private static final int TEXT_COLOR = 0xFF20242A;
    private static final int BG_COLOR = 0xFFFFFFFF;
    private static final int BORDER_COLOR = 0xFFE4E8ED;

    private GlassToast() {
    }

    public static void info(Context ctx, String msg) {
        show(ctx, msg, 0xFF4C7591);
    }

    public static void success(Context ctx, String msg) {
        show(ctx, msg, 0xFF2F9E5E);
    }

    public static void warning(Context ctx, String msg) {
        show(ctx, msg, 0xFFC77A16);
    }

    public static void error(Context ctx, String msg) {
        show(ctx, msg, 0xFFC0392B);
    }

    private static void show(Context ctx, String msg, int accent) {
        Context c = ctx == null ? null : ctx.getApplicationContext();
        if (c == null) {
            return;
        }
        int dp = (int) (c.getResources().getDisplayMetrics().density);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(BG_COLOR);
        bg.setCornerRadius(dp * 10f);
        bg.setStroke(dp, BORDER_COLOR);

        TextView tv = new TextView(c);
        tv.setText(msg);
        tv.setTextColor(TEXT_COLOR);
        tv.setTextSize(14);
        tv.setPadding(dp * 16, dp * 11, dp * 16, dp * 11);
        tv.setShadowLayer(0, 0, 0, Color.TRANSPARENT);
        tv.setBackground(bg);

        Toast toast = new Toast(c);
        toast.setView(tv);
        toast.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, 0, dp * 90);
        toast.setDuration(Toast.LENGTH_SHORT);
        toast.show();
    }
}
