package com.ys.kit;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;

/**
 * ys 小工具统一外观：颜色 token、dp、圆角。
 * 没有 AndroidX，全靠框架自带的东西，每个 App 各编一份（几十 KB，无所谓）。
 *
 * 改颜色只改这里，所有接进来的 App 一起变。
 */
public final class Ui {
    /** 底色 R31 G31 B37 */
    public static final int BG = 0xFF1F1F25;
    /** 卡片 */
    public static final int CARD = 0xFF27272F;
    /** 卡片里再浅一层：按钮、输入框 */
    public static final int CARD2 = 0xFF2F2F39;
    /** 主文字 */
    public static final int TEXT = 0xFFECEAF3;
    /** 次要文字 R145 G143 B154 */
    public static final int DIM = 0xFF918F9A;
    /** 强调色 */
    public static final int ACCENT = 0xFF9CAAFF;
    /** 正常 / 成功 */
    public static final int OK = 0xFF7ED6A6;
    /** 出问题 / 停着 */
    public static final int BAD = 0xFFE08C82;

    /** 图标底色（自适应图标四周那圈） */
    public static final int ICON_BG = 0xFF16161C;

    private Ui() {
    }

    public static int dp(Context c, float v) {
        return (int) (c.getResources().getDisplayMetrics().density * v);
    }

    public static GradientDrawable round(Context c, int fill, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(c, radiusDp));
        return d;
    }
}
