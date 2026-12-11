package com.callingapp.ui

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.StateListAnimator
import android.animation.TimeInterpolator
import android.view.View
import android.view.ViewGroup
import android.view.animation.AlphaAnimation
import android.view.animation.AnimationSet
import android.view.animation.LayoutAnimationController
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.view.animation.TranslateAnimation
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

/**
 * GSAP-flavoured motion: the same easing curves (power / expo / back / elastic), `from()` tweens,
 * staggered entrances and springy press feedback, built on Android's own animators.
 */
object Ease {
    val power2Out: TimeInterpolator = PathInterpolator(0.215f, 0.61f, 0.355f, 1f)
    val power3Out: TimeInterpolator = PathInterpolator(0.165f, 0.84f, 0.44f, 1f)
    val power2InOut: TimeInterpolator = PathInterpolator(0.645f, 0.045f, 0.355f, 1f)
    val expoOut: TimeInterpolator = PathInterpolator(0.16f, 1f, 0.3f, 1f)
    /** GSAP back.out(1.7): Android's overshoot curve is the same formula. */
    val backOut: TimeInterpolator = OvershootInterpolator(1.7f)
    /** GSAP elastic.out(1, 0.5) */
    val elasticOut = TimeInterpolator { t ->
        if (t == 0f || t == 1f) t else (2.0.pow(-10.0 * t) * sin((t * 10 - 0.75) * (2 * PI / 3)) + 1).toFloat()
    }
    /** Sine in-out, for yoyo loops. */
    val sineInOut: TimeInterpolator = PathInterpolator(0.37f, 0f, 0.63f, 1f)
}

/** gsap.from(): start at the given offsets and tween to where the view is now. */
fun View.from(
    y: Float = 0f, x: Float = 0f, scale: Float = 1f, alpha: Float = 0f,
    duration: Long = 700, delay: Long = 0, ease: TimeInterpolator = Ease.expoOut,
) {
    val d = resources.displayMetrics.density
    animate().cancel()
    translationY = y * d; translationX = x * d; scaleX = scale; scaleY = scale; this.alpha = alpha
    animate().translationY(0f).translationX(0f).scaleX(1f).scaleY(1f).alpha(1f)
        .setDuration(duration).setStartDelay(delay).setInterpolator(ease).withLayer().start()
}

/** gsap.from(targets, { stagger }) */
fun stagger(views: List<View>, each: Long = 55, y: Float = 22f, scale: Float = 1f, delay: Long = 0,
            duration: Long = 750, ease: TimeInterpolator = Ease.expoOut) {
    views.forEachIndexed { i, v -> v.from(y = y, scale = scale, delay = delay + i * each, duration = duration, ease = ease) }
}

fun ViewGroup.staggerChildren(each: Long = 55, y: Float = 22f, delay: Long = 0) =
    stagger((0 until childCount).map { getChildAt(it) }.filter { it.visibility == View.VISIBLE }, each, y, delay = delay)

/** List rows rise in one after another the next time the list lays out (call scheduleLayoutAnimation()). */
fun ViewGroup.staggerLayout(dy: Float = 28f) {
    val d = resources.displayMetrics.density
    val a = AnimationSet(true).apply {
        addAnimation(TranslateAnimation(0f, 0f, dy * d, 0f))
        addAnimation(AlphaAnimation(0f, 1f))
        duration = 650
        interpolator = android.view.animation.Interpolator { Ease.expoOut.getInterpolation(it) }
    }
    layoutAnimation = LayoutAnimationController(a, 0.09f)
}

/** Pop in like gsap's back.out (FABs, badges, the call tile). */
fun View.popIn(delay: Long = 0) = from(scale = 0.4f, alpha = 0f, duration = 650, delay = delay, ease = Ease.backOut)

/** Springy press: shrinks while held (power2), bounces back with back.out on release. */
fun View.pressScale(to: Float = 0.94f) {
    val down = AnimatorSet().apply {
        playTogether(ObjectAnimator.ofFloat(this@pressScale, View.SCALE_X, to), ObjectAnimator.ofFloat(this@pressScale, View.SCALE_Y, to))
        duration = 140; interpolator = Ease.power2Out
    }
    val up = AnimatorSet().apply {
        playTogether(ObjectAnimator.ofFloat(this@pressScale, View.SCALE_X, 1f), ObjectAnimator.ofFloat(this@pressScale, View.SCALE_Y, 1f))
        duration = 420; interpolator = Ease.backOut
    }
    stateListAnimator = StateListAnimator().apply {
        addState(intArrayOf(android.R.attr.state_pressed), down)
        addState(intArrayOf(), up)
    }
}

/** A slow breathing loop (yoyo: true, repeat: -1). */
fun View.breathe(scale: Float = 1.06f, period: Long = 1600) {
    val sx = ObjectAnimator.ofFloat(this, View.SCALE_X, 1f, scale)
    val sy = ObjectAnimator.ofFloat(this, View.SCALE_Y, 1f, scale)
    for (a in listOf(sx, sy)) {
        a.repeatCount = ObjectAnimator.INFINITE; a.repeatMode = ObjectAnimator.REVERSE
        a.duration = period / 2; a.interpolator = Ease.sineInOut
    }
    AnimatorSet().apply { playTogether(sx, sy) }.start()
}
