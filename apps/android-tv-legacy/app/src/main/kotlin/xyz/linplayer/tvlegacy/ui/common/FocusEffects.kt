package xyz.linplayer.tvlegacy.ui.common

import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.UiPrefs

object FocusEffects {
    private val interpolator = DecelerateInterpolator()

    fun bind(view: View, scale: Float = 1.0f, onFocused: ((Boolean) -> Unit)? = null) {
        view.isFocusable = true
        view.isFocusableInTouchMode = false
        view.setOnFocusChangeListener { v, hasFocus ->
            if (scale != 1.0f) {
                val target = if (hasFocus) scale else 1.0f
                val duration = if (UiPrefs.disableAnimations.value) 0L else 100L
                v.animate().cancel()
                if (duration == 0L) {
                    v.scaleX = target
                    v.scaleY = target
                } else {
                    v.animate()
                        .scaleX(target)
                        .scaleY(target)
                        .setDuration(duration)
                        .setInterpolator(interpolator)
                        .start()
                }
            }
            onFocused?.invoke(hasFocus)
        }
    }

    fun fadeIn(view: View) {
        view.animate().cancel()
        if (UiPrefs.disableAnimations.value) {
            view.alpha = 1f
            view.visibility = View.VISIBLE
            return
        }
        view.alpha = 0f
        view.visibility = View.VISIBLE
        view.animate().alpha(1f).setDuration(120L).start()
    }

    fun fadeOut(view: View, gone: Boolean = true) {
        view.animate().cancel()
        if (UiPrefs.disableAnimations.value) {
            view.visibility = if (gone) View.GONE else View.INVISIBLE
            view.alpha = 1f
            return
        }
        view.animate()
            .alpha(0f)
            .setDuration(120L)
            .withEndAction {
                view.visibility = if (gone) View.GONE else View.INVISIBLE
                view.alpha = 1f
            }
            .start()
    }
}

fun ImageView.loadPoster(url: String?, widthPx: Int = 240, heightPx: Int = 360) {
    if (url.isNullOrBlank()) {
        Glide.with(this).clear(this)
        setImageResource(R.drawable.bg_placeholder)
        return
    }
    Glide.with(this)
        .load(url)
        .override(widthPx, heightPx)
        .centerCrop()
        .dontAnimate()
        .diskCacheStrategy(DiskCacheStrategy.NONE)
        .placeholder(R.drawable.bg_placeholder)
        .error(R.drawable.bg_placeholder)
        .into(this)
}

fun ImageView.loadBackdrop(url: String?, widthPx: Int = 640, heightPx: Int = 360) {
    if (url.isNullOrBlank()) {
        Glide.with(this).clear(this)
        setImageResource(R.drawable.bg_placeholder)
        return
    }
    Glide.with(this)
        .load(url)
        .override(widthPx, heightPx)
        .centerCrop()
        .dontAnimate()
        .diskCacheStrategy(DiskCacheStrategy.NONE)
        .placeholder(R.drawable.bg_placeholder)
        .error(R.drawable.bg_placeholder)
        .into(this)
}

fun ImageView.clearGlide() {
    try {
        Glide.with(this).clear(this)
    } catch (_: Throwable) {
    }
}
