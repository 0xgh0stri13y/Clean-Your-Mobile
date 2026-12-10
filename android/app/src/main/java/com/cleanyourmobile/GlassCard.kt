package com.cleanyourmobile

import android.animation.ValueAnimator
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import com.google.android.material.card.MaterialCardView
import eightbitlab.com.blurview.BlurTarget
import eightbitlab.com.blurview.BlurView

/** Samples the underlying scene while keeping the card's text and icons sharp. */
class GlassCard @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : MaterialCardView(context, attrs) {
    private var blur: BlurView? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (blur != null) return
        val targetId = if (id == R.id.actionBar) R.id.listBackdrop else R.id.glassBackdrop
        val target = rootView.findViewById<BlurTarget>(targetId) ?: return
        val pane = BlurView(context)
        pane.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        pane.isClickable = false
        pane.background = context.getDrawable(R.drawable.bg_glass)
        pane.clipToOutline = true
        addView(pane, 0, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        pane.setupWith(target).setBlurRadius(22f)
        blur = pane
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (ValueAnimator.areAnimatorsEnabled()) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> animate().scaleX(.985f).scaleY(.985f)
                    .setDuration(120).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animate()
                    .scaleX(1f).scaleY(1f).setDuration(280)
                    .setInterpolator(PathInterpolator(.2f, .8f, .2f, 1f)).start()
            }
        }
        return super.dispatchTouchEvent(event)
    }
}
