package com.margin.reader

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Customize Tools: the active tools as chips (drag to reorder, × to remove) over a tap-to-add grid,
 * for the bottom bar and the two long-press menus. Nothing is written until Save Changes.
 */
object Tools {

	private class Surface(
		val title: String, val noun: String, val all: List<String>, val def: List<String>, val max: Int,
		val save: (Context, List<String>) -> Unit, var cur: MutableList<String>
	)

	fun open(a: Activity, onSaved: () -> Unit) {
		val c: Context = a
		val bar = Surface("Bottom bar", "the bottom bar", Store.BAR_ITEMS, Store.BAR_DEFAULT, 6, { x, l -> Store.setMainBar(x, l) }, Store.mainBar(c).toMutableList())
		val text = Surface("Long-press text shortcut", "this menu", Store.TEXT_ITEMS, Store.TEXT_DEFAULT, 7, { x, l -> Store.setTextMenu(x, l) }, Store.textMenu(c).toMutableList())
		val empty = Surface("Empty space shortcut", "this menu", Store.EMPTY_ITEMS, Store.EMPTY_DEFAULT, 8, { x, l -> Store.setEmptyMenu(x, l) }, Store.emptyMenu(c).toMutableList())
		var editing: Surface? = null // null: the main screen (bottom bar + shortcuts)
		var show: () -> Unit = {}

		val dlg = object : Dialog(a, R.style.MarginTheme) {
			@Deprecated("Deprecated in Java")
			override fun onBackPressed() { if (editing != null) { editing = null; show() } else dismiss() }
		}

		val root = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true; setBackgroundColor(Ui.GROUND) }
		val top = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 4f), 0, Ui.dp(c, 8f), 0); minimumHeight = Ui.dp(c, 56f)
		}
		top.addView(Ui.icon(c, R.drawable.ic_back) { dlg.onBackPressed() })
		val title = Ui.text(c, "Customize Tools", 22f, Ui.INK, Ui.SERIF).apply {
			setPadding(Ui.dp(c, 8f), 0, Ui.dp(c, 8f), 0); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
		}
		top.addView(title, Ui.lp(0, Ui.WRAP, 1f))
		top.addView(Ui.text(c, "Reset to default", 14f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER; minHeight = Ui.dp(c, 44f)
			setPadding(Ui.dp(c, 12f), 0, Ui.dp(c, 12f), 0)
			background = Ui.ripple(null, Ui.dpf(c, 22f)); isClickable = true
			setOnClickListener {
				val e = editing
				if (e != null) e.cur = e.def.toMutableList() else for (s in listOf(bar, text, empty)) s.cur = s.def.toMutableList()
				show()
			}
		})
		root.addView(top)

		val body = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 16f), 0, Ui.dp(c, 16f), Ui.dp(c, 24f)) }
		val sv = ScrollView(c).apply { addView(body) }
		root.addView(sv, Ui.lp(Ui.MATCH, 0, 1f))

		val actions = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL; setBackgroundColor(Ui.PANEL)
			setPadding(Ui.dp(c, 16f), Ui.dp(c, 10f), Ui.dp(c, 16f), Ui.dp(c, 10f))
		}
		actions.addView(Ui.button(c, "Cancel", false) { dlg.dismiss() }, Ui.lp(0, Ui.WRAP, 1f))
		actions.addView(View(c), LinearLayout.LayoutParams(Ui.dp(c, 12f), 1))
		actions.addView(Ui.button(c, "Save Changes", true) {
			for (s in listOf(bar, text, empty)) s.save(c, s.cur.toList())
			dlg.dismiss(); onSaved()
		}, Ui.lp(0, Ui.WRAP, 1f))
		root.addView(Ui.line(c))
		root.addView(actions)

		fun header(s: String) = Ui.text(c, s, 12.5f, Ui.ACCENT, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 4f), Ui.dp(c, 22f), 0, Ui.dp(c, 10f)) }
		fun card() = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			background = Ui.round(Ui.PANEL, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 14f), Ui.dp(c, 12f), Ui.dp(c, 14f), Ui.dp(c, 12f))
		}

		fun editor(s: Surface) {
			/* ---- active chips ---- */
			val act = card()
			act.addView(Ui.text(c, "ACTIVE TOOLS (${s.cur.size} / ${s.max})", 12f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(0, 0, 0, Ui.dp(c, 12f)) })
			val flow = ChipFlow(c)
			for (id in s.cur) flow.addView(chip(c, id, { s.cur.remove(id); show() }, { v -> flow.beginDrag(v) }))
			val gridHeader = header("AVAILABLE TOOLS")
			if (s.cur.size < s.max) {
				flow.addView(Ui.text(c, "+  Add tool", 14f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
					gravity = Gravity.CENTER; minHeight = Ui.dp(c, 44f)
					setPadding(Ui.dp(c, 16f), 0, Ui.dp(c, 16f), 0)
					background = GradientDrawable().apply {
						setColor(Color.TRANSPARENT); cornerRadius = Ui.dpf(c, 22f)
						setStroke(Ui.dp(c, 1.5f), Ui.ACCENT, Ui.dpf(c, 5f), Ui.dpf(c, 4f))
					}
					isClickable = true
					setOnClickListener { sv.smoothScrollTo(0, gridHeader.top) }
				})
				flow.fixedTail = 1
			}
			flow.onDrop = { from, to -> val x = s.cur.removeAt(from); s.cur.add(to, x) }
			act.addView(flow, Ui.lp(Ui.MATCH, Ui.WRAP))
			val extra = when (s) { bar -> " Tools not here stay under More."; text -> " The highlight colours always come first; ⋯ holds the rest."; else -> "" }
			act.addView(Ui.text(c, "Drag chips to reorder. Maximum ${s.max} tools in ${s.noun}.$extra", 12.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 12f), 0, 0) })
			body.addView(act)

			/* ---- tap-to-add grid ---- */
			body.addView(gridHeader)
			val rest = s.all.filter { it !in s.cur }
			if (rest.isEmpty()) body.addView(Ui.text(c, "Every tool is active.", 13f, Ui.MUTED).apply { setPadding(Ui.dp(c, 4f), 0, 0, 0) })
			val cols = if (c.resources.configuration.screenWidthDp >= 600) 4 else 3
			for (r in rest.chunked(cols)) {
				val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
				for (i in 0 until cols) {
					val lp = LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply { setMargins(Ui.dp(c, 5f), Ui.dp(c, 5f), Ui.dp(c, 5f), Ui.dp(c, 5f)) }
					val id = r.getOrNull(i)
					if (id == null) { row.addView(View(c), lp); continue }
					row.addView(cell(c, id) {
						if (s.cur.size >= s.max) Toast.makeText(c, "Maximum ${s.max} tools allowed. Remove one first.", Toast.LENGTH_SHORT).show()
						else { s.cur.add(id); show() }
					}, lp)
				}
				body.addView(row, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { setMargins(-Ui.dp(c, 5f), 0, -Ui.dp(c, 5f), 0) })
			}
		}

		fun shortcutRow(s: Surface): View = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = Ui.dp(c, 64f)
			val t = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
			t.addView(Ui.text(c, s.title, 15f, Ui.INK))
			t.addView(Ui.text(c, "${s.cur.size} / ${s.max} · " + s.cur.joinToString(", ") { Store.itemLabel(it) }.ifEmpty { "None" }, 12.5f, Ui.MUTED).apply {
				setPadding(0, Ui.dp(c, 4f), 0, 0); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
			})
			addView(t, Ui.lp(0, Ui.WRAP, 1f))
			addView(View(c), LinearLayout.LayoutParams(Ui.dp(c, 10f), 1))
			addView(Ui.button(c, "Edit", false) { editing = s; show(); sv.scrollTo(0, 0) })
		}

		show = {
			body.removeAllViews()
			val e = editing
			title.text = e?.title ?: "Customize Tools"
			editor(e ?: bar)
			if (e == null) {
				body.addView(header("LONG-PRESS & SHORTCUTS"))
				body.addView(card().apply {
					setPadding(Ui.dp(c, 14f), Ui.dp(c, 2f), Ui.dp(c, 14f), Ui.dp(c, 2f))
					addView(shortcutRow(text)); addView(Ui.line(c)); addView(shortcutRow(empty))
				})
			}
		}
		show()

		dlg.setContentView(root)
		dlg.window?.setLayout(Ui.MATCH, Ui.MATCH)
		dlg.window?.statusBarColor = Ui.GROUND
		dlg.show()
	}

	/** An active tool: [icon] Label ×. Long-press starts dragging it. */
	private fun chip(c: Context, id: String, remove: () -> Unit, drag: (View) -> Unit): View = LinearLayout(c).apply {
		orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = Ui.dp(c, 44f)
		background = Ui.ripple(Ui.round(Color.WHITE, Ui.dpf(c, 22f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 22f))
		setPadding(Ui.dp(c, 12f), 0, 0, 0)
		addView(ImageView(c).apply {
			setImageResource(Store.itemIcon(id)); imageTintList = ColorStateList.valueOf(Ui.INK)
		}, LinearLayout.LayoutParams(Ui.dp(c, 20f), Ui.dp(c, 20f)).apply { rightMargin = Ui.dp(c, 8f) })
		addView(Ui.text(c, Store.itemLabel(id), 14f, Ui.INK))
		addView(Ui.text(c, "×", 19f, Ui.MUTED).apply {
			gravity = Gravity.CENTER
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 10f), Ui.dp(c, 12f), Ui.dp(c, 10f))
			background = Ui.ripple(null, Ui.dpf(c, 20f)); isClickable = true
			contentDescription = "Remove " + Store.itemLabel(id)
			setOnClickListener { remove() }
		})
		setOnLongClickListener { drag(it); true }
	}

	/** An available tool: a square card with the icon, the label and a + badge. */
	private fun cell(c: Context, id: String, add: () -> Unit): View = object : FrameLayout(c) {
		override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, w)
	}.apply {
		background = Ui.ripple(Ui.round(Ui.PANEL, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 14f))
		isClickable = true
		setOnClickListener { add() }
		addView(LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
			setPadding(Ui.dp(c, 6f), 0, Ui.dp(c, 6f), 0)
			addView(ImageView(c).apply { setImageResource(Store.itemIcon(id)); imageTintList = ColorStateList.valueOf(Ui.INK) },
				LinearLayout.LayoutParams(Ui.dp(c, 26f), Ui.dp(c, 26f)))
			addView(Ui.text(c, Store.itemLabel(id), 12.5f, Ui.INK).apply {
				gravity = Gravity.CENTER; maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, Ui.dp(c, 8f), 0, 0)
			})
		}, FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH))
		addView(TextView(c).apply {
			text = "+"; textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; includeFontPadding = false
			background = Ui.round(Ui.ACCENT, Ui.dpf(c, 11f))
		}, FrameLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f), Gravity.TOP or Gravity.END).apply { setMargins(0, Ui.dp(c, 6f), Ui.dp(c, 6f), 0) })
	}

	/**
	 * A wrapping row of chips. After [beginDrag] the chip follows the finger and the others make room;
	 * [onDrop] gets (from, to). The last [fixedTail] children (the + Add tool chip) stay put.
	 */
	private class ChipFlow(c: Context) : ViewGroup(c) {
		private val gap = Ui.dp(c, 8f)
		var fixedTail = 0
		var onDrop: ((Int, Int) -> Unit)? = null
		private var drag: View? = null
		private var from = 0
		private var lx = 0f; private var ly = 0f; private var ox = 0f; private var oy = 0f

		override fun onMeasure(ws: Int, hs: Int) {
			val w = MeasureSpec.getSize(ws)
			val avail = maxOf(0, w - paddingLeft - paddingRight)
			val cw = MeasureSpec.makeMeasureSpec(avail, MeasureSpec.AT_MOST)
			val ch = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
			var x = 0; var rowH = 0; var h = 0
			for (i in 0 until childCount) {
				val v = getChildAt(i); v.measure(cw, ch)
				if (x > 0 && x + v.measuredWidth > avail) { h += rowH + gap; x = 0; rowH = 0 }
				x += v.measuredWidth + gap; rowH = maxOf(rowH, v.measuredHeight)
			}
			setMeasuredDimension(w, h + rowH + paddingTop + paddingBottom)
		}

		override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
			val avail = r - l - paddingLeft - paddingRight
			var x = 0; var y = paddingTop; var rowH = 0
			for (i in 0 until childCount) {
				val v = getChildAt(i)
				if (x > 0 && x + v.measuredWidth > avail) { y += rowH + gap; x = 0; rowH = 0 }
				v.layout(paddingLeft + x, y, paddingLeft + x + v.measuredWidth, y + v.measuredHeight)
				x += v.measuredWidth + gap; rowH = maxOf(rowH, v.measuredHeight)
			}
			follow()
		}

		fun beginDrag(v: View) {
			if (drag != null) return
			drag = v; from = indexOfChild(v)
			ox = lx - v.left; oy = ly - v.top
			v.elevation = Ui.dpf(context, 6f); v.scaleX = 1.06f; v.scaleY = 1.06f; v.alpha = 0.9f
			parent?.requestDisallowInterceptTouchEvent(true)
		}

		private fun follow() { val v = drag ?: return; v.translationX = lx - ox - v.left; v.translationY = ly - oy - v.top }

		private fun endDrag() {
			val v = drag ?: return
			drag = null
			v.translationX = 0f; v.translationY = 0f; v.elevation = 0f; v.scaleX = 1f; v.scaleY = 1f; v.alpha = 1f
			val to = indexOfChild(v)
			if (to != from) onDrop?.invoke(from, to)
		}

		override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
			lx = e.x; ly = e.y
			if (drag != null && (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL)) { endDrag(); return false }
			return drag != null
		}

		override fun onTouchEvent(e: MotionEvent): Boolean {
			val v = drag ?: return false
			lx = e.x; ly = e.y
			when (e.actionMasked) {
				MotionEvent.ACTION_MOVE -> {
					for (i in 0 until childCount - fixedTail) {
						val t = getChildAt(i)
						if (t !== v && lx >= t.left && lx < t.right && ly >= t.top && ly < t.bottom) { removeView(v); addView(v, i); break }
					}
					follow()
				}
				MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> endDrag()
			}
			return true
		}
	}
}
