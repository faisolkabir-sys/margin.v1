package com.margin.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View

/** A picture you can pinch, drag and double-tap to zoom; swipe sideways (when not zoomed) to go to the next one. */
class ZoomImage(ctx: Context) : View(ctx) {
	var bitmap: Bitmap? = null
		set(v) { field = v; reset(); invalidate(); onZoom?.invoke(scale) }
	var onSwipe: ((Int) -> Unit)? = null
	var onZoom: ((Float) -> Unit)? = null
	val zoom: Float get() = scale

	fun fit() { reset(); invalidate(); onZoom?.invoke(scale) }

	/** Zooms about the centre (1x to 5x), for − / + buttons. */
	fun zoomBy(f: Float) {
		val ns = (scale * f).coerceIn(1f, 5f)
		if (ns <= 1.001f) { fit(); return }
		m.postScale(ns / scale, ns / scale, width / 2f, height / 2f)
		scale = ns; clamp(); invalidate(); onZoom?.invoke(scale)
	}

	/** Keeps the picture on screen: centred when smaller than the view, edge to edge when larger. */
	private fun clamp() {
		val b = bitmap ?: return
		val r = RectF(0f, 0f, b.width.toFloat(), b.height.toFloat()); m.mapRect(r)
		val dx = if (r.width() <= width) width / 2f - r.centerX() else if (r.left > 0) -r.left else if (r.right < width) width - r.right else 0f
		val dy = if (r.height() <= height) height / 2f - r.centerY() else if (r.top > 0) -r.top else if (r.bottom < height) height - r.bottom else 0f
		m.postTranslate(dx, dy)
	}
	var onTap: (() -> Unit)? = null

	private val m = Matrix()
	private var scale = 1f
	private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

	private fun reset() {
		val b = bitmap ?: return
		if (width == 0 || height == 0) return
		val s = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
		m.reset()
		m.postScale(s, s)
		m.postTranslate((width - b.width * s) / 2f, (height - b.height * s) / 2f)
		scale = 1f
	}

	override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { reset() }

	override fun onDraw(c: Canvas) {
		val b = bitmap ?: return
		c.drawBitmap(b, m, paint)
	}

	private val scales = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
		override fun onScale(d: ScaleGestureDetector): Boolean {
			val ns = (scale * d.scaleFactor).coerceIn(1f, 5f)
			val f = ns / scale
			scale = ns
			m.postScale(f, f, d.focusX, d.focusY)
			if (scale <= 1.001f) reset() else clamp()
			invalidate(); onZoom?.invoke(scale)
			return true
		}
	})

	private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
		override fun onDown(e: MotionEvent) = true
		override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
			if (scale > 1.01f) { m.postTranslate(-dx, -dy); clamp(); invalidate() }
			return true
		}
		override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
			if (scale <= 1.01f && Math.abs(vx) > Math.abs(vy) * 1.5f && Math.abs(vx) > 600f) onSwipe?.invoke(if (vx < 0) 1 else -1)
			return true
		}
		override fun onDoubleTap(e: MotionEvent): Boolean {
			if (scale > 1.01f) reset() else { scale = 2.5f; m.postScale(2.5f, 2.5f, e.x, e.y); clamp() }
			invalidate(); onZoom?.invoke(scale)
			return true
		}
		override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap?.invoke(); return true }
	})

	override fun onTouchEvent(e: MotionEvent): Boolean {
		if (e.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
		scales.onTouchEvent(e)
		gestures.onTouchEvent(e)
		return true
	}
}

/** A text field that says when its selection moves (the text designer shows the style there). */
class RichEdit(c: android.content.Context) : android.widget.EditText(c) {
	var onSel: (() -> Unit)? = null
	override fun onSelectionChanged(selStart: Int, selEnd: Int) {
		super.onSelectionChanged(selStart, selEnd)
		onSel?.invoke()
	}
	private var bulletBusy = false
	init {
		addTextChangedListener(object : android.text.TextWatcher {
			private var newline = -1
			override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) { newline = -1 }
			override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
				if (!bulletBusy && count == 1 && s?.getOrNull(start) == '\n') newline = start
			}
			override fun afterTextChanged(s: android.text.Editable?) {
				val i = newline; newline = -1
				if (bulletBusy || s == null || i < 0 || i >= s.length) return
				val start = s.toString().lastIndexOf('\n', i-1)+1
				val line = s.subSequence(start,i).toString()
				val prefix = Regex("^ *• ").find(line)?.value ?: return
				bulletBusy = true
				try {
					if (line.removePrefix(prefix).isBlank()) { s.delete(start,i+1); setSelection(start) }
					else { s.insert(i+1,prefix); setSelection(i+1+prefix.length) }
				} finally { bulletBusy=false }
			}
		})
	}
	private fun lineStart() = text.toString().lastIndexOf('\n', (selectionStart-1).coerceAtLeast(-1))+1
	fun toggleBullet() {
		val i=lineStart(); val prefix=Regex("^ *• ").find(text.substring(i))?.value
		if (prefix == null) text.insert(i,"• ") else text.delete(i,i+prefix.length)
	}
	fun indentBullet(inward: Boolean) {
		val i=lineStart()
		if (inward) text.insert(i,"  ")
		else { val n=text.substring(i).takeWhile { it==' ' }.length.coerceAtMost(2); if (n>0) text.delete(i,i+n) }
	}

}

/** Independent non-destructive crop rectangle in original normalized page coordinates. */
class CropEditor(c: Context, private val image: Bitmap, initial: String) : View(c) {
	private val rect = decode(initial)
	private val area = RectF()
	private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
	private var edge = 0
	private var lastX = 0f
	private var lastY = 0f
	fun value() = listOf(rect.left, rect.top, rect.right, rect.bottom).joinToString(",")
	fun reset() { rect.set(0f,0f,1f,1f); invalidate() }
	override fun onDraw(c: Canvas) {
		val margin = Ui.dpf(context, 20f)
		val scale = minOf((width-2*margin)/image.width, (height-2*margin)/image.height).coerceAtLeast(.001f)
		val w = image.width*scale; val h = image.height*scale
		area.set((width-w)/2,(height-h)/2,(width+w)/2,(height+h)/2)
		paint.color = android.graphics.Color.WHITE
		c.drawBitmap(image, null, area, paint)
		val r = RectF(area.left+rect.left*w, area.top+rect.top*h, area.left+rect.right*w, area.top+rect.bottom*h)
		paint.color = 0x99000000.toInt()
		c.drawRect(area.left,area.top,area.right,r.top,paint); c.drawRect(area.left,r.bottom,area.right,area.bottom,paint)
		c.drawRect(area.left,r.top,r.left,r.bottom,paint); c.drawRect(r.right,r.top,area.right,r.bottom,paint)
		paint.color = Ui.ACCENT; paint.style = Paint.Style.STROKE; paint.strokeWidth = Ui.dpf(context,2f)
		c.drawRect(r,paint); paint.style = Paint.Style.FILL
		for (x in listOf(r.left,r.right)) for (y in listOf(r.top,r.bottom)) c.drawCircle(x,y,Ui.dpf(context,7f),paint)
	}
	override fun onTouchEvent(ev: MotionEvent): Boolean {
		if (area.width() <= 0 || area.height() <= 0) return false
		val x = ((ev.x-area.left)/area.width()).coerceIn(0f,1f)
		val y = ((ev.y-area.top)/area.height()).coerceIn(0f,1f)
		when (ev.actionMasked) {
			MotionEvent.ACTION_DOWN -> {
				edge=0
				val tolX=Ui.dpf(context,24f)/area.width(); val tolY=Ui.dpf(context,24f)/area.height()
				if (kotlin.math.abs(x-rect.left)<tolX) edge=edge or 1 else if (kotlin.math.abs(x-rect.right)<tolX) edge=edge or 2
				if (kotlin.math.abs(y-rect.top)<tolY) edge=edge or 4 else if (kotlin.math.abs(y-rect.bottom)<tolY) edge=edge or 8
				lastX=x; lastY=y
			}
			MotionEvent.ACTION_MOVE -> {
				if (edge==0) rect.offset((x-lastX).coerceIn(-rect.left,1f-rect.right),(y-lastY).coerceIn(-rect.top,1f-rect.bottom))
				else {
					if (edge and 1 != 0) rect.left=x.coerceIn(0f,rect.right-.1f)
					if (edge and 2 != 0) rect.right=x.coerceIn(rect.left+.1f,1f)
					if (edge and 4 != 0) rect.top=y.coerceIn(0f,rect.bottom-.1f)
					if (edge and 8 != 0) rect.bottom=y.coerceIn(rect.top+.1f,1f)
				}
				lastX=x;lastY=y;invalidate()
			}
		}
		return true
	}
	companion object {
		fun decode(value: String): RectF {
			val a = value.split(',').mapNotNull { it.toFloatOrNull() }
			if (a.size != 4 || a.any { !it.isFinite() || it !in 0f..1f } || a[2]-a[0]<.099f || a[3]-a[1]<.099f) return RectF(0f,0f,1f,1f)
			return RectF(a[0],a[1],a[2],a[3])
		}
	}
}
