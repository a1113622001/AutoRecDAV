package com.autorecdav.util

import android.app.Activity
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.view.WindowManager

/**
 * 隐私屏控制：
 * - 默认开启：在多任务切换界面隐藏/模糊页面内容，防止敏感录音标题与 AI 纪要明文泄露。
 * - Android 13+ (API 33+)：使用 setRecentsScreenshotEnabled(false) 彻底阻止多任务截图快照（不影响应用内主动截屏）；
 * - Android 8–12 (API 26–32)：使用 WindowManager.LayoutParams.FLAG_SECURE 隐藏多任务缩略图；
 * - Android 12+ (API 31+)：在 onPause() 额外施加硬件 RenderEffect 高斯模糊，确保上滑手势动画中即时模糊化。
 */
object PrivacyScreenHelper {

    private const val BLUR_RADIUS = 32f

    internal fun shouldUseRecentsApi(sdkInt: Int): Boolean = sdkInt >= Build.VERSION_CODES.TIRAMISU

    internal fun shouldUseFlagSecure(sdkInt: Int): Boolean = sdkInt < Build.VERSION_CODES.TIRAMISU

    internal fun shouldApplyBlur(sdkInt: Int, enabled: Boolean): Boolean =
        enabled && sdkInt >= Build.VERSION_CODES.S

    fun apply(activity: Activity, enabled: Boolean) {
        if (shouldUseRecentsApi(Build.VERSION.SDK_INT)) {
            runCatching { activity.setRecentsScreenshotEnabled(!enabled) }
        }
        if (shouldUseFlagSecure(Build.VERSION.SDK_INT)) {
            if (enabled) {
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
        if (!enabled) {
            clearBlur(activity)
        }
    }

    fun applyBlurOnPause(activity: Activity, enabled: Boolean) {
        apply(activity, enabled)
        if (!shouldApplyBlur(Build.VERSION.SDK_INT, enabled)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val content = activity.window?.decorView?.findViewById<View>(android.R.id.content) ?: return
            content.setRenderEffect(
                RenderEffect.createBlurEffect(BLUR_RADIUS, BLUR_RADIUS, Shader.TileMode.CLAMP)
            )
        }
    }

    fun clearBlur(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val content = activity.window?.decorView?.findViewById<View>(android.R.id.content) ?: return
            content.setRenderEffect(null)
        }
    }
}
