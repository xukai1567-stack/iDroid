// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import android.app.Activity;
import android.graphics.Insets;
import android.os.Build;
import android.view.DisplayCutout;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

/**
 * 初始化 / 固件下载向导等页面的粘性全屏。
 *
 * <p>行为与 {@link MainActivity} 的沉浸实现保持一致：隐藏状态栏与导航栏，内容延伸到刘海区域；
 * 从边缘滑动只会短暂唤出系统栏，延迟 {@link #REHIDE_DELAY_MS} 后重新隐藏；输入法可见时不抢
 * 系统栏，避免影响填写。与画面页不同，向导是可滚动表单，因此额外把刘海 / 系统栏安全区作为
 * 内边距叠加到内容容器上，避免标题和底部按钮贴进挖孔或手势区域。
 *
 * <p>这只是显示层沉浸：Android 仍保留边缘滑动的临时逃生手势，顶部下滑可短暂打开通知栏；
 * 要彻底禁用系统手势和通知栏需要 Device Owner 的 Lock Task 模式。
 */
final class ImmersiveMode {
    /** 系统栏被意外唤出后，等待多久重新隐藏；不与瞬时滑动 peek 或 IME 对抗。 */
    private static final long REHIDE_DELAY_MS = 2000L;

    static ImmersiveMode attach(Activity activity, View content) {
        ImmersiveMode mode = new ImmersiveMode(activity, content);
        mode.install();
        mode.apply();
        return mode;
    }

    private final Activity activity;
    private final View decor;
    private final View content;
    private final int basePaddingLeft;
    private final int basePaddingTop;
    private final int basePaddingRight;
    private final int basePaddingBottom;
    private final Runnable rehide = this::apply;

    private ImmersiveMode(Activity activity, View content) {
        this.activity = activity;
        this.decor = activity.getWindow().getDecorView();
        this.content = content;
        // 向导在 onCreate 里设置的业务内边距是基准，安全区只做叠加，不覆盖原有间距。
        this.basePaddingLeft = content.getPaddingLeft();
        this.basePaddingTop = content.getPaddingTop();
        this.basePaddingRight = content.getPaddingRight();
        this.basePaddingBottom = content.getPaddingBottom();
    }

    private void install() {
        if (Build.VERSION.SDK_INT >= 30) {
            decor.setOnApplyWindowInsetsListener((v, insets) -> {
                boolean barsVisible = insets.isVisible(WindowInsets.Type.statusBars())
                        || insets.isVisible(WindowInsets.Type.navigationBars());
                if (activity.hasWindowFocus() && !activity.isInMultiWindowMode()
                        && !insets.isVisible(WindowInsets.Type.ime()) && barsVisible) {
                    v.removeCallbacks(rehide);
                    v.postDelayed(rehide, REHIDE_DELAY_MS);
                } else {
                    v.removeCallbacks(rehide);
                }
                return v.onApplyWindowInsets(insets);
            });
        }

        content.setOnApplyWindowInsetsListener((v, insets) -> {
            int left, top, right, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                // 沉浸模式下普通 getInsets(navigationBars()) 会因为导航栏隐藏而返回 0。
                // BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE 瞬时唤出三键栏时内容不会重新布局，
                // 底部按钮就可能被遮住；忽略可见性，始终为导航栏保留稳定空间。
                Insets navigation = insets.getInsetsIgnoringVisibility(
                        WindowInsets.Type.navigationBars());
                Insets cutout = insets.getInsets(WindowInsets.Type.displayCutout());
                left = Math.max(navigation.left, cutout.left);
                top = cutout.top;
                right = Math.max(navigation.right, cutout.right);
                bottom = Math.max(navigation.bottom, cutout.bottom);
            } else {
                // API 29 及以下使用 stable insets：系统栏隐藏时它们仍描述稳定占位。
                // 与 QuickButton 一致，再合并刘海安全区和左右边缘手势热区。
                left = insets.getStableInsetLeft();
                top = insets.getStableInsetTop();
                right = insets.getStableInsetRight();
                bottom = insets.getStableInsetBottom();
                if (Build.VERSION.SDK_INT >= 28) {
                    DisplayCutout cutout = insets.getDisplayCutout();
                    if (cutout != null) {
                        left = Math.max(left, cutout.getSafeInsetLeft());
                        top = Math.max(top, cutout.getSafeInsetTop());
                        right = Math.max(right, cutout.getSafeInsetRight());
                        bottom = Math.max(bottom, cutout.getSafeInsetBottom());
                    }
                }
                if (Build.VERSION.SDK_INT >= 29) {
                    Insets gestures = insets.getSystemGestureInsets();
                    left = Math.max(left, gestures.left);
                    right = Math.max(right, gestures.right);
                }
            }
            v.setPadding(basePaddingLeft + left, basePaddingTop + top,
                    basePaddingRight + right, basePaddingBottom + bottom);
            return insets;
        });
        content.requestApplyInsets();
    }

    /** 隐藏系统栏并允许内容绘制到刘海区；可在 onResume / 窗口重新获得焦点时重复调用。 */
    void apply() {
        if (activity.isFinishing()) return;
        Window window = activity.getWindow();

        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                controller.hide(WindowInsets.Type.systemBars());
            }
        } else {
            window.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        }

        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams attrs = window.getAttributes();
            attrs.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                    ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            window.setAttributes(attrs);
        }
    }

    /** 页面失焦 / 暂停时取消尚未执行的重隐藏，避免在系统对话框之上抢系统栏。 */
    void cancel() {
        decor.removeCallbacks(rehide);
    }
}
