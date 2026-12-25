package com.flip4bridge.s26.messages

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import com.flip4bridge.shared.ui.Ios6
import kotlin.math.abs

/**
 * iOS 6-style pull-to-refresh for a ListView. Pulling down past the threshold while the list
 * is scrolled to the top fires [onRefresh]; call [setRefreshing]`(false)` when the sync lands.
 */
class PullToSyncLayout(context: Context) : FrameLayout(context) {

    var onRefresh: (() -> Unit)? = null

    private val list = ListView(context)
    private val header = LinearLayout(context)
    private val arrow: TextView
    private val label: TextView
    private val spinner: ProgressBar

    private val headerH = Ios6.pt(context, 62)
    private val threshold = Ios6.pt(context, 52).toFloat()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    private var pull = 0f
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var refreshing = false
    private var settle: ValueAnimator? = null
    private val timeout = Runnable { setRefreshing(false) }

    val listView: ListView get() = list

    init {
        arrow = Ios6.text(context, "↓", 22f, 0xFF8A919B.toInt(), Ios6.bold(context)).apply {
            gravity = Gravity.CENTER
            setShadowLayer(Ios6.dp(context, 1).toFloat(), 0f, Ios6.dp(context, 1).toFloat(), 0xCCFFFFFF.toInt())
        }
        spinner = ProgressBar(context).apply { visibility = View.GONE }
        label = Ios6.text(context, PULL, 13f, 0xFF8A919B.toInt(), Ios6.bold(context)).apply {
            gravity = Gravity.CENTER
            setShadowLayer(Ios6.dp(context, 1).toFloat(), 0f, Ios6.dp(context, 1).toFloat(), Ios6.emboss(context))
            setPadding(Ios6.pt(context, 8), 0, 0, 0)
        }
        header.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(Ios6.cardBg(context))
            addView(arrow, LinearLayout.LayoutParams(Ios6.pt(context, 24), ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(spinner, LinearLayout.LayoutParams(Ios6.pt(context, 22), Ios6.pt(context, 22)))
            addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            translationY = -headerH.toFloat()
        }
        addView(header, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, headerH, Gravity.TOP))
        addView(list, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun atTop(): Boolean {
        if (list.firstVisiblePosition != 0) return false
        val c = list.getChildAt(0) ?: return true
        return c.top >= list.paddingTop
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = ev.x; downY = ev.y; dragging = false }
            MotionEvent.ACTION_MOVE -> {
                if (refreshing || dragging) return dragging
                val dy = ev.y - downY
                if (dy > slop && dy > abs(ev.x - downX) && atTop()) {
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> if (dragging) {
                val dy = ev.y - downY
                applyPull((dy * 0.55f).coerceIn(0f, headerH * 1.4f))
                val ready = pull >= threshold
                label.text = if (ready) RELEASE else PULL
                arrow.rotation = if (ready) 180f else 0f
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                if (pull >= threshold) startRefreshing() else animateTo(0f)
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun applyPull(p: Float) {
        pull = p
        list.translationY = p
        header.translationY = -headerH + p
    }

    private fun animateTo(target: Float) {
        settle?.cancel()
        settle = ValueAnimator.ofFloat(pull, target).apply {
            duration = 220
            addUpdateListener { applyPull(it.animatedValue as Float) }
            start()
        }
    }

    private fun startRefreshing() {
        refreshing = true
        arrow.visibility = View.GONE
        spinner.visibility = View.VISIBLE
        label.text = SYNCING
        animateTo(threshold)
        onRefresh?.invoke()
        removeCallbacks(timeout)
        postDelayed(timeout, 12_000)
    }

    fun setRefreshing(on: Boolean) {
        if (on) { if (!refreshing) startRefreshing(); return }
        if (!refreshing) return
        refreshing = false
        removeCallbacks(timeout)
        spinner.visibility = View.GONE
        arrow.visibility = View.VISIBLE
        arrow.rotation = 0f
        label.text = PULL
        animateTo(0f)
    }

    companion object {
        private const val PULL = "Pull down to sync"
        private const val RELEASE = "Release to sync"
        private const val SYNCING = "Syncing…"
    }
}
