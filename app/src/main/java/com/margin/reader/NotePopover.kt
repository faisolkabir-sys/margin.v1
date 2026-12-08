package com.margin.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * The floating note popover for sticky notes and text boxes.
 *
 * State: [mode] (NOTE / IMAGE), width and height ([userW] remembered between notes, [capH] the
 * height it may grow to, [fixedH] once resized by hand), the text's scroll position (its own
 * ScrollView, kept across mode switches), the picture index and zoom (in [ZoomImage]).
 *
 * Layout: the card wraps its content up to [capH]; longer text scrolls with a visible scrollbar.
 * Pictures show as a thumbnail; tapping it switches the card to a pinch/pan viewer.
 * The card is a sibling above the page, and every part of it consumes its own touches, so
 * resizing, scrolling and zooming never reach the page's pan/zoom or the tap that dismisses.
 */
class NotePopover(
	private val host: FrameLayout,
	title: String,
	body: TextView?,
	extras: List<View>,
	private val colours: IntArray,
	colour: Int,
	pics: Int,
	private val act: Actions,
	private val bounds: () -> Rect,
) {
	class Actions(
		val edit: () -> Unit,
		val share: () -> Unit,
		val delete: () -> Unit,
		val close: () -> Unit,
		val colour: (Int, Int) -> Unit,
		val same: (Int, Int) -> Boolean,
		val reply: (() -> Unit)? = null,
		val more: ((View) -> Unit)? = null,
		val shareImage: (Bitmap) -> Unit,
		val copyImage: (Bitmap) -> Unit,
		val saveImage: (Bitmap) -> Unit,
		val release: (List<Bitmap>) -> Unit,
	)

	enum class Mode { NOTE, IMAGE }

	private val c: Context = host.context
	private fun dp(v: Float) = Ui.dp(c, v)
	private fun clampI(v: Int, lo: Int, hi: Int) = v.coerceIn(lo, maxOf(lo, hi))

	var mode = Mode.NOTE; private set
	private var bms: List<Bitmap> = emptyList()
	private var index = 0
	private val anchor = RectF()
	private var below = true
	private var pinned = false
	private var gone = false
	private val prefs = c.getSharedPreferences("note_popover", Context.MODE_PRIVATE)
	private var userW = prefs.getInt("w", 0)
	private val savedH = prefs.getInt("h", 0)
	private var fixedH = 0
	private val minW = dp(220f)
	private val minH = dp(150f)

	private fun curW(b: Rect) = clampI(if (userW > 0) userW else minOf(dp(360f), maxOf(dp(260f), (b.width() * .5f).toInt())), minOf(minW, b.width()), b.width())
	private fun capH(b: Rect) = clampI(if (savedH > 0) savedH else (b.height() * .65f).toInt(), minOf(minH, b.height()), b.height())

	private val card = object : FrameLayout(c) {
		override fun onMeasure(ws: Int, hs: Int) {
			val b = bounds()
			val h = when {
				fixedH > 0 -> View.MeasureSpec.makeMeasureSpec(minOf(fixedH, b.height()), View.MeasureSpec.EXACTLY)
				mode == Mode.IMAGE -> View.MeasureSpec.makeMeasureSpec(capH(b), View.MeasureSpec.EXACTLY)
				else -> View.MeasureSpec.makeMeasureSpec(capH(b), View.MeasureSpec.AT_MOST)
			}
			super.onMeasure(View.MeasureSpec.makeMeasureSpec(curW(b), View.MeasureSpec.EXACTLY), h)
		}
	}.apply {
		background = Ui.round(Ui.PANEL, Ui.dpf(c, 16f), dp(1f), Ui.LINE)
		elevation = Ui.dpf(c, 12f); isClickable = true; clipToOutline = true
	}
	private val pointer = View(c).apply {
		background = Ui.round(Ui.PANEL, Ui.dpf(c, 2f), dp(1f), Ui.LINE)
		rotation = 45f; elevation = Ui.dpf(c, 12f)
	}
	private val notePane = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
	private val imagePane = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
	private val zoom = ZoomImage(c).apply { setBackgroundColor(Ui.GROUND) }
	private val counter = Ui.text(c, "", 12f, Ui.MUTED)
	private val zoomLabel = Ui.text(c, "100%", 12f, Ui.MUTED).apply { gravity = Gravity.CENTER; minWidth = dp(44f) }
	private val thumb = FrameLayout(c)
	private val thumbImg = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
	private val thumbBadge = Ui.text(c, "Loading picture…", 12f, Color.WHITE).apply {
		background = Ui.round(Ui.DARK_BAR, Ui.dpf(c, 10f)); setPadding(dp(8f), dp(3f), dp(8f), dp(3f))
	}
	private val swatches = ArrayList<View>()
	private val hostListener = View.OnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob ->
		if (r - l != orr - ol || b - t != ob - ot) { card.requestLayout(); host.post { place() } }
	}

	init {
		val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		// Header: drag the title to move the card; × closes.
		val head = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		val titleView = Ui.text(c, title, 14f, Ui.INK, Ui.SANS_MEDIUM).apply { setPadding(dp(14f), 0, 0, 0); gravity = Gravity.CENTER_VERTICAL }
		head.addView(titleView, Ui.lp(0, Ui.MATCH, 1f))
		head.addView(Ui.icon(c, R.drawable.ic_close, Ui.INK, 40f) { act.close() })
		col.addView(head, Ui.lp(Ui.MATCH, dp(44f)))

		// Note view: scrolling body (text, thumbnail, chips, replies), then colours and actions.
		val content = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14f), 0, dp(14f), dp(10f)) }
		if (body != null) {
			body.setOnClickListener { act.edit() }
			content.addView(body)
		}
		if (pics > 0) {
			thumb.background = Ui.round(Ui.GROUND, Ui.dpf(c, 10f)); thumb.clipToOutline = true
			thumb.addView(thumbImg, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
			thumb.addView(thumbBadge, Ui.flp(Ui.WRAP, Ui.WRAP, Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(8f), 0, 0, dp(8f)) })
			thumb.setOnClickListener { if (bms.isNotEmpty()) openImage(0) }
			content.addView(thumb, Ui.lp(Ui.MATCH, dp(112f)).apply { topMargin = if (body != null) dp(10f) else 0 })
		}
		extras.forEach { content.addView(it) }
		val scroll = ScrollView(c).apply {
			isVerticalScrollBarEnabled = true; isScrollbarFadingEnabled = false
			scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
			addView(content)
		}
		notePane.addView(scroll, Ui.lp(Ui.MATCH, 0, 1f))
		notePane.addView(Ui.line(c), Ui.lp(Ui.MATCH, 1))
		val sw = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8f), dp(8f), dp(8f), 0) }
		for ((i, cl) in colours.withIndex()) {
			val v = View(c).apply { isClickable = true; setOnClickListener { act.colour(i, cl); markColour(cl) } }
			swatches += v
			sw.addView(v, LinearLayout.LayoutParams(dp(22f), dp(22f)).apply { setMargins(dp(5f), 0, dp(5f), 0) })
		}
		markColour(colour)
		notePane.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(sw) })
		val actions = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4f), 0, dp(28f), 0) }
		actions.addView(textButton("Edit", Ui.ACCENT) { act.edit() })
		act.reply?.let { r -> actions.addView(textButton("Reply", Ui.ACCENT) { r() }) }
		actions.addView(textButton("Share", Ui.ACCENT) { act.share() })
		actions.addView(textButton("Delete", 0xFFB3261E.toInt()) { act.delete() })
		act.more?.let { m -> actions.addView(Ui.icon(c, R.drawable.ic_more, Ui.INK, 36f) { v -> m(v) }) }
		notePane.addView(actions, Ui.lp(Ui.MATCH, dp(44f)))
		col.addView(notePane, Ui.lp(Ui.MATCH, 0, 1f))

		// Image viewer: back, 1 of N, pinch/pan picture, − zoom + Fit and picture actions.
		val top = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, dp(6f), 0) }
		top.addView(textButton("‹  Back to note", Ui.ACCENT) { backToNote() })
		top.addView(View(c), Ui.lp(0, 1, 1f))
		top.addView(textButton("‹", Ui.ACCENT) { step(-1) })
		top.addView(counter)
		top.addView(textButton("›", Ui.ACCENT) { step(1) })
		imagePane.addView(top, Ui.lp(Ui.MATCH, dp(40f)))
		zoom.onSwipe = { step(it) }
		zoom.onZoom = { s -> zoomLabel.text = "${(s * 100).toInt()}%" }
		imagePane.addView(zoom, Ui.lp(Ui.MATCH, 0, 1f))
		val ctr = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4f), 0, dp(28f), 0) }
		ctr.addView(textButton("−", Ui.ACCENT) { zoom.zoomBy(1 / 1.5f) })
		ctr.addView(zoomLabel)
		ctr.addView(textButton("+", Ui.ACCENT) { zoom.zoomBy(1.5f) })
		ctr.addView(textButton("Fit", Ui.ACCENT) { zoom.fit() })
		ctr.addView(View(c), Ui.lp(0, 1, 1f))
		ctr.addView(Ui.icon(c, R.drawable.ic_share_w, Ui.INK, 36f) { bms.getOrNull(index)?.let(act.shareImage) })
		ctr.addView(Ui.icon(c, R.drawable.ic_copy, Ui.INK, 36f) { bms.getOrNull(index)?.let(act.copyImage) })
		ctr.addView(Ui.icon(c, R.drawable.ic_camera_w, Ui.INK, 36f) { bms.getOrNull(index)?.let(act.saveImage) })
		imagePane.addView(ctr, Ui.lp(Ui.MATCH, dp(44f)))
		col.addView(imagePane, Ui.lp(Ui.MATCH, 0, 1f))

		card.addView(col, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
		val grip = Grip(c)
		card.addView(grip, Ui.flp(dp(28f), dp(28f), Gravity.BOTTOM or Gravity.END))
		card.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place() }

		// Move by the title (once moved or resized, the card stops following its note).
		var lx = 0f; var ly = 0f; var ox = 0f; var oy = 0f
		titleView.setOnTouchListener { v, ev ->
			when (ev.actionMasked) {
				MotionEvent.ACTION_DOWN -> { v.parent.requestDisallowInterceptTouchEvent(true); lx = ev.rawX; ly = ev.rawY; ox = card.translationX; oy = card.translationY }
				MotionEvent.ACTION_MOVE -> if (pinned || Math.abs(ev.rawX - lx) + Math.abs(ev.rawY - ly) > dp(8f)) {
					pinned = true
					card.translationX = ox + ev.rawX - lx; card.translationY = oy + ev.rawY - ly
					place()
				}
			}
			true
		}
		// Bottom-right corner: drag to resize within min/max and the screen; the size is kept for the next note.
		var sw0 = 0; var sh0 = 0
		grip.setOnTouchListener { v, ev ->
			when (ev.actionMasked) {
				MotionEvent.ACTION_DOWN -> { v.parent.requestDisallowInterceptTouchEvent(true); lx = ev.rawX; ly = ev.rawY; sw0 = card.width; sh0 = card.height; pinned = true }
				MotionEvent.ACTION_MOVE -> {
					val b = bounds()
					userW = clampI((sw0 + ev.rawX - lx).toInt(), minOf(minW, b.width()), (b.right - card.translationX).toInt())
					fixedH = clampI((sh0 + ev.rawY - ly).toInt(), minOf(minH, b.height()), (b.bottom - card.translationY).toInt())
					card.requestLayout()
				}
				MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> prefs.edit().putInt("w", userW).putInt("h", fixedH).apply()
			}
			true
		}
	}

	private fun textButton(label: String, color: Int, click: () -> Unit) = Ui.text(c, label, 14f, color, Ui.SANS_MEDIUM).apply {
		gravity = Gravity.CENTER
		setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
		background = Ui.ripple(null, Ui.dpf(c, 8f))
		isClickable = true
		setOnClickListener { click() }
	}

	fun markColour(col: Int) {
		for ((i, v) in swatches.withIndex()) {
			val on = act.same(colours[i], col)
			v.background = Ui.ripple(Ui.round(colours[i], Ui.dpf(c, 11f), dp(if (on) 3f else 1f), if (on) Ui.INK else Ui.LINE), Ui.dpf(c, 11f))
		}
	}

	fun show(r: RectF) {
		anchor.set(r)
		val ps = dp(14f)
		host.addView(pointer, FrameLayout.LayoutParams(ps, ps))
		host.addView(card, FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP))
		host.addOnLayoutChangeListener(hostListener)
	}

	fun reanchor(r: RectF) { anchor.set(r); place() }

	/** Pictures arrive after the card is shown; the thumbnail keeps its place, so nothing jumps. */
	fun setImages(list: List<Bitmap>) {
		if (gone) { act.release(list); return }
		bms = list
		if (list.isEmpty()) { thumb.visibility = View.GONE; return }
		thumbImg.setImageBitmap(list[0])
		thumbBadge.text = if (list.size == 1) "Picture · tap to view" else "${list.size} pictures · tap to view"
	}

	private fun openImage(i: Int) {
		mode = Mode.IMAGE
		notePane.visibility = View.GONE; imagePane.visibility = View.VISIBLE
		index = -1; showImage(i)
		card.requestLayout()
	}

	private fun showImage(i: Int) {
		val n = i.coerceIn(0, bms.lastIndex)
		if (n == index) return
		index = n
		zoom.bitmap = bms[n]
		counter.text = "${n + 1} of ${bms.size}"
	}

	private fun step(d: Int) { if (bms.isNotEmpty()) showImage(index + d) }

	private fun backToNote() {
		mode = Mode.NOTE
		imagePane.visibility = View.GONE; notePane.visibility = View.VISIBLE
		card.requestLayout()
	}

	/** Below the note if it fits (else above, whichever has more room), clamped inside the safe area. */
	private fun place() {
		if (gone) return
		val w = card.width; val h = card.height
		if (w == 0 || h == 0) return
		val b = bounds()
		var x: Float; var y: Float
		if (pinned) { x = card.translationX; y = card.translationY }
		else {
			val gap = dp(12f)
			val spaceBelow = b.bottom - anchor.bottom - gap
			val spaceAbove = anchor.top - gap - b.top
			below = h <= spaceBelow || spaceBelow >= spaceAbove
			x = anchor.centerX() - w / 2f
			y = if (below) anchor.bottom + gap else anchor.top - gap - h
		}
		x = x.coerceIn(b.left.toFloat(), maxOf(b.left, b.right - w).toFloat())
		y = y.coerceIn(b.top.toFloat(), maxOf(b.top, b.bottom - h).toFloat())
		card.translationX = x; card.translationY = y
		val ps = dp(14f)
		val px = anchor.centerX()
		val clear = if (below) y >= anchor.bottom else y + h <= anchor.top
		val show = !pinned && clear && px >= x + dp(20f) && px <= x + w - dp(20f)
		pointer.visibility = if (show) View.VISIBLE else View.GONE
		pointer.translationX = px - ps / 2f
		pointer.translationY = if (below) y - ps / 2f else y + h - ps / 2f
	}

	fun dismiss() {
		if (gone) return
		gone = true
		host.removeOnLayoutChangeListener(hostListener)
		host.removeView(card); host.removeView(pointer)
		zoom.bitmap = null; thumbImg.setImageDrawable(null)
		act.release(bms); bms = emptyList()
	}

	/** The diagonal grip drawn in the bottom-right corner. */
	private class Grip(ctx: Context) : View(ctx) {
		private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.MUTED; strokeWidth = Ui.dpf(ctx, 1.5f); strokeCap = Paint.Cap.ROUND }
		override fun onDraw(cv: Canvas) {
			val w = width.toFloat(); val h = height.toFloat(); val s = Ui.dpf(context, 5f); val e = Ui.dpf(context, 6f)
			for (k in 1..3) cv.drawLine(w - e - k * s, h - e, w - e, h - e - k * s, p)
		}
	}
}
