package com.margin.reader

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.artifex.mupdf.fitz.Buffer
import com.artifex.mupdf.fitz.PDFAnnotation
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.Point
import com.artifex.mupdf.fitz.Rect
import org.json.JSONObject

/**
 * The callout, built from scratch: press on a word, drag to where the box goes, type.
 * Saved as a standard FreeText callout (IT, CL, LE, RD, DA) with its own drawn look, so other
 * PDF apps show the same callout. Margin's own details live under [KEY].
 */
object Callout {
	const val KEY = "MgnCO"

	/** Leader: 0 straight, 1 elbow, 2 curved. Line: 0 normal, 1 bold. Box: 0 clean, 1 minimal, 2 tinted, 3 bubble. */
	class Style(var leader: Int = 1, var line: Int = 0, var box: Int = 0, var color: Int = COLORS[0], var size: Float = 11f, var locked: Boolean = false) {
		fun copy() = Style(leader, line, box, color, size, locked)
	}

	/** [k1], [k2]: bend points the user dragged (null: Margin picks them). Elbow uses k1, curved uses both. */
	class Shape(val tip: PointF, var box: RectF, var text: String, val style: Style, var k1: PointF? = null, var k2: PointF? = null) {
		fun copy() = Shape(PointF(tip.x, tip.y), RectF(box), text, style.copy(), k1?.let { PointF(it.x, it.y) }, k2?.let { PointF(it.x, it.y) })
	}

	val COLORS = intArrayOf(0xFF1F6FEB.toInt(), 0xFFD1242F.toInt(), 0xFF1A7F37.toInt(), 0xFFBF8700.toInt(), 0xFF8250DF.toInt(), 0xFF24292F.toInt())
	private const val PAD = 6f
	private const val MAX_W = 220f
	/** Longer text is cut here on the page (the whole text stays in the note). */
	private const val MAX_LINES = 6

	/* ---------- defaults ---------- */

	fun lastStyle(c: Context): Style {
		val p = c.getSharedPreferences("callout", Context.MODE_PRIVATE)
		return Style(p.getInt("leader", 1), p.getInt("line", 0), p.getInt("box", 0), p.getInt("color", COLORS[0]), p.getFloat("size", 11f))
	}

	fun saveStyle(c: Context, s: Style) {
		c.getSharedPreferences("callout", Context.MODE_PRIVATE).edit()
			.putInt("leader", s.leader).putInt("line", s.line).putInt("box", s.box).putInt("color", s.color).putFloat("size", s.size).apply()
	}

	/* ---------- saved details ---------- */

	fun json(s: Shape): String = JSONObject().put("v", 1)
		.put("tx", s.tip.x.toDouble()).put("ty", s.tip.y.toDouble())
		.put("bl", s.box.left.toDouble()).put("bt", s.box.top.toDouble()).put("br", s.box.right.toDouble()).put("bb", s.box.bottom.toDouble())
		.put("k", s.style.leader).put("l", s.style.line).put("b", s.style.box).put("c", s.style.color).put("s", s.style.size.toDouble())
		.put("lk", s.style.locked)
		.apply { s.k1?.let { put("k1x", it.x.toDouble()); put("k1y", it.y.toDouble()) }; s.k2?.let { put("k2x", it.x.toDouble()); put("k2y", it.y.toDouble()) } }
		.toString()

	fun parse(js: String?, text: String): Shape? = try {
		if (js.isNullOrEmpty()) null else {
			val o = JSONObject(js)
			Shape(PointF(o.getDouble("tx").toFloat(), o.getDouble("ty").toFloat()),
				RectF(o.getDouble("bl").toFloat(), o.getDouble("bt").toFloat(), o.getDouble("br").toFloat(), o.getDouble("bb").toFloat()),
				text, Style(o.optInt("k", 1), o.optInt("l").coerceIn(0, 1), o.optInt("b"), o.optInt("c", COLORS[0]), o.optDouble("s", 11.0).toFloat(), o.optBoolean("lk")),
				if (o.has("k1x")) PointF(o.getDouble("k1x").toFloat(), o.getDouble("k1y").toFloat()) else null,
				if (o.has("k2x")) PointF(o.getDouble("k2x").toFloat(), o.getDouble("k2y").toFloat()) else null)
		}
	} catch (_: Throwable) { null }

	/* ---------- geometry ---------- */

	private fun paint(size: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.SANS_SERIF; textSize = size }

	/** The text broken into lines that fit [maxW] page points. */
	fun wrap(text: String, size: Float, maxW: Float): List<String> {
		val p = paint(size)
		val out = ArrayList<String>()
		for (para in text.ifEmpty { " " }.split('\n')) {
			var line = ""
			for (w in para.split(' ')) {
				val t = if (line.isEmpty()) w else "$line $w"
				if (line.isNotEmpty() && p.measureText(t) > maxW) { out.add(line); line = w } else line = t
			}
			out.add(line)
		}
		return out
	}

	/** The lines shown on the page: at most [MAX_LINES], the last one ending in an ellipsis when cut. */
	fun shown(text: String, size: Float, maxW: Float): List<String> {
		val l = wrap(text, size, maxW)
		if (l.size <= MAX_LINES) return l
		return l.take(MAX_LINES - 1) + (l[MAX_LINES - 1].trimEnd() + "\u2026")
	}

	/** True when the text does not all fit on the page (the rest is read in the note popover). */
	fun isCut(s: Shape): Boolean = wrap(s.text, s.style.size, s.box.width() - PAD * 2).size > MAX_LINES

	/** The box for [text]: beside the lift point, on the far side from the tip, kept inside [page]. */
	fun boxFor(tip: PointF, lx: Float, ly: Float, text: String, size: Float, page: RectF): RectF {
		val lines = shown(text, size, MAX_W)
		val p = paint(size)
		val w = (lines.maxOf { p.measureText(it) } + PAD * 2).coerceAtLeast(40f)
		val h = lines.size * size * 1.25f + PAD * 2
		val left = if (lx >= tip.x) lx else lx - w
		return clampInto(RectF(left, ly - h / 2, left + w, ly + h / 2), page)
	}

	/** Same top-left corner, sized for new text. */
	fun refit(box: RectF, text: String, size: Float, page: RectF): RectF {
		val lines = shown(text, size, MAX_W)
		val p = paint(size)
		val w = (lines.maxOf { p.measureText(it) } + PAD * 2).coerceAtLeast(40f)
		val h = lines.size * size * 1.25f + PAD * 2
		return clampInto(RectF(box.left, box.top, box.left + w, box.top + h), page)
	}

	private fun clampInto(r: RectF, page: RectF): RectF {
		val m = 4f
		val dx = when { r.right > page.right - m -> page.right - m - r.right; r.left < page.left + m -> page.left + m - r.left; else -> 0f }
		val dy = when { r.bottom > page.bottom - m -> page.bottom - m - r.bottom; r.top < page.top + m -> page.top + m - r.top; else -> 0f }
		r.offset(dx, dy)
		return r
	}

	/** Where the leader leaves the box: the middle of the side facing the tip. */
	fun start(s: Shape): PointF {
		val b = s.box; val t = s.tip
		return when {
			t.x < b.left -> PointF(b.left, b.centerY())
			t.x > b.right -> PointF(b.right, b.centerY())
			t.y < b.top -> PointF(b.centerX(), b.top)
			else -> PointF(b.centerX(), b.bottom)
		}
	}

	/** The bend points: none (straight), the elbow's corner, or the curve's two control points. */
	fun knees(s: Shape): List<PointF> {
		val a = start(s); val t = s.tip
		val dx = t.x - a.x; val dy = t.y - a.y
		return when (s.style.leader) {
			1 -> listOf(s.k1 ?: if (a.x == s.box.left || a.x == s.box.right) PointF(t.x, a.y) else PointF(a.x, t.y))
			2 -> listOf(s.k1 ?: PointF(a.x + dx / 3 - dy * 0.25f, a.y + dy / 3 + dx * 0.25f), s.k2 ?: PointF(a.x + dx * 2 / 3 - dy * 0.25f, a.y + dy * 2 / 3 + dx * 0.25f))
			else -> emptyList()
		}
	}

	/* ---------- writing the annotation ---------- */

	private fun rgb(c: Int) = floatArrayOf(Color.red(c) / 255f, Color.green(c) / 255f, Color.blue(c) / 255f)
	private fun f(v: Float) = String.format(java.util.Locale.US, "%.2f", v)
	private fun tint(c: Int) = Color.rgb(255 - (255 - Color.red(c)) * 15 / 100, 255 - (255 - Color.green(c)) * 15 / 100, 255 - (255 - Color.blue(c)) * 15 / 100)

	/** A PDF string for Helvetica (WinAnsi): other characters become '?'. */
	private fun pdfStr(s: String): String {
		val sb = StringBuilder("(")
		for (ch in s) when {
			ch == '(' || ch == ')' || ch == '\\' -> sb.append('\\').append(ch)
			ch.code in 32..126 -> sb.append(ch)
			ch.code in 160..255 -> sb.append('\\').append(Integer.toOctalString(ch.code))
			ch == '\u2026' -> sb.append("\\205")
			else -> sb.append('?')
		}
		return sb.append(')').toString()
	}

	/** Writes [s] into FreeText annotation [a]: the standard keys, then Margin's drawn look. */
	fun write(p: PDFDocument, a: PDFAnnotation, s: Shape) {
		val st = s.style
		val a0 = start(s); val ks = knees(s); val k = ks.firstOrNull(); val t = s.tip; val b = s.box
		val lw = if (st.line == 1) 2f else 1f
		val r = RectF(b)
		r.union(t.x, t.y)
		for (p0 in ks) r.union(p0.x, p0.y)
		r.inset(-8f, -8f)

		a.setContents(s.text)
		try { a.setIntent(PDFAnnotation.IT_FREETEXT_CALLOUT) } catch (_: Throwable) { }
		a.setRect(Rect(r.left, r.top, r.right, r.bottom))
		try {
			val pts = if (st.leader == 1 && k != null) arrayOf(Point(t.x, t.y), Point(k.x, k.y), Point(a0.x, a0.y)) else arrayOf(Point(t.x, t.y), Point(a0.x, a0.y))
			a.setCalloutLine(pts)
			a.setLineEndingStyles(PDFAnnotation.LINE_ENDING_CLOSED_ARROW, PDFAnnotation.LINE_ENDING_NONE)
		} catch (_: Throwable) { }
		try { a.setColor(rgb(st.color)) } catch (_: Throwable) { }
		try { a.setDefaultAppearance("Helv", st.size, floatArrayOf(0.1f, 0.1f, 0.1f)) } catch (_: Throwable) { }
		try { a.setBorderWidth(if (st.box == 1 || st.box == 2) 0f else lw) } catch (_: Throwable) { }
		val po = a.getObject()
		val rd = p.newArray()
		rd.push(b.left - r.left); rd.push(b.top - r.top); rd.push(r.right - b.right); rd.push(r.bottom - b.bottom)
		po.put("RD", rd)
		po.put(KEY, json(s))
		try { a.update() } catch (_: Throwable) { }

		// The drawn look, in the annotation's own space (PDF y runs up).
		fun x(v: Float) = f(v - r.left)
		fun y(v: Float) = f(r.bottom - v)
		val sb = StringBuilder()
		val (cr, cg, cb) = rgb(st.color).let { Triple(f(it[0]), f(it[1]), f(it[2])) }
		val fill = when (st.box) { 0 -> Color.WHITE; 2, 3 -> tint(st.color); else -> 0 }
		val (fr, fg, fb) = rgb(fill).let { Triple(f(it[0]), f(it[1]), f(it[2])) }
		sb.append("q 1 J 1 j ").append(f(lw)).append(" w ").append("$cr $cg $cb RG $cr $cg $cb rg\n")

		// Leader (or the bubble's tail).
		if (st.box == 3) {
			val ang = Math.atan2((t.y - a0.y).toDouble(), (t.x - a0.x).toDouble())
			val qx = (-Math.sin(ang) * 7).toFloat(); val qy = (Math.cos(ang) * 7).toFloat()
			sb.append("$fr $fg $fb rg ${x(a0.x + qx)} ${y(a0.y + qy)} m ${x(t.x)} ${y(t.y)} l ${x(a0.x - qx)} ${y(a0.y - qy)} l h B\n")
		} else {
			sb.append("${x(a0.x)} ${y(a0.y)} m ")
			when {
				k != null && st.leader == 1 -> sb.append("${x(k.x)} ${y(k.y)} l ${x(t.x)} ${y(t.y)} l S\n")
				ks.size == 2 -> sb.append("${x(ks[0].x)} ${y(ks[0].y)} ${x(ks[1].x)} ${y(ks[1].y)} ${x(t.x)} ${y(t.y)} c S\n")
				else -> sb.append("${x(t.x)} ${y(t.y)} l S\n")
			}
			// Filled arrowhead at the tip, pointing away from the last bend.
			val from = ks.lastOrNull() ?: a0
			val ang = Math.atan2((t.y - from.y).toDouble(), (t.x - from.x).toDouble())
			val len = 5f + lw * 1.5f
			val bx = t.x - (Math.cos(ang) * len).toFloat(); val by = t.y - (Math.sin(ang) * len).toFloat()
			val px = (-Math.sin(ang) * len * 0.45).toFloat(); val py = (Math.cos(ang) * len * 0.45).toFloat()
			sb.append("${x(t.x)} ${y(t.y)} m ${x(bx + px)} ${y(by + py)} l ${x(bx - px)} ${y(by - py)} l h f\n")
		}

		// Box.
		val rad = if (st.box == 3) 8f else 3f
		val bl = b.left; val bt = b.top; val br = b.right; val bb = b.bottom
		val q = rad * 0.55f
		fun rr() = "${x(bl + rad)} ${y(bt)} m ${x(br - rad)} ${y(bt)} l ${x(br - rad + q)} ${y(bt)} ${x(br)} ${y(bt + rad - q)} ${x(br)} ${y(bt + rad)} c " +
			"${x(br)} ${y(bb - rad)} l ${x(br)} ${y(bb - rad + q)} ${x(br - rad + q)} ${y(bb)} ${x(br - rad)} ${y(bb)} c " +
			"${x(bl + rad)} ${y(bb)} l ${x(bl + rad - q)} ${y(bb)} ${x(bl)} ${y(bb - rad + q)} ${x(bl)} ${y(bb - rad)} c " +
			"${x(bl)} ${y(bt + rad)} l ${x(bl)} ${y(bt + rad - q)} ${x(bl + rad - q)} ${y(bt)} ${x(bl + rad)} ${y(bt)} c h "
		when (st.box) {
			0, 3 -> sb.append("$fr $fg $fb rg ").append(rr()).append("B\n")
			2 -> sb.append("$fr $fg $fb rg ").append(rr()).append("f\n")
			else -> sb.append("3 w ${x(bl)} ${y(bt)} m ${x(bl)} ${y(bb)} l S ").append(f(lw)).append(" w\n")
		}

		// Text.
		sb.append("0.1 0.1 0.1 rg BT /Helv ${f(st.size)} Tf\n")
		var ly = bt + PAD + st.size * 0.85f
		for (line in shown(s.text, st.size, b.width() - PAD * 2)) {
			sb.append("1 0 0 1 ${x(bl + PAD + if (st.box == 1) 2f else 0f)} ${y(ly)} Tm ${pdfStr(line)} Tj\n")
			ly += st.size * 1.25f
		}
		sb.append("ET Q\n")

		val font = p.newDictionary()
		font.put("Type", p.newName("Font")); font.put("Subtype", p.newName("Type1"))
		font.put("BaseFont", p.newName("Helvetica")); font.put("Encoding", p.newName("WinAnsiEncoding"))
		val fonts = p.newDictionary(); fonts.put("Helv", font)
		val res = p.newDictionary(); res.put("Font", fonts)
		val buf = Buffer()
		buf.writeLine(sb.toString())
		// Set last so MuPDF keeps this look and the full area (update() works out a smaller one).
		a.setRect(Rect(r.left, r.top, r.right, r.bottom))
		a.setAppearance(Rect(0f, 0f, r.width(), r.height()), res, buf)
	}

	/* ---------- the text and style dialog ---------- */

	/** Asks for the text and style; [onOk] gets the text and the chosen style (also saved as the default). */
	fun dialog(act: Activity, title: String, text: String, style: Style, onOk: (String, Style) -> Unit) {
		val c = act
		val dp = c.resources.displayMetrics.density
		fun px(v: Float) = (v * dp).toInt()
		val s = style.copy()
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(px(20f), px(8f), px(20f), 0) }
		val edit = EditText(c).apply {
			setText(text); setSelection(text.length); minLines = 2
			inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
			hint = "Callout text"
		}
		box.addView(edit)

		fun chips(label: String, names: List<String>, get: () -> Int, set: (Int) -> Unit) {
			box.addView(TextView(c).apply { this.text = label; textSize = 12f; setTextColor(0xFF666666.toInt()); setPadding(0, px(12f), 0, px(4f)) })
			val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
			val views = ArrayList<TextView>()
			fun mark() = views.forEachIndexed { i, v ->
				val on = i == get()
				v.background = GradientDrawable().apply { cornerRadius = px(16f).toFloat(); setStroke(px(1f), if (on) s.color else 0xFFBBBBBB.toInt()); setColor(if (on) tint(s.color) else Color.TRANSPARENT) }
			}
			names.forEachIndexed { i, n ->
				val v = TextView(c).apply {
					this.text = n; textSize = 14f; gravity = Gravity.CENTER; setTextColor(0xFF222222.toInt())
					minHeight = px(40f); setPadding(px(14f), 0, px(14f), 0)
					setOnClickListener { set(i); mark() }
				}
				views.add(v)
				row.addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(40f)).apply { marginEnd = px(8f) })
			}
			mark()
			box.addView(row)
		}
		chips("Leader", listOf("Straight", "Elbow", "Curved"), { s.leader }, { s.leader = it })
		chips("Line", listOf("Normal", "Bold"), { s.line }, { s.line = it })
		chips("Box", listOf("Clean", "Minimal", "Tinted", "Bubble"), { s.box }, { s.box = it })

		box.addView(TextView(c).apply { this.text = "Colour"; textSize = 12f; setTextColor(0xFF666666.toInt()); setPadding(0, px(12f), 0, px(4f)) })
		val dots = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 0, 0, px(8f)) }
		val dotViews = ArrayList<View>()
		fun markDots() = dotViews.forEachIndexed { i, v ->
			v.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(COLORS[i]); if (COLORS[i] == s.color) setStroke(px(3f), 0xFF888888.toInt()) }
		}
		for (i in COLORS.indices) {
			val v = View(c).apply { setOnClickListener { s.color = COLORS[i]; markDots() } }
			dotViews.add(v)
			dots.addView(v, LinearLayout.LayoutParams(px(36f), px(36f)).apply { marginEnd = px(10f) })
		}
		markDots()
		box.addView(dots)

		val scroll = android.widget.ScrollView(c).apply { addView(box) }
		AlertDialog.Builder(c).setTitle(title).setView(scroll)
			.setPositiveButton("Done") { _, _ ->
				val t = edit.text.toString().trim()
				if (t.isNotEmpty()) { saveStyle(c, s); onOk(t, s) }
			}
			.setNegativeButton("Cancel", null)
			.show()
	}
}
