package com.cutbypham.tinymanga

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

data class SheetAction(
    val label: String,
    val destructive: Boolean = false,
    val onClick: () -> Unit
)

object UiSheet {

    fun createBottomSheet(activity: Activity, contentView: View): Dialog {
        val d = activity.resources.displayMetrics.density
        val wrapper = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_bottom_sheet)
        }

        val handle = View(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 2f * d
                setColor(0xFF27272A.toInt())
            }
            layoutParams = LinearLayout.LayoutParams((36 * d).toInt(), (4 * d).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = (8 * d).toInt()
                bottomMargin = (4 * d).toInt()
            }
        }
        wrapper.addView(handle)
        wrapper.addView(
            contentView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val dialog = Dialog(activity, R.style.Theme_TinyManga_OledModal)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(wrapper)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            decorView.setPadding(0, 0, 0, 0)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            @Suppress("DEPRECATION")
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            setDimAmount(0.65f)
        }
        WindowInsetsHelper.applyDialogImeInsets(dialog.window, wrapper)
        return dialog
    }

    fun showActionSheet(activity: Activity, title: String, actions: List<SheetAction>): Dialog {
        val d = activity.resources.displayMetrics.density
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        container.addView(TextView(activity).apply {
            text = title.uppercase()
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.12f
            setTextColor(0xFF71717A.toInt())
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding((16 * d).toInt(), (6 * d).toInt(), (16 * d).toInt(), (10 * d).toInt())
        })

        container.addView(View(activity).apply {
            setBackgroundColor(0xFF1C1C1F.toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (1 * d).toInt().coerceAtLeast(1)
            )
        })

        val selectableTv = TypedValue()
        activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, selectableTv, true)
        val selectableRes = selectableTv.resourceId

        lateinit var dialog: Dialog
        actions.forEachIndexed { idx, action ->
            if (idx > 0) {
                container.addView(View(activity).apply {
                    setBackgroundColor(0xFF141418.toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (1 * d).toInt().coerceAtLeast(1)
                    )
                })
            }
            val row = TextView(activity).apply {
                text = action.label
                textSize = 13f
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER_VERTICAL
                setTextColor(if (action.destructive) 0xFFF87171.toInt() else 0xFFFAFAFA.toInt())
                setBackgroundResource(selectableRes)
                setPadding((16 * d).toInt(), 0, (16 * d).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (48 * d).toInt()
                )
                setOnClickListener {
                    dialog.dismiss()
                    action.onClick()
                }
            }
            container.addView(row)
        }

        val cancelBtn = Button(activity).apply {
            text = "CANCEL"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFA1A1AA.toInt())
            setBackgroundResource(R.drawable.bg_btn)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (44 * d).toInt()
            ).apply {
                leftMargin = (12 * d).toInt()
                rightMargin = (12 * d).toInt()
                topMargin = (8 * d).toInt()
                bottomMargin = (12 * d).toInt()
            }
            setOnClickListener { dialog.dismiss() }
        }
        container.addView(cancelBtn)

        dialog = createBottomSheet(activity, container)
        dialog.show()
        return dialog
    }

    class MaxHeightScrollView(
        context: Context,
        private val maxHeightPx: Int
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val capped = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, capped)
        }
    }
}
