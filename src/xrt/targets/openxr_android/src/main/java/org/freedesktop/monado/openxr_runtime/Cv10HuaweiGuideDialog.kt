// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime

import android.app.Activity
import android.content.DialogInterface
import android.content.Intent
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.freedesktop.monado.auxiliary.Cv10HuaweiGuide
import org.freedesktop.monado.openxr_runtime.R.string as S

/**
 * PULSAR-style "华为机型使用指南" (Huawei phone setup guide).
 *
 * Huawei phones automatically mirror the system desktop to VR Glass on plug-in, so Phone Cast
 * must be started before the glasses are connected. This dialog explains and offers a direct
 * shortcut to start Phone Cast.
 */
object Cv10HuaweiGuideDialog {
    fun show(
        activity: Activity,
        allowDontShowAgain: Boolean,
        onStartCast: () -> Unit,
    ): AlertDialog {
        val dp = { n: Int -> (activity.resources.displayMetrics.density * n + .5f).toInt() }
        val scroll = ScrollView(activity)
        val content =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(14), dp(18), dp(8))
            }

        val label = Cv10HuaweiGuide.deviceLabel()
        val intro =
            (if (label.isEmpty()) activity.getString(S.cv10_huawei_guide_device_generic)
             else activity.getString(S.cv10_huawei_guide_device, label)) +
                "\n" + activity.getString(S.cv10_huawei_guide_intro)
        content.addView(
            TextView(activity).apply {
                text = intro
                setTextColor(Color.rgb(215, 228, 242))
                textSize = 13f
                setLineSpacing(dp(3).toFloat(), 1f)
            },
        )

        val guideImg =
            ImageView(activity).apply {
                setImageResource(R.drawable.cv10_huawei_connect_guide)
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = activity.getString(S.cv10_huawei_guide_title)
            }
        content.addView(
            guideImg,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(0, dp(12), 0, dp(4)) },
        )

        val steps =
            arrayOf(
                S.cv10_huawei_guide_step1_title to S.cv10_huawei_guide_step1_body,
                S.cv10_huawei_guide_step2_title to S.cv10_huawei_guide_step2_body,
                S.cv10_huawei_guide_step3_title to S.cv10_huawei_guide_step3_body,
                S.cv10_huawei_guide_step4_title to S.cv10_huawei_guide_step4_body,
            )
        val stepsCard =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.rgb(34, 48, 61))
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
        steps.forEachIndexed { index, (title, body) ->
            stepsCard.addView(
                TextView(activity).apply {
                    text = activity.getString(title)
                    setTextColor(Color.rgb(130, 220, 196))
                    textSize = 12f
                    setTypeface(typeface, 1)
                    if (index > 0) setPadding(0, dp(6), 0, 0)
                },
            )
            stepsCard.addView(
                TextView(activity).apply {
                    text = activity.getString(body)
                    setTextColor(Color.rgb(215, 228, 242))
                    textSize = 12f
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(0, dp(2), 0, 0)
                },
            )
        }
        content.addView(
            stepsCard,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(0, dp(8), 0, 0) },
        )

        var dontShow: CheckBox? = null
        if (allowDontShowAgain) {
            dontShow =
                CheckBox(activity).apply {
                    text = activity.getString(S.cv10_huawei_guide_dont_show)
                    setTextColor(Color.rgb(190, 208, 225))
                    textSize = 12f
                    gravity = Gravity.CENTER_VERTICAL
                }
            content.addView(
                dontShow,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(0, dp(10), 0, 0) },
            )
        }
        scroll.addView(content)

        fun rememberDismissal() {
            if (dontShow?.isChecked == true) {
                Cv10HuaweiGuide.setGuideDismissed(activity, true)
            }
        }

        val dialog =
            MaterialAlertDialogBuilder(activity)
                .setTitle(S.cv10_huawei_guide_title)
                .setView(scroll)
                .setPositiveButton(S.cv10_huawei_guide_start_cast) { _, _ ->
                    rememberDismissal()
                    onStartCast()
                }
                .setNegativeButton(S.cv10_huawei_guide_got_it) { _, _ -> rememberDismissal() }
                .create()
        dialog.show()
        // Ensure the action buttons are visible even with the long scrollable guide content.
        runCatching {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).isAllCaps = false
            dialog.getButton(DialogInterface.BUTTON_NEGATIVE).isAllCaps = false
        }
        return dialog
    }

    /** Open Phone Cast with the auto-start extra so the guide's shortcut starts capture right away. */
    fun startPhoneCast(activity: Activity) {
        val intent = Intent(activity, Cv10PhoneCastActivity::class.java)
        intent.putExtra(Cv10PhoneCastActivity.EXTRA_AUTO_START, true)
        activity.startActivity(intent)
    }
}
