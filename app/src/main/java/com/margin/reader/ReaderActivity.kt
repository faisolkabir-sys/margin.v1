package com.margin.reader

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.PixelCopy
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.artifex.mupdf.fitz.PDFAnnotation
import com.margin.reader.PageScrollView.Tool

/**
 * Reading screen. Tabs (one engine per open PDF, at most [MAX_OPEN] kept open); a dock with
 * Contents · Highlighter · Pen · Note · More; a side panel with Contents · Notes · Pages · Search;
 * text selection with a dark action bar; notes, callouts, pen, undo. Changes are written into the PDF.
 */
class ReaderActivity : Activity(), PageScrollView.Listener, PageSlider.Listener {

	companion object {
		private const val REQ_SAVE_COPY = 21
		private const val REQ_OPEN = 22
		private const val REQ_EXPORT = 23
		private const val REQ_GALLERY = 24
		private const val REQ_CAMERA = 25
		private const val REQ_ATTACH = 26
		private const val REQ_NOTE_FILE = 27
		private const val REQ_FIND_LINK = 28
		private const val REQ_NB_PDF = 29
		private const val REQ_NB_PNG = 30
		private const val REQ_NB_TEXT = 32
		private const val REQ_NB_FOLDER = 33
		private const val MAX_OPEN = 4
		private const val MAX_TABS = 12
		private const val AUTOSAVE_LIMIT = 80L * 1024 * 1024
		private const val P_CONTENTS = 0
		private const val P_NOTES = 1
		private const val P_PAGES = 2
		private const val P_SEARCH = 3
	}

	/** One tab. */
	private inner class Doc(val uri: Uri) {
		var book: Book? = Store.findByUri(this@ReaderActivity, uri.toString())
		var engine: PdfEngine? = null
		var opened = false
		var error: String? = null
		var parked: PageScrollView.Parked? = null
		var noteCounts = IntArray(0)
		/** Colour of the first note on each page (slider marks). */
		var noteColours = IntArray(0)
		var totalNotes = -1
		var backgroundStarted = false
		var outline: List<PdfEngine.OItem>? = null
		val hits = ArrayList<PdfEngine.Hit>()
		var query = ""
		var token: PdfEngine.SearchToken? = null
		var notes: ArrayList<PdfEngine.NoteItem>? = null
		var notesDone = false
		var notesToken: PdfEngine.SearchToken? = null
		/** Outline entries opened in the Contents panel (by index). */
		val open = HashSet<Int>()
		var openSet = false
		val pageThumbs = object : android.util.LruCache<Int, Bitmap>(10 * 1024 * 1024) {
			override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
		}
		var thumbRevision = 0
		var saving = false
		var notebookId: String? = null
		/** A change came while a save was running: save again when it ends. */
		var saveAgain = false
		var compactSaveAgain = false
		val saveWaiters = ArrayList<(String?) -> Unit>()
		var savedOnce = false
		var saveProblemShown = false
		var lastUsed = 0L
		val autosave = Runnable { saveDoc(this) }
		val title: String get() = Files.prettyName(book?.name ?: (uri.lastPathSegment?.substringAfterLast('/') ?: "PDF"))
		val unsaved: Boolean get() = engine?.dirty == true || engine?.pendingEdits == true || saving
		val layout: Int get() = book?.layout?.takeIf { it >= 0 } ?: Store.defaultLayout(this@ReaderActivity)
	}

	/** What the text designer is writing. */
	private sealed class EditTarget {
		class HighlightNote(val page: Int, val quads: List<FloatArray>, val colour: Int, val type: Int) : EditTarget()
		class Existing(val page: Int, val an: PdfEngine.Annot) : EditTarget()
		class NewNote(val page: Int, val x: Float, val y: Float, val colour: Int) : EditTarget()
		class NewObj(val page: Int, val o: Obj) : EditTarget()
		class Reply(val page: Int, val parentId: Int) : EditTarget()
	}

	private val NOTE_ICONS = arrayOf("Note", "Comment", "Key", "Help", "Paragraph", "Insert")
	private val NOTE_ICON_RES = intArrayOf(R.drawable.ic_note, R.drawable.ic_n_comment, R.drawable.ic_n_key, R.drawable.ic_n_help, R.drawable.ic_n_para, R.drawable.ic_n_insert)
	private fun iconRes(name: String) = NOTE_ICON_RES[maxOf(0, NOTE_ICONS.indexOf(name))]
	/** Text colours always in the palette: black, grey, (the four colours), red, blue, green, purple. */
	private val TEXT_COLOURS = intArrayOf(Art.INK, 0xFF5B5953.toInt(), 0xFFD7263D.toInt(), 0xFF1E5EFF.toInt(), 0xFF2E9E5B.toInt(), 0xFF7C3AED.toInt())
	private val PT_SIZES = intArrayOf(6, 8, 9, 10, 11, 12, 14, 16, 18, 20, 24, 28, 36, 48, 72)
	private val STAMPS = listOf(
		Pair("IMPORTANT", 0xFFD7263D.toInt()), Pair("REVISE", 0xFFE07B39.toInt()), Pair("✓ DONE", 0xFF2E9E5B.toInt()),
		Pair("?", 0xFF1E5EFF.toInt()), Pair("★", 0xFFE0A800.toInt())
	)

	private val docs = ArrayList<Doc>()
	private var cur: Doc? = null
	private val main = Handler(Looper.getMainLooper())
	private var destroying = false
	private var pendingNotebookExport: java.io.File? = null
	private var notebookExportPreparing = false
	private var noteFilePickerOpen = false
	private var colours = Store.PRESETS[0].colours

	private lateinit var root: FrameLayout
	private lateinit var pages: PageScrollView
	/** The book's pages (pages is this, or the notebook's pages while the notebook is the active side). */
	private lateinit var mainPages: PageScrollView
	private lateinit var topWrap: LinearLayout
	private lateinit var bottomBar: LinearLayout
	private lateinit var titleView: TextView
	private lateinit var subView: TextView
	private lateinit var tabRow: LinearLayout
	private lateinit var tabScroll: HorizontalScrollView
	private lateinit var slider: PageSlider
	private lateinit var toolStrip: LinearLayout
	private lateinit var dock: LinearLayout
	private var dockTiles: List<Pair<String, LinearLayout>> = emptyList()
	private var dockIds: List<String> = emptyList()
	private lateinit var loading: LinearLayout
	private lateinit var loadingText: TextView
	private lateinit var loadingButton: TextView
	private lateinit var panel: LinearLayout
	private lateinit var panelBody: FrameLayout
	private lateinit var panelTabs: List<TextView>
	private lateinit var selBar: LinearLayout
	private lateinit var selScroll: HorizontalScrollView
	private lateinit var noteCard: LinearLayout
	private lateinit var editor: LinearLayout
	private lateinit var editorText: RichEdit
	private lateinit var undoBar: LinearLayout
	private lateinit var undoText: TextView
	private lateinit var undoAction: TextView

	private var barsShown = true
	private var panelTab = P_CONTENTS
	private var lastSideTab = P_CONTENTS
	private var searchBox: EditText? = null
	private var searchStatus: TextView? = null
	private var hitsAdapter: BaseAdapter? = null
	private var notesFilter = 0
	private var tagList: List<Store.Tag> = emptyList()
	private var notesAdapter: BaseAdapter? = null
	private var notesStatus: TextView? = null

	private var tool = Tool.NONE
	private var underlineMode = false
	private var editTarget: EditTarget? = null
	private var emptyPress: Triple<Int, Float, Float>? = null
	private var pendingImage: Bitmap? = null
	private var overlay: View? = null
	private val hideUndo = Runnable { undoBar.visibility = View.GONE }

	/* ---------- editor state (the text designer) ---------- */
	private lateinit var editorTitle: TextView
	private lateinit var editorTools: LinearLayout
	private lateinit var editorExtra: LinearLayout
	private lateinit var editorPics: LinearLayout
	private var edStyle = TextStyle()
	private var edIcon = "Note"
	private var edDesign = 0
	private var edSolid = false
	private val edNewPics = ArrayList<Bitmap>()
	private val edOldPics = ArrayList<Bitmap?>()
	private val edRemoved = HashSet<Int>()
	private var lastCapture: Bitmap? = null
	private var pendingPicture: ((Bitmap) -> Unit)? = null
	private var pendingAttach: Triple<Int, Float, Float>? = null
	private var cameraFile: java.io.File? = null
	private var cardKey = ""
	private var edCat = ""
	private var edNoteSize = 40
	private var edNoteColour = 0
	private var edLink: NoteLink? = null
	private var edLinkChanged = false
	private val edNewFiles = ArrayList<Pair<Uri, String>>()
	private val edOldFiles = ArrayList<String>()
	private val edRemovedFiles = HashSet<Int>()
	private var edShowMore = false
	private lateinit var editorLinks: LinearLayout
	private lateinit var editorButtons: LinearLayout
	/* The callout / text box being written on the page itself. */
	private lateinit var inlineText: RichEdit
	private var inline: Pair<Int, Obj>? = null
	private var inlineK = 1f
	private var inlineExisting = 0
	private var inlineMaxW = 200f
	private var keyboard = 0
	private var placeKind = ""
	/** Points → pixels in the note editor and the note card. */
	private val panelK: Float get() = Ui.dpf(this, 1f) * 1.4f

	/* ---------- start ---------- */

	override fun onCreate(saved: Bundle?) {
		super.onCreate(saved)
		pendingNotebookExport = saved?.getString("notebookExport")?.let { java.io.File(it) }?.takeIf {
			it.parentFile == cacheDir && it.name.startsWith("notebook-snapshot-") && it.isFile
		}
		colours = Store.colours(this)
		buildUi()
		val active = Store.activeTab(this)
		for (u in Store.tabs(this)) docs.add(Doc(Uri.parse(u)))
		val incoming = intent?.data
		when {
			incoming != null -> openTab(incoming)
			docs.isNotEmpty() -> activate(docs.firstOrNull { it.uri.toString() == active } ?: docs[0])
			else -> { finish(); return }
		}
		if (Store.keepScreenOn(this)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
		// The keyboard makes the screen shorter (panels, search and the editor stay above it), but the pages keep
		// their full height (see the layout listener), so they are not laid out and drawn again while typing.
		window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
	}

	override fun onNewIntent(i: Intent?) {
		super.onNewIntent(i)
		i?.data?.let { openTab(it) }
	}

	override fun onResume() {
		super.onResume()
		// Colours may have been changed in Settings.
		val c = Store.colours(this)
		if (!c.contentEquals(colours)) {
			colours = c
			if (tool != Tool.NONE) setTool(tool, keep = true)
			selBar.tag = null
			updateSelBar()
		}
		// The bottom bar may have been arranged in Settings.
		if (Store.mainBar(this) != dockIds) { buildDock(); fillToolStrip() }
		mainPages.marginHighlight = Store.marginHighlight(this)
		if (Store.sliderVertical(this) != slider.vertical) placeSlider()
		val floating = Store.notebookFloating(this)
		val typing = Store.directTyping(this)
		if (floating != defaultNoteFloat) { defaultNoteFloat = floating; noteFloat = floating }
		if (typing != defaultNoteTyping) { defaultNoteTyping = typing; noteTyping = typing }
		updateNotebookTyping()
		placeNotebookPane()
		mainPages.resumePreviews()
		if (notesOpen()) notePages.resumePreviews()
		if (Store.keepScreenOn(this)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
		else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
		mainPages.marginMarkers = barsShown && Store.marginMarkers(this)
		notePages.marginMarkers = Store.marginMarkers(this)
		mainPages.invalidate(); notePages.invalidate()
	}

	/* ---------- building the screen ---------- */

	private fun buildUi() {
		val c = this
		root = FrameLayout(c).apply { fitsSystemWindows = true; setBackgroundColor(Ui.GROUND) }

		pages = PageScrollView(c)
		mainPages = pages
		pages.listener = Router(pages)
		pages.onTouchStart = {
			focusPane(false)
			if (notesOpen() && noteFloat && Store.notebookAutoHide(this)) hideNotebook()
		}
		root.addView(pages, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
		pages.onFrame = { if (inline != null && pages === mainPages) layoutInline() }
		buildNotebookPane()

		// Text written straight onto the page (callouts, text boxes, typewriter text).
		inlineText = RichEdit(c).apply {
			background = null
			elevation = Ui.dpf(c, 3f)
			isCursorVisible = true
			gravity = Gravity.TOP or Gravity.START
			setLineSpacing(0f, 1.15f)
			includeFontPadding = false
			inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
			visibility = View.GONE
			onSel = { if (editor.visibility == View.VISIBLE) toolsIfChanged() }
			addTextChangedListener(object : android.text.TextWatcher {
				override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
				override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
				override fun afterTextChanged(s: android.text.Editable?) { inlineChanged() }
			})
		}
		root.addView(inlineText, FrameLayout.LayoutParams(Ui.dp(c, 100f), Ui.dp(c, 30f)))
		root.viewTreeObserver.addOnGlobalLayoutListener {
			val r = android.graphics.Rect()
			root.getWindowVisibleDisplayFrame(r)
			val kb = maxOf(0, root.rootView.height - r.bottom)
			val k = if (kb > root.rootView.height / 6) kb else 0
			val inner = root.height - root.paddingTop - root.paddingBottom
			if (k == 0 && inner > 0) {
				val lp = mainPages.layoutParams
				if (lp.height != inner) { lp.height = inner; mainPages.layoutParams = lp }
			}
			placeNotebookPane()
			if (k != keyboard) { keyboard = k; onKeyboard() }
			if (slider.vertical) sliderMargins()
		}

		// Top: [Library] title + "Page x of n · k notes" (tap: go to page) [Search] [Panel], then tabs.
		val top = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), 0)
			minimumHeight = Ui.dp(c, 54f)
		}
		top.addView(Ui.icon(c, R.drawable.ic_back) { goLibrary() })
		val titles = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			setPadding(Ui.dp(c, 6f), Ui.dp(c, 6f), Ui.dp(c, 6f), Ui.dp(c, 6f))
			background = Ui.ripple(null, Ui.dpf(c, 8f))
			isClickable = true
			setOnClickListener { goToDialog() }
		}
		titleView = Ui.text(c, "", 16f, Ui.INK, Ui.SANS_MEDIUM).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.MIDDLE }
		subView = Ui.text(c, "", 12.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 3f), 0, 0); setSingleLine() }
		titles.addView(titleView)
		titles.addView(subView)
		top.addView(titles, Ui.lp(0, Ui.WRAP, 1f))
		top.addView(Ui.icon(c, R.drawable.ic_layout) { layoutSheet() })
		top.addView(Ui.icon(c, R.drawable.ic_search) { togglePanel(P_SEARCH) })
		top.addView(Ui.icon(c, R.drawable.ic_panel) { if (panel.visibility == View.VISIBLE) closePanel() else openPanel(lastSideTab) })

		val tabs = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(Ui.GROUND) }
		tabRow = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM; setPadding(Ui.dp(c, 6f), Ui.dp(c, 4f), Ui.dp(c, 6f), 0) }
		tabScroll = HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(tabRow, ViewGroup.LayoutParams(Ui.WRAP, Ui.MATCH)) }
		tabs.addView(tabScroll, Ui.lp(0, Ui.dp(c, 40f), 1f))
		tabs.addView(Ui.icon(c, R.drawable.ic_plus, Ui.INK, 40f) { v -> plusMenu(v) })

		topWrap = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			setBackgroundColor(Ui.PANEL)
			addView(top, Ui.lp(Ui.MATCH, Ui.WRAP))
			addView(tabs, Ui.lp(Ui.MATCH, Ui.WRAP))
			addView(Ui.line(c))
		}
		root.addView(topWrap, Ui.flp(Ui.MATCH, Ui.WRAP, Gravity.TOP))

		// Bottom: slider, the tool strip (when a tool is on), the dock.
		bottomBar = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.PANEL) }
		bottomBar.addView(Ui.line(c))
		slider = PageSlider(c)
		slider.listener = this
		bottomBar.addView(slider, Ui.lp(Ui.MATCH, Ui.dp(c, 46f)))
		toolStrip = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; visibility = View.GONE; minimumHeight = Ui.dp(c, 48f) }
		bottomBar.addView(toolStrip, Ui.lp(Ui.MATCH, Ui.WRAP))
		dock = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(Ui.dp(c, 8f), 0, Ui.dp(c, 8f), Ui.dp(c, 4f)) }
		buildDock()
		bottomBar.addView(dock, Ui.lp(Ui.MATCH, Ui.WRAP))
		root.addView(bottomBar, Ui.flp(Ui.MATCH, Ui.WRAP, Gravity.BOTTOM))
		if (Store.sliderVertical(c)) root.post { placeSlider() }

		// Side panel.
		panel = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.PANEL); visibility = View.GONE; elevation = Ui.dpf(c, 2f); isClickable = true }
		val ptabs = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(c, 8f), 0, Ui.dp(c, 4f), 0); minimumHeight = Ui.dp(c, 52f) }
		panelTabs = listOf("Contents", "Notes", "Pages", "Search").mapIndexed { i, s -> panelTabView(s) { showPanelTab(i) } }
		for (t in panelTabs) ptabs.addView(t)
		ptabs.addView(View(c), Ui.lp(0, 1, 1f))
		ptabs.addView(Ui.icon(c, R.drawable.ic_close) { closePanel() })
		panel.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(ptabs) }, Ui.lp(Ui.MATCH, Ui.WRAP))
		panel.addView(Ui.line(c))
		panelBody = FrameLayout(c)
		panel.addView(panelBody, Ui.lp(Ui.MATCH, 0, 1f))
		root.addView(panel, Ui.flp(panelWidth(), Ui.MATCH, Gravity.END))

		loadingText = Ui.text(c, "Opening…", 14f, Ui.MUTED).apply { gravity = Gravity.CENTER; setPadding(Ui.dp(c, 24f), Ui.dp(c, 14f), Ui.dp(c, 24f), 0) }
		loadingButton = Ui.button(c, "Close this tab", true) { cur?.let { closeTab(it) } }.apply { visibility = View.GONE }
		loading = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			gravity = Gravity.CENTER
			addView(ProgressBar(c).apply { isIndeterminate = true })
			addView(loadingText)
			addView(loadingButton, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { topMargin = Ui.dp(c, 20f) })
		}
		root.addView(loading, Ui.flp(Ui.MATCH, Ui.WRAP, Gravity.CENTER))

		// Dark bar over a selection, and the note card under it.
		selBar = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 8f), 0, Ui.dp(c, 6f), 0)
			isClickable = true
		}
		selScroll = HorizontalScrollView(c).apply {
			isHorizontalScrollBarEnabled = false
			background = Ui.round(Ui.DARK_BAR, Ui.dpf(c, 22f))
			visibility = View.GONE
			elevation = Ui.dpf(c, 4f)
			addView(selBar, android.widget.FrameLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 46f)))
		}
		root.addView(selScroll, FrameLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 46f)))
		noteCard = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			background = Ui.ripple(Ui.round(Color.WHITE, Ui.dpf(c, 12f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 12f))
			setPadding(Ui.dp(c, 14f), Ui.dp(c, 10f), Ui.dp(c, 14f), Ui.dp(c, 10f))
			elevation = Ui.dpf(c, 3f)
			visibility = View.GONE
			isClickable = true
			setOnClickListener { val an = pages.selectedAnnot?.second; if (an != null && !an.isAttachment) editSelected() }
		}
		root.addView(noteCard, FrameLayout.LayoutParams(minOf(Ui.dp(c, 340f), (resources.displayMetrics.widthPixels * 0.9f).toInt()), Ui.WRAP))

		// The text designer sits above the keyboard.
		editorText = RichEdit(c).apply {
			onSel = { if (editor.visibility == View.VISIBLE && inline == null) toolsIfChanged() }
			minLines = 2
			maxLines = 7
			gravity = Gravity.TOP
			textSize = 16f
			background = Ui.round(Color.WHITE, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 12f), Ui.dp(c, 10f), Ui.dp(c, 12f), Ui.dp(c, 10f))
			inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
		}
		editorTitle = Ui.text(c, "Note", 13f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 2f), 0, 0, Ui.dp(c, 6f)) }
		editorTools = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		editorExtra = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		editorPics = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
		editorLinks = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		editor = LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			background = Ui.round(Ui.PANEL, Ui.dpf(c, 16f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 12f), Ui.dp(c, 10f), Ui.dp(c, 12f), Ui.dp(c, 10f))
			elevation = Ui.dpf(c, 6f)
			visibility = View.GONE
			isClickable = true
			addView(editorTitle)
			addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(editorTools) }, Ui.lp(Ui.MATCH, Ui.WRAP))
			addView(editorExtra, Ui.lp(Ui.MATCH, Ui.WRAP))
			addView(editorText, Ui.lp(Ui.MATCH, Ui.WRAP))
			addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(editorPics); setPadding(0, Ui.dp(c, 8f), 0, 0) }, Ui.lp(Ui.MATCH, Ui.WRAP))
			addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(editorLinks); setPadding(0, Ui.dp(c, 6f), 0, 0) }, Ui.lp(Ui.MATCH, Ui.WRAP))
			editorButtons = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END; setPadding(0, Ui.dp(c, 10f), 0, 0) }
			editorButtons.addView(Ui.button(c, "Cancel", false) { closeEditor(false) })
			editorButtons.addView(View(c), LinearLayout.LayoutParams(Ui.dp(c, 8f), 1))
			editorButtons.addView(Ui.button(c, "Done", true) { closeEditor(true) })
			addView(editorButtons)
		}
		root.addView(editor, FrameLayout.LayoutParams(minOf(Ui.dp(c, 600f), resources.displayMetrics.widthPixels - Ui.dp(c, 16f)), Ui.WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = Ui.dp(c, 8f) })

		// "Highlighted · Undo".
		undoText = Ui.text(c, "", 14f, Color.WHITE)
		undoAction = Ui.text(c, "Undo", 14f, 0xFF7FD8CF.toInt(), Ui.SANS_MEDIUM).apply {
			setPadding(Ui.dp(c, 18f), Ui.dp(c, 10f), Ui.dp(c, 6f), Ui.dp(c, 10f))
			isClickable = true
		}
		undoBar = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.round(Ui.DARK_BAR, Ui.dpf(c, 22f))
			setPadding(Ui.dp(c, 18f), 0, Ui.dp(c, 8f), 0)
			elevation = Ui.dpf(c, 4f)
			visibility = View.GONE
			addView(undoText)
			addView(undoAction)
		}
		root.addView(undoBar, FrameLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 44f), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))

		setContentView(root)
		window.statusBarColor = Ui.PANEL
	}

	private fun panelTabView(label: String, click: () -> Unit): TextView =
		Ui.text(this, label, 14.5f, Ui.MUTED, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER
			setPadding(Ui.dp(context, 9f), Ui.dp(context, 14f), Ui.dp(context, 9f), Ui.dp(context, 12f))
			background = Ui.ripple(null, Ui.dpf(context, 8f))
			isClickable = true
			setOnClickListener { click() }
		}

	private fun panelWidth() = minOf(Ui.dp(this, 380f), (resources.displayMetrics.widthPixels * 0.92f).toInt())

	/* ---------- tabs ---------- */

	private fun openTab(u: Uri) {
		val existing = docs.firstOrNull { it.uri == u }
		if (existing != null) { activate(existing); return }
		val meta = Files.meta(this, u)
		val key = Files.key(meta)
		val same = docs.firstOrNull { it.book?.key == key }
		if (same != null) { activate(same); return }
		if (docs.size >= MAX_TABS) {
			val old = docs.filter { it !== cur }.minByOrNull { it.lastUsed }
			if (old != null) closeTab(old, switch = false)
		}
		val d = Doc(u)
		val i = cur?.let { docs.indexOf(it) } ?: -1
		if (i >= 0) docs.add(i + 1, d) else docs.add(d)
		activate(d)
	}

	private fun activate(d: Doc) {
		if (d === noteDoc) return
		focusPane(false)
		if (cur === d && d.engine != null) return
		closePopup(); previewKey = null
		hideSelBar()
		closeEditor(true)
		val old = cur
		if (old != null && old !== d) {
			old.parked?.let { recycle(it) }
			old.parked = pages.park()
			old.token?.stopped = true
			old.notesToken?.stopped = true
			if (old.engine?.dirty == true) saveDoc(old)
		}
		cur = d
		d.lastUsed = System.currentTimeMillis()
		closeExtraEngines()
		val e = d.engine
		if (e == null) startOpen(d)
		else if (d.opened) showDoc(d)
		else showLoading(d)
		renderTabs()
		saveTabs()
		if (panel.visibility == View.VISIBLE) showPanelTab(panelTab)
	}

	private fun closeExtraEngines() {
		val open = docs.filter { it.engine != null && it !== cur }.sortedByDescending { it.lastUsed }
		for (d in open.drop(MAX_OPEN - 1)) shutDoc(d)
	}

	/** Saves (if needed) and closes a tab's engine; the tab itself stays. */
	private fun shutDoc(d: Doc) {
		val e = d.engine ?: return
		main.removeCallbacks(d.autosave)
		d.token?.stopped = true
		d.notesToken?.stopped = true
		if (d.opened && (e.dirty || e.pendingEdits || d.saving)) e.saveAndClose { err -> if (err != null) { e.log("Tab close save failed: $err"); e.close(); if (!destroying) toast("PDF save failed: $err") } }
		else e.close()
		d.engine = null
		d.opened = false
		d.backgroundStarted = false
		d.outline = null
		d.notes = null
		d.pageThumbs.evictAll()
		d.parked?.let { recycle(it) }
		d.parked = null
	}

	private fun closeTab(d: Doc, switch: Boolean = true) {
		val i = docs.indexOf(d)
		if (i < 0) return
		focusPane(false)
		d.book?.let { b -> if (d === cur && d.opened) b.page = pages.page; Store.put(this, b) }
		if (d === cur) { pages.clearAll(); cur = null; hideSelBar(); closeEditor(false) }
		shutDoc(d)
		docs.removeAt(i)
		if (docs.isEmpty()) { saveTabs(); goLibrary(); return }
		if (switch && cur == null) activate(docs[minOf(i, docs.size - 1)])
		else { renderTabs(); saveTabs() }
	}

	private fun closeAllTabs() {
		for (d in docs.toList()) closeTab(d, switch = false)
	}

	private var exiting = false

	/** Saves everything, waits until the files are written, then closes Margin completely. */
	private fun closeMargin() {
		if (noteDoc != null) {
			if (!notebookClosing) shutNotebook { noteBox.visibility = View.GONE; placeNotebookPane(); closeMargin() }
			return
		}
		val d = cur
		if (d != null && d.opened) d.book?.page = pages.page
		for (x in docs) x.book?.let { Store.put(this, it) }
		saveTabs()
		val dirty = docs.filter { it.engine != null && it.unsaved }
		if (dirty.isEmpty()) { exitNow(); return }
		val c = this
		val wait = AlertDialog.Builder(c, R.style.MarginDialog).setTitle("Saving…")
			.setMessage("Margin closes when your notes are written into the PDF" + (if (dirty.size > 1) "s" else "") + ".")
			.setCancelable(false).create()
		wait.show()
		var left = dirty.size
		var failure: String? = null
		for (x in dirty) {
			saveDoc(x,force = true) { err ->
				if (err != null) failure = err
				left--
				if (left == 0) {
					try { wait.dismiss() } catch (_: Throwable) { }
					if (failure == null) exitNow() else toast("Margin not closed: $failure")
				}
			}
		}

	}

	private fun exitNow() {
		if (exiting) return
		exiting = true
		for (x in docs) shutDoc(x)
		// Close the whole app: the Library (under this screen) closes the task.
		startActivity(Intent(this, LibraryActivity::class.java).putExtra(LibraryActivity.EXTRA_EXIT, true).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK))
		finish()
	}

	private fun recycle(p: PageScrollView.Parked) {
		for (b in p.thumbs.values) b.recycle()
		for (b in p.fulls.values) b.recycle()
	}

	private fun saveTabs() = Store.setTabs(this, docs.map { it.uri.toString() }, bookDoc()?.uri?.toString())

	private fun renderTabs() {
		val c = this
		tabRow.removeAllViews()
		for (d in docs) {
			val active = d === cur
			val chip = LinearLayout(c).apply {
				orientation = LinearLayout.HORIZONTAL
				gravity = Gravity.CENTER_VERTICAL
				setPadding(Ui.dp(c, 12f), 0, Ui.dp(c, 4f), 0)
				val r = Ui.dpf(c, 10f)
				background = if (active) Ui.round(Ui.PANEL, 0f).apply { cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) } else Ui.ripple(null, r)
				isClickable = true
				setOnClickListener { activate(d) }
				setOnLongClickListener { v -> tabMenu(v, d); true }
			}
			if (d.unsaved) chip.addView(View(c).apply { background = Ui.round(Ui.MARK, Ui.dpf(c, 3f)) },
				LinearLayout.LayoutParams(Ui.dp(c, 6f), Ui.dp(c, 6f)).apply { rightMargin = Ui.dp(c, 6f) })
			chip.addView(Ui.text(c, d.title, 13.5f, if (active) Ui.INK else Ui.MUTED, if (active) Ui.SANS_MEDIUM else Ui.SANS).apply {
				setSingleLine(); ellipsize = TextUtils.TruncateAt.END; maxWidth = Ui.dp(c, 190f)
			})
			chip.addView(ImageView(c).apply {
				setImageResource(R.drawable.ic_close_s)
				imageTintList = ColorStateList.valueOf(if (active) Ui.INK else Ui.MUTED)
				scaleType = ImageView.ScaleType.CENTER
				background = Ui.ripple(null, Ui.dpf(c, 14f))
				setOnClickListener { closeTab(d) }
			}, LinearLayout.LayoutParams(Ui.dp(c, 28f), Ui.dp(c, 28f)).apply { leftMargin = Ui.dp(c, 2f) })
			tabRow.addView(chip, LinearLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 36f)).apply { rightMargin = Ui.dp(c, 2f) })
			if (active) chip.post { tabScroll.requestChildRectangleOnScreen(tabRow, android.graphics.Rect(chip.left, 0, chip.right, chip.height), false) }
		}
	}

	private fun tabMenu(anchor: View, d: Doc) {
		val m = PopupMenu(this, anchor)
		m.menu.add(0, 1, 0, "Close")
		if (docs.size > 1) m.menu.add(0, 2, 1, "Close other tabs")
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				1 -> closeTab(d)
				2 -> { activate(d); for (o in docs.filter { it !== d }) closeTab(o, switch = false) }
			}
			true
		}
		m.show()
	}

	private fun plusMenu(anchor: View) {
		val m = PopupMenu(this, anchor)
		m.menu.add(0, 1, 0, "Open PDF…")
		m.menu.add(0, 2, 1, "From the Library")
		val recent = Store.recent(this).filter { b -> docs.none { it.uri.toString() == b.uri || it.book?.key == b.key } }.take(6)
		for ((k, b) in recent.withIndex()) m.menu.add(1, 10 + k, 2 + k, Files.prettyName(b.name))
		m.setOnMenuItemClickListener { item ->
			when {
				item.itemId == 1 -> pickPdf()
				item.itemId == 2 -> goLibrary()
				item.itemId >= 10 -> openTab(Uri.parse(recent[item.itemId - 10].uri))
			}
			true
		}
		m.show()
	}

	private fun pickPdf() {
		val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
			.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
		try { startActivityForResult(i, REQ_OPEN) } catch (t: Throwable) { toast("No file picker on this device") }
	}

	private var popupBox: FrameLayout? = null
	private var previewKey: String? = null
	private var previewGeneration = 0
	private fun closePopup() {
		previewGeneration++
		popupBox?.let { root.removeView(it) }; popupBox = null
	}

	/* ---------- opening a tab's PDF ---------- */

	private fun startOpen(d: Doc) {
		val u = d.uri
		Files.keepAccess(this, u)
		val meta = Files.meta(this, u)
		val key = Files.key(meta)
		val b = Store.find(this, key) ?: Store.findByUri(this, u.toString()) ?: Book(key, u.toString(), meta.name, meta.size)
		b.key = key; b.uri = u.toString(); b.name = meta.name; b.size = meta.size
		b.opened = System.currentTimeMillis()
		Store.put(this, b)
		d.book = b
		d.error = null
		val e = PdfEngine(applicationContext)
		d.engine = e
		e.log("file: " + meta.name + ", " + (if (meta.size >= 0) (meta.size / 1024).toString() + " KB" else "size unknown"))
		showLoading(d)
		renderTabs()
		e.open(u) { r -> onOpened(d, e, r, false) }
	}

	private fun onOpened(d: Doc, e: PdfEngine, r: PdfEngine.OpenResult, retry: Boolean) {
		if (d.engine !== e) return
		if (r.needsPassword) {
			Sheets.askPassword(this, retry, { pw -> e.authenticate(pw) { r2 -> onOpened(d, e, r2, true) } }, { closeTab(d) })
			return
		}
		if (!r.ok) {
			d.error = r.error ?: "unknown error"
			if (d === cur) showLoading(d)
			return
		}
		d.opened = true
		val b = d.book ?: return
		b.pages = r.pages
		if (b.page >= r.pages) b.page = 0
		if (notesActive && d === mainCur) focusPane(false)
		val thumb = Store.thumb(this, b.key)
		if (!thumb.exists()) e.saveThumb(thumb, 300)
		if (d === cur) showDoc(d)
		if (r.repaired) autoRepair(d)
	}

	private fun showLoading(d: Doc) {
		pages.clearAll()
		titleView.text = d.title
		loading.visibility = View.VISIBLE
		val err = d.error
		loading.getChildAt(0).visibility = if (err == null) View.VISIBLE else View.GONE
		loadingButton.visibility = if (err == null) View.GONE else View.VISIBLE
		loadingText.text = if (err == null) "Opening…" else
			"Margin can't open this file.\n\n$err\n\nIf it was opened before, Android may no longer allow access to it. Open it again with Open PDF."
		subView.text = if (err == null) "Opening…" else "Could not open"
	}

	private fun showDoc(d: Doc) {
		val e = d.engine ?: return
		val b = d.book ?: return
		titleView.text = d.title
		pages.setPageColour(colourOf(d))
		applyColourToBars()
		slider.count = e.pageCount
		slider.page = b.page
		slider.setMarks(sliderMarks(d))
		slider.setHits(sliderHits(d))
		val parked = d.parked
		d.parked = null
		pages.show(e, b.page, 0f, parked, d.layout, b.crop, b.evenCrop, cropSet(b), b.oddManualCrop, b.evenManualCrop)
		e.setDrawFilter(0, emptySet()) { changed -> if (changed && cur === d) pages.redrawAll() }
		if (tool != Tool.NONE) setTool(tool, keep = true)
		loadMarks()
		loading.visibility = if ((parked != null && parked.fulls.isNotEmpty()) || d.backgroundStarted) View.GONE else View.VISIBLE
		loading.getChildAt(0).visibility = View.VISIBLE
		loadingButton.visibility = View.GONE
		loadingText.text = "Opening…"
		updateSub()
	}

	private fun colourOf(d: Doc?) = d?.book?.colour?.takeIf { it >= 0 } ?: Store.defaultColour(this)

	/** A damaged PDF (MuPDF repaired it while opening): write the repaired file back once, quietly. */
	private fun autoRepair(d: Doc) {
		val e = d.engine ?: return
		val size = d.book?.size ?: -1L
		if (!e.isPdf || size < 0 || size > 200L * 1024 * 1024) { if (d === cur) repairedNotice(); return }
		e.repairSave { err ->
			if (err == null) { toast("This PDF was damaged — Margin fixed it"); renderTabs(); if (d === cur) updateSub() }
			else if (d === cur) repairedNotice()
		}
	}

	private fun repairedNotice() {
		AlertDialog.Builder(this, R.style.MarginDialog)
			.setTitle("This PDF was damaged")
			.setMessage("MuPDF repaired it while opening, which is why it was slow. Save a repaired copy? The copy opens quickly next time, and notes save into it quickly.")
			.setPositiveButton("Save copy") { _, _ -> saveCopy() }
			.setNegativeButton("Not now", null)
			.show()
	}

	private fun saveCopy() {
		val name = Files.prettyName(cur?.book?.name ?: "Document") + " (copy).pdf"
		val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf").putExtra(Intent.EXTRA_TITLE, name)
		try { startActivityForResult(i, REQ_SAVE_COPY) } catch (t: Throwable) { toast("No app can save files here") }
	}

	private fun exportNotesPdf() {
		val d = cur ?: return
		if (d.noteCounts.none { it > 0 }) { toast("This PDF has no notes yet"); return }
		val name = d.title + " (notes).pdf"
		val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf").putExtra(Intent.EXTRA_TITLE, name)
		try { startActivityForResult(i, REQ_EXPORT) } catch (t: Throwable) { toast("No app can save files here") }
	}

	override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
		super.onActivityResult(requestCode, resultCode, data)
		if (requestCode == REQ_NOTE_FILE) noteFilePickerOpen = false
		if (resultCode != RESULT_OK) {
			if (requestCode == REQ_GALLERY || requestCode == REQ_CAMERA) pendingPicture = null
			if (requestCode == REQ_NB_PDF) { pendingNotebookExport?.delete(); pendingNotebookExport = null }
			return
		}
		if (requestCode == REQ_NB_FOLDER) {
			val uri=data?.data ?: return
			try {
				Notebooks.setPublicFolder(this,uri)
				val ids = Store.notebooks(this).map { it.id }
				val context = applicationContext
				val activeId = noteDoc?.notebookId
				noteDoc?.let { saveDoc(it, force = true) }
				Notebooks.syncClosed(context,ids.filter { it != activeId }) { error ->
					main.post { if (!destroying && !isFinishing) toast(if (error == null) "Closed notebooks copied" else "Folder sync failed: $error") }
				}
			} catch (t: Throwable) { toast("Folder access failed: ${t.message}") }
			return
		}
		if (requestCode == REQ_NB_PDF || requestCode == REQ_NB_PNG || requestCode == REQ_NB_TEXT) { data?.data?.let { notebookSaved(requestCode, it) }; return }
		if (requestCode == REQ_CAMERA) {
			val f = cameraFile
			val done = pendingPicture
			pendingPicture = null
			val bm = if (f != null && f.exists()) Art.load(this, Uri.fromFile(f)) else null
			if (bm != null && done != null) done(bm) else toast("No photo was taken")
			return
		}
		val u = data?.data ?: return
		when (requestCode) {
			REQ_FIND_LINK -> {
				val l = pendingLink ?: return
				pendingLink = null
				Files.keepAccess(this, u)
				val meta = Files.meta(this, u)
				val key = Files.key(meta)
				val b = Store.find(this, key) ?: Book(key, u.toString(), meta.name, meta.size)
				b.uri = u.toString(); b.page = l.page
				Store.put(this, b)
				openTab(u)
			}
			REQ_NOTE_FILE -> {
				if (editor.visibility != View.VISIBLE) return
				edNewFiles.add(Pair(u, Files.meta(this, u).name))
				fillEditorAttach()
			}
			REQ_GALLERY -> {
				val done = pendingPicture
				pendingPicture = null
				val bm = Art.load(this, u)
				if (bm != null && done != null) done(bm) else toast("Could not read that picture")
			}
			REQ_ATTACH -> {
				val d = cur ?: return
				val at = pendingAttach ?: return
				pendingAttach = null
				toast("Attaching…")
				d.engine?.addAttachment(at.first, at.second, at.third, u, colourFor("note")) { list, id -> edited(d, at.first, list, "File attached", null, id) }
			}
			REQ_SAVE_COPY -> {
				val e = cur?.engine ?: return
				toast("Saving…")
				e.saveCopy(u) { err -> toast(if (err == null) "Copy saved" else "Could not save: $err") }
			}
			REQ_EXPORT -> {
				val d = cur ?: return
				val e = d.engine ?: return
				val list = d.noteCounts.indices.filter { d.noteCounts[it] > 0 }
				toast("Making the PDF…")
				e.exportPages(list, u) { err -> toast(if (err == null) "Saved: " + list.size + " pages with notes" else "Could not save: $err") }
			}
			REQ_OPEN -> { Files.keepAccess(this, u); openTab(u) }
		}
	}

	override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
		super.onRequestPermissionsResult(requestCode, permissions, grantResults)
		if (requestCode == Images.REQ_STORAGE) {
			val bm = pendingImage
			pendingImage = null
			if (bm != null && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) Images.saveToGallery(this, bm)
			else if (bm != null) toast("Margin needs storage permission to save pictures")
		}
	}

	/* ---------- saving ---------- */

	private fun markDirty(d: Doc) {
		renderTabs()
		updateSub()
		main.removeCallbacks(d.autosave)
		val size = d.book?.size ?: -1L
		if (d.saving) d.saveAgain = true
		if (d === noteDoc && notebookClosing) return
		val isNotebook = d.notebookId != null
		if ((isNotebook || Store.autoSave(this)) && (isNotebook || size in 0..AUTOSAVE_LIMIT)) {
			if (d.saving) d.saveAgain = true else main.postDelayed(d.autosave, if (isNotebook) 1200L else 2500L)
		}
	}

	/** A forced save is a worker-queue barrier: it follows edits already posted even if dirty is not
	 * visible on the main thread yet. Requests arriving during an in-flight save share one next pass. */
	private fun saveDoc(d: Doc, force: Boolean = false, compact: Boolean = false, done: ((String?) -> Unit)? = null) {
		val e = d.engine ?: run { done?.invoke("Document closed"); return }
		main.removeCallbacks(d.autosave)
		if (done != null) d.saveWaiters.add(done)
		d.compactSaveAgain = d.compactSaveAgain || compact
		if (d.saving) { d.saveAgain = true; return }
		if (!force && !e.dirty && !e.pendingEdits && done == null) return
		d.saving = true
		if (!destroying && d === cur) updateSub()
		fun finish(err: String?) {
			d.saving = false; d.saveAgain = false; d.compactSaveAgain = false
			val waiters = d.saveWaiters.toList(); d.saveWaiters.clear()
			if (err == null) { d.savedOnce = true; d.saveProblemShown = false }
			if (!destroying) {
				if (err != null && !d.saveProblemShown) {
					d.saveProblemShown = true
					if (d.notebookId != null) { if (waiters.isEmpty()) toast("Notebook not saved: $err") }
					else saveProblem(d,err)
				}
				renderTabs(); if (d === cur) updateSub()
			}
			waiters.forEach { it(err) }
		}
		fun drain() {
			if (d.engine !== e || e.closed) { finish("Document closed"); return }
			if (e.pendingEdits) { main.postDelayed({ drain() },20L); return }
			d.saveAgain = false
			val compactPass = d.compactSaveAgain; d.compactSaveAgain = false
			e.save(false,compactPass) { err ->
				if (destroying) return@save
				if (err != null) { finish(err); return@save }
				if (d.saveAgain || e.dirty || e.pendingEdits || d.compactSaveAgain) { drain(); return@save }
				val id = d.notebookId
				if (id != null && Notebooks.hasPublicFolder(applicationContext)) {
					e.snapshotSaved { snapshot, error ->
						if (destroying) { snapshot?.delete(); return@snapshotSaved }
						if (d.saveAgain || e.dirty || e.pendingEdits || d.compactSaveAgain) {
							snapshot?.delete(); drain()
						} else {
							if (snapshot != null) syncNotebookPublic(id,snapshot)
							else if (!destroying) toast("Notebook saved locally; folder snapshot failed: $error")
							finish(null)
						}
					}
				} else finish(null)
			}
		}
		drain()
	}

	private fun saveProblem(d: Doc, err: String) {
		AlertDialog.Builder(this, R.style.MarginDialog)
			.setTitle("Can't save into “" + d.title + "”")
			.setMessage("Android didn't let Margin write to this file ($err).\n\nIf you opened it with an older version of Margin, open it again with Open PDF (that gives permission to save). Or save your notes in a copy.")
			.setPositiveButton("Save a copy") { _, _ -> if (d === cur) saveCopy() }
			.setNegativeButton("Later", null)
			.show()
	}

	/* ---------- PageScrollView.Listener ---------- */

	/** Passes on what a page view reports, only while it is the active one (the book or the notebook). */
	private inner class Router(val v: PageScrollView) : PageScrollView.Listener {
		private val on: Boolean get() = pages === v
		override fun onPageChanged(page: Int) { if (on) this@ReaderActivity.onPageChanged(page) else if (v === notePages) noteNb?.page = page }
		override fun onTap() { if (on) this@ReaderActivity.onTap() }
		override fun onUserScroll() { if (on) this@ReaderActivity.onUserScroll() }
		override fun onFirstPageShown() { if (v === mainPages) { if (on) this@ReaderActivity.onFirstPageShown() else loading.visibility = View.GONE } }
		override fun onLink(link: PdfEngine.PLink) { if (on) this@ReaderActivity.onLink(link) }
		override fun onSelectionChanged() { if (on) this@ReaderActivity.onSelectionChanged() }
		override fun onHighlighterDone(page: Int, quads: List<FloatArray>) { if (on) this@ReaderActivity.onHighlighterDone(page, quads) }
		override fun onStroke(page: Int, stroke: FloatArray, highlighter: Boolean) { if (on) this@ReaderActivity.onStroke(page, stroke, highlighter) }
		override fun onShape(page: Int, kind: Int, x0: Float, y0: Float, x1: Float, y1: Float) { if (on) this@ReaderActivity.onShape(page, kind, x0, y0, x1, y1) }
		override fun onErase(page: Int, ids: List<Int>) { if (on) this@ReaderActivity.onErase(page, ids) }
		override fun onErasePartial(page: Int, path: FloatArray, radius: Float) { if (on) this@ReaderActivity.onErasePartial(page, path, radius) }
		override fun onOpenPicture(page: Int, an: PdfEngine.Annot) { if (on) this@ReaderActivity.onOpenPicture(page, an) }
		override fun onWidget(page: Int, w: PdfEngine.Widget) { if (on) this@ReaderActivity.onWidget(page, w) }
		override fun onPlaceNote(page: Int, x: Float, y: Float) { if (on) this@ReaderActivity.onPlaceNote(page, x, y) }
		override fun onLongPressEmpty(page: Int, x: Float, y: Float) { if (on) this@ReaderActivity.onLongPressEmpty(page, x, y) }
		override fun onMoveAnnot(page: Int, id: Int, dx: Float, dy: Float) { if (on) this@ReaderActivity.onMoveAnnot(page, id, dx, dy) }
		override fun onObjChange(page: Int, id: Int, o: Obj) { if (on) this@ReaderActivity.onObjChange(page, id, o) }
		override fun onPlace(page: Int, x0: Float, y0: Float, x1: Float, y1: Float, dragged: Boolean) { if (on) this@ReaderActivity.onPlace(page, x0, y0, x1, y1, dragged) }
		override fun onResize(page: Int, id: Int, from: RectF, to: RectF) { if (on) this@ReaderActivity.onResize(page, id, from, to) }
		override fun onEditSelected() { if (on) this@ReaderActivity.onEditSelected() }
		override fun onCalloutChange(page: Int, id: Int, sh: Callout.Shape) { if (on) this@ReaderActivity.calloutChanged(page, id, sh) }
	}

	override fun onPageChanged(page: Int) {
		slider.page = page
		cur?.book?.page = page
		updateSub()
	}

	override fun onTap() {
		if (editor.visibility == View.VISIBLE) { if (inline != null) closeEditor(true); return }
		if (notePop != null) { pages.clearSelection(); return }
		if (popupBox != null) { closePopup(); return }
		if (emptyPress != null) { emptyPress = null; hideSelBar(); return }
		if (panel.visibility == View.VISIBLE && !isWide()) { closePanel(); return }
		showBars(!barsShown)
	}

	override fun onUserScroll() {
		if (barsShown && Store.hideBars(this) && panel.visibility != View.VISIBLE && tool == Tool.NONE &&
			pages.selection == null && pages.selectedAnnot == null && editor.visibility != View.VISIBLE) showBars(false)
		if (emptyPress != null) { emptyPress = null; updateSelBar() }
	}

	override fun onFirstPageShown() {
		loading.visibility = View.GONE
		val d = cur ?: return
		val e = d.engine ?: return
		if (d.backgroundStarted) return
		d.backgroundStarted = true
		e.measurePages { if (cur === d) pages.sizesChanged() }
		if (e.isPdf) rescanNotes(d)
	}

	private fun rescanNotes(d: Doc) {
		val e = d.engine ?: return
		d.noteCounts = IntArray(e.pageCount)
		d.noteColours = IntArray(e.pageCount)
		e.scanNotes { from, counts, cols ->
			for (k in counts.indices) if (from + k < d.noteCounts.size) { d.noteCounts[from + k] = counts[k]; d.noteColours[from + k] = cols[k] }
			noteCountsChanged(d)
		}
	}

	/** Slider marks: each page with notes, in the colour of its first note. */
	private fun sliderMarks(d: Doc): IntArray {
		val n = d.noteCounts.size
		return IntArray(n) { if (d.noteCounts[it] > 0) (d.noteColours.getOrNull(it)?.takeIf { c -> c != 0 } ?: Ui.MARK) else 0 }
	}

	/** Slider dots: pages where the current search found something. */
	private fun sliderHits(d: Doc): BooleanArray {
		val n = d.engine?.pageCount ?: 0
		val a = BooleanArray(n)
		for (h in d.hits) if (h.page in 0 until n) a[h.page] = true
		return a
	}

	private fun noteCountsChanged(d: Doc) {
		d.totalNotes = d.noteCounts.sum()
		d.book?.notes = d.totalNotes
		if (d === cur) {
			slider.setMarks(sliderMarks(d))
			updateSub()
		}
	}

	override fun onLink(link: PdfEngine.PLink) {
		val u = link.uri
		if (u != null) {
			try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) } catch (t: Throwable) { toast("No app can open $u") }
		} else if (link.page >= 0) pages.goToPage(link.page)
	}

	override fun onSelectionChanged() {
		// Tapping something else while writing on the page keeps what was written.
		if (inline != null && editor.visibility == View.VISIBLE && (pages.selection != null || pages.selectedAnnot != null)) closeEditor(true)
		emptyPress = null
		updateSelBar()
		updateAnnotationPreview()
	}

	override fun onHighlighterDone(page: Int, quads: List<FloatArray>) {
		val d = cur ?: return
		val e = d.engine ?: return
		val type = markType(Store.markKind(this))
		e.addMarkup(page, type, quads, colourFor("highlighter"), null, null, emptyList()) { list, _ -> edited(d, page, list, markLabel(type)) }
	}

	override fun onStroke(page: Int, stroke: FloatArray, highlighter: Boolean) {
		val d = cur ?: return
		if (highlighter) d.engine?.addInk(page, stroke, colourFor("hpen"), 12f, 0.35f) { list, _ -> edited(d, page, list, null) }
		else d.engine?.addInk(page, stroke, colourFor("pen"), if (Store.penWide(this)) 4f else 1.5f, 1f) { list, _ -> edited(d, page, list, null) }
	}

	override fun onShape(page: Int, kind: Int, x0: Float, y0: Float, x1: Float, y1: Float) {
		val d = cur ?: return
		d.engine?.addShape(page, kind, x0, y0, x1, y1, colourFor("pen"), if (Store.penWide(this)) 3f else 1.5f) { list, _ -> edited(d, page, list, "Shape added") }
	}

	override fun onErase(page: Int, ids: List<Int>) {
		val d = cur ?: return
		d.engine?.deleteAnnots(page, ids) { list, _ -> edited(d, page, list, "Erased") }
	}

	override fun onErasePartial(page: Int, path: FloatArray, radius: Float) {
		val d = cur ?: return
		d.engine?.eraseInk(page, path, radius) { list, _ -> edited(d, page, list, "Erased") }
	}

	override fun onPlaceNote(page: Int, x: Float, y: Float) {
		openEditor(EditTarget.NewNote(page, x - 10f, y - 10f, colourFor("note")), "")
	}

	override fun onLongPressEmpty(page: Int, x: Float, y: Float) {
		if (cur?.engine?.isPdf != true) return
		emptyPress = Triple(page, x, y)
		updateSelBar()
	}

	override fun onMoveAnnot(page: Int, id: Int, dx: Float, dy: Float) {
		val d = cur ?: return
		d.engine?.moveAnnot(page, id, dx, dy) { list, nid -> edited(d, page, list, "Moved", { n -> if (n != 0 && n != id) pages.selectAnnotById(page, n) }, nid) }
	}

	override fun onObjChange(page: Int, id: Int, o: Obj) {
		val d = cur ?: return
		if (o.kind == Obj.STAMP) Store.setStampH(this, o.box.height())
		d.engine?.updateObj(page, id, o) { list, nid -> edited(d, page, list, null, { n -> if (n != 0 && n != id) pages.selectAnnotById(page, n) }, nid) }
	}

	override fun onOpenPicture(page: Int, an: PdfEngine.Annot) = openPictures(page, an.id, 0)

	/** Filling in a form field. */
	override fun onWidget(page: Int, w: PdfEngine.Widget) {
		val d = cur ?: return
		val e = d.engine ?: return
		val done: (List<PdfEngine.Annot>?, Int) -> Unit = { list, _ -> edited(d, page, list, "Filled in") }
		when (w.type) {
			com.artifex.mupdf.fitz.PDFWidget.TYPE_CHECKBOX, com.artifex.mupdf.fitz.PDFWidget.TYPE_RADIOBUTTON -> e.setWidget(page, w.id, null, done)
			com.artifex.mupdf.fitz.PDFWidget.TYPE_COMBOBOX, com.artifex.mupdf.fitz.PDFWidget.TYPE_LISTBOX -> {
				if (w.options.isEmpty()) return
				AlertDialog.Builder(this, R.style.MarginDialog).setTitle(w.name.ifEmpty { "Choose" })
					.setSingleChoiceItems(w.options, w.options.indexOf(w.value)) { dlg, which -> dlg.dismiss(); e.setWidget(page, w.id, w.options[which], done) }
					.setNegativeButton("Cancel", null).show()
			}
			else -> {
				val c = this
				val et = EditText(c).apply {
					setText(w.value)
					setSelection(text.length)
					if (w.multiline) { minLines = 3; gravity = Gravity.TOP } else setSingleLine()
				}
				val pad = FrameLayout(c).apply { setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0); addView(et) }
				val dlg = AlertDialog.Builder(c, R.style.MarginDialog).setTitle(w.name.ifEmpty { "Fill in" }).setView(pad)
					.setPositiveButton("OK") { _, _ -> e.setWidget(page, w.id, et.text.toString(), done) }
					.setNegativeButton("Cancel", null).create()
				dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
				dlg.show()
			}
		}
	}

	private fun markType(k: Int) = when (k) {
		1 -> PDFAnnotation.TYPE_UNDERLINE
		2 -> PDFAnnotation.TYPE_STRIKE_OUT
		3 -> PDFAnnotation.TYPE_SQUIGGLY
		else -> PDFAnnotation.TYPE_HIGHLIGHT
	}

	private fun markLabel(type: Int) = when (type) {
		PDFAnnotation.TYPE_UNDERLINE -> "Underlined"
		PDFAnnotation.TYPE_STRIKE_OUT -> "Struck out"
		PDFAnnotation.TYPE_SQUIGGLY -> "Squiggled"
		else -> "Highlighted"
	}

	/** After any edit: redraw the page, mark unsaved, update counts and the Notes panel, offer Undo. */
	private fun edited(d: Doc, page: Int, list: List<PdfEngine.Annot>?, label: String?, then: ((Int) -> Unit)? = null, newId: Int = 0) {
		if (destroying) return
		if (list == null) { toast("That didn't work. More → Open log has details."); return }
		val view = when { d === noteDoc -> notePages; d === bookDoc() -> mainPages; else -> null }
		view?.pageEdited(page, list)
		d.thumbRevision++; d.pageThumbs.remove(page)
		markDirty(d)
		d.notes = null
		if (d === cur && panel.visibility == View.VISIBLE && panelTab in setOf(P_NOTES, P_PAGES)) showPanelTab(panelTab)
		d.engine?.notesOnPage(page) { c ->
			if (page < d.noteCounts.size) {
				d.noteCounts[page] = c
				if (page < d.noteColours.size) d.noteColours[page] = list.firstOrNull { !it.hidden && it.type != PDFAnnotation.TYPE_LINK && it.type != PDFAnnotation.TYPE_POPUP }?.color ?: 0
				noteCountsChanged(d)
			}
		}
		// Undo works on the active side: something added to the other side just says so.
		if (label != null) { if (d === cur) showUndo(label, false) else toast(label) }
		then?.invoke(newId)
	}

	/* ---------- undo ---------- */

	private fun showUndo(label: String, redo: Boolean) {
		undoText.text = label
		undoAction.text = if (redo) "Redo" else "Undo"
		undoAction.setOnClickListener { undo(redo) }
		undoBar.visibility = View.VISIBLE
		undoBar.translationY = -(if (barsShown) bottomBar.height.toFloat() else 0f) - Ui.dpf(this, 10f)
		main.removeCallbacks(hideUndo)
		main.postDelayed(hideUndo, 4500)
	}

	private fun undo(redo: Boolean) {
		val d = cur ?: return
		val e = d.engine ?: return
		undoBar.visibility = View.GONE
		pages.clearSelection()
		e.undo(redo) { ok ->
			if (!ok) { toast(if (redo) "Nothing to redo" else "Nothing to undo"); return@undo }
			if (d === cur) pages.refreshAll()
			d.thumbRevision++; d.pageThumbs.evictAll()
			markDirty(d)
			d.notes = null
			rescanNotes(d)
			if (d === cur && panel.visibility == View.VISIBLE && panelTab == P_NOTES) showPanelTab(P_NOTES)
			showUndo(if (redo) "Redone" else "Undone", !redo)
		}
	}

	/* ---------- tools ---------- */

	private fun togglePageBookmark(page: Int) {
		val b = bookDoc()?.book ?: return
		toast(if (Store.toggleBookmark(this, b.key, page)) "Page bookmarked" else "Bookmark removed")
	}

	private fun showBookmarks() {
		val b = bookDoc()?.book ?: return
		val list = Store.bookmarkedPages(this, b.key).filter { it in 0 until b.pages }.sorted()
		if (list.isEmpty()) { toast("No bookmarked pages"); return }
		AlertDialog.Builder(this, R.style.MarginDialog).setTitle("Bookmarks")
			.setItems(list.map { "Page " + (it + 1) }.toTypedArray()) { _, i -> focusPane(false); mainPages.goToPage(list[i]) }.show()
	}

	private fun colourFor(tool: String) = colours[Store.toolColour(this, tool)]

	private fun toolKey(t: Tool) = when (t) { Tool.HIGHLIGHTER -> "highlighter"; Tool.NOTE -> "note"; Tool.HPEN -> "hpen"; else -> "pen" }

	private fun setTool(t: Tool, keep: Boolean = false) {
		if (!keep && t != Tool.NONE && cur?.engine?.isPdf != true) { toast("Notes can only be added to PDF files"); return }
		tool = t
		pages.clearSelection()
		pages.shapeKind = Store.shapeKind(this)
		pages.eraserPartial = Store.eraserPartial(this)
		val width = when (t) { Tool.HPEN -> 12f; Tool.SHAPE -> if (Store.penWide(this)) 3f else 1.5f; else -> if (Store.penWide(this)) 4f else 1.5f }
		pages.setTool(t, colourFor(toolKey(t)), width)
		pages.marginHighlight = pages === mainPages && Store.marginHighlight(this)
		pages.placeKind = placeKind
		markDock()
		fillToolStrip()
		if (t != Tool.NONE) showBars(true)
	}

	/* ---------- the bottom bar (arranged in Settings) ---------- */

	private fun buildDock() {
		val c = this
		dockIds = Store.mainBar(c)
		dock.removeAllViews()
		val list = ArrayList<Pair<String, LinearLayout>>()
		for (id in dockIds) list.add(Pair(id, Ui.tile(c, Store.itemIcon(id), Store.itemLabel(id)) { v -> runItem(id, v) }))
		list.add(Pair("more", Ui.tile(c, R.drawable.ic_more, "More") { moreSheet() }))
		dockTiles = list
		for ((_, t) in list) dock.addView(t, Ui.lp(0, Ui.WRAP, 1f))
		markDock()
	}

	private fun penFamily(t: Tool) = t in setOf(Tool.PEN, Tool.HPEN, Tool.SHAPE, Tool.ERASER)

	private fun markDock() {
		for ((id, tile) in dockTiles) {
			val on = when (id) {
				"highlighter" -> tool == Tool.HIGHLIGHTER
				"gesture" -> tool == Tool.SELECT
				"pen" -> penFamily(tool)
				"note" -> tool == Tool.NOTE
				else -> tool == Tool.PLACE && placeKind == id
			}
			tile.background = if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(this, 10f)) else Ui.ripple(null, Ui.dpf(this, 10f))
		}
	}

	/** Runs a bar / More item. Things that go somewhere on the page wait for a tap there. */
	private fun runItem(id: String, anchor: View?) {
		when (id) {
			"contents" -> togglePanel(lastSideTab)
			"highlighter" -> setTool(if (tool == Tool.HIGHLIGHTER) Tool.NONE else Tool.HIGHLIGHTER)
			"pen" -> setTool(if (penFamily(tool)) Tool.NONE else Tool.PEN)
			"note" -> setTool(if (tool == Tool.NOTE) Tool.NONE else Tool.NOTE)
			"callout" -> {
				if (pages.selection != null) createCalloutFromSelection()
				else {
					placeKind = "callout"
					setTool(if (tool == Tool.PLACE && placeKind == "callout") Tool.NONE else Tool.PLACE)
					if (tool == Tool.PLACE) toast("Drag from the passage to where the callout box should sit")
				}
			}
			"textbox", "typewriter", "picture", "stamp", "file" -> {
				if (tool == Tool.PLACE && placeKind == id) { setTool(Tool.NONE); return }
				placeKind = id
				setTool(Tool.PLACE)
			}
			"capture" -> capture()
			"gesture" -> setTool(if (tool == Tool.SELECT) Tool.NONE else Tool.SELECT)
			"notebook" -> toggleNotebook()
			"goto" -> goToDialog()
			"search" -> togglePanel(P_SEARCH)
			"undo" -> undo(false)
		}
	}

	/** A tap while placing. */
	override fun onPlace(page: Int, x0: Float, y0: Float, x1: Float, y1: Float, dragged: Boolean) {
		val kind = placeKind
		if (kind == "callout") { newCallout(page, x0, y0, x1, y1, dragged); return }
		val anchor: View = bottomBar
		setTool(Tool.NONE)
		when (kind) {
			"textbox" -> newObj(page, Obj.TEXTBOX, RectF(x0, y0, x0 + 120f, y0 + 20f), Float.NaN, Float.NaN)
			"typewriter" -> newObj(page, Obj.TYPEWRITER, RectF(x0, y0 - 8f, x0 + 120f, y0 + 8f), Float.NaN, Float.NaN)
			"picture" -> pictureSource(anchor) { bm -> addPictureAt(page, x0, y0, bm) }
			"stamp" -> stampMenu(anchor, page, x0, y0)
			"file" -> { pendingAttach = Triple(page, x0, y0); pickAttachment() }
		}
	}

	override fun onEditSelected() = editSelected()

	/** A new callout: pressed on the word (x0, y0), lifted where the box goes (x1, y1). A tap alone does nothing. */
	private fun newCallout(page: Int, x0: Float, y0: Float, x1: Float, y1: Float, dragged: Boolean) {
		if (!dragged || Math.hypot((x1 - x0).toDouble(), (y1 - y0).toDouble()) < 12.0) { toast("Drag from the word to where the box goes"); return }
		setTool(Tool.NONE)
		Callout.dialog(this, "New callout", "", Callout.lastStyle(this)) { text, st ->
			val d = cur ?: return@dialog
			val e = d.engine ?: return@dialog
			val tip = PointF(x0, y0)
			val area = RectF(0f, 0f, e.widths.getOrElse(page) { 612f }, e.heights.getOrElse(page) { 792f })
			val sh = Callout.Shape(tip, Callout.boxFor(tip, x1, y1, text, st.size, area), text, st)
			e.addCallout(page, sh) { list, id -> edited(d, page, list, "Callout added", newId = id) }
		}
	}

	/** Creates a highlighted passage with a linked, compact callout note. */
	private fun createCalloutFromSelection() {
		val sel = pages.selection ?: return
		val quads = pages.selectionQuads()
		if (quads.isEmpty()) return
		val page = sel.page
		val text = pages.selectionText()
		val q = quads.last()
		val x = maxOf(q[2], q[6])
		val y = (q[1] + q[5]) / 2f
		val d = cur ?: return
		val e = d.engine ?: return
		val area = RectF(0f, 0f, e.widths.getOrElse(page) { 612f }, e.heights.getOrElse(page) { 792f })
		pages.clearSelection()
		Callout.dialog(this, "Note on highlighted text", "", Callout.lastStyle(this)) { note, style ->
			val tip = PointF(x, y)
			val markerLeft = (x + 28f).coerceAtMost(area.right - 22f)
			val markerTop = (y - 9f).coerceIn(area.top + 4f, area.bottom - 22f)
			val sh = Callout.Shape(tip, RectF(markerLeft, markerTop, markerLeft + 18f, markerTop + 18f), note, style)
			sh.anchorId = -1 // The engine replaces this with the new highlight annotation id.
			e.addMarkupCallout(page, quads, colourFor("highlighter"), sh) { list, id ->
				edited(d, page, list, "Highlight note added", newId = id)
			}
		}
	}

	/** A callout pointing at (x, y), its box in the margin beside it (from a text selection). */
	private fun calloutAt(page: Int, x: Float, y: Float) {
		Callout.dialog(this, "New callout", "", Callout.lastStyle(this)) { text, st ->
			val d = cur ?: return@dialog
			val e = d.engine ?: return@dialog
			val area = RectF(0f, 0f, e.widths.getOrElse(page) { 612f }, e.heights.getOrElse(page) { 792f })
			val tip = PointF(x, y)
			val sh = Callout.Shape(tip, Callout.boxFor(tip, minOf(x + 36f, area.right - 24f), y - 24f, text, st.size, area), text, st)
			e.addCallout(page, sh) { list, id -> edited(d, page, list, "Callout added", newId = id) }
		}
	}

	/** Shows the selected sticky note on the page as a callout. */
	private fun noteAsCallout() {
		val (p, an) = pages.selectedAnnot ?: return
		val d = cur ?: return
		val e = d.engine ?: return
		val st = Callout.lastStyle(this)
		val area = RectF(0f, 0f, e.widths.getOrElse(p) { 612f }, e.heights.getOrElse(p) { 792f })
		val tip = PointF(an.rect.left, an.rect.top)
		val text = an.contents.ifEmpty { " " }
		val sh = Callout.Shape(tip, Callout.boxFor(tip, minOf(tip.x + 36f, area.right - 24f), tip.y, text, st.size, area), text, st)
		pages.clearSelection()
		e.noteToNewCallout(p, an.id, sh) { list, id -> edited(d, p, list, "Shown on page", newId = id) }
	}

	private fun calloutBackToNote() {
		val (p, an) = pages.selectedAnnot ?: return
		val d = cur ?: return
		pages.clearSelection()
		d.engine?.calloutToNote(p, an.id) { list, id -> edited(d, p, list, "Back to note", newId = id) }
	}

	/** A new colour for the selected callout (its look is redrawn, not MuPDF's). */
	private fun calloutRecolour(col: Int) {
		val (p, an) = pages.selectedAnnot ?: return
		val sh = Callout.parse(an.co, an.contents) ?: return
		sh.style.color = col or 0xFF000000.toInt()
		calloutChanged(p, an.id, sh)
	}

	/** Lock and Back to note, from the callout's popover. */
	private fun calloutMore(v: View) {
		val an = pages.selectedAnnot?.second ?: return
		val locked = Callout.parse(an.co, an.contents)?.style?.locked == true
		val m = android.widget.PopupMenu(this, v)
		m.menu.add(0, 1, 0, if (locked) "Unlock" else "Lock")
		if ((Callout.parse(an.co, an.contents)?.anchorId ?: 0) <= 0) m.menu.add(0, 2, 1, "Back to note")
		m.setOnMenuItemClickListener { item -> closeNotePopover(); if (item.itemId == 1) toggleCalloutLock() else calloutBackToNote(); true }
		m.show()
	}

	private fun toggleCalloutLock() {
		val (p, an) = pages.selectedAnnot ?: return
		val sh = Callout.parse(an.co, an.contents) ?: return
		sh.style.locked = !sh.style.locked
		calloutChanged(p, an.id, sh)
	}

	/** Saves a callout after a drag or a lock change, and keeps it selected. */
	private fun calloutChanged(page: Int, id: Int, sh: Callout.Shape) {
		val d = cur ?: return
		d.engine?.updateCallout(page, id, sh) { list, nid -> edited(d, page, list, null, { pages.selectAnnotById(page, nid) }, nid) }
	}

	/** Changes a callout's text or style; its tip and box corner stay put. */
	private fun editCallout(page: Int, an: PdfEngine.Annot) {
		val old = Callout.parse(an.co, an.contents) ?: return
		Callout.dialog(this, "Edit callout", old.text, old.style) { text, st ->
			val d = cur ?: return@dialog
			val e = d.engine ?: return@dialog
			val area = RectF(0f, 0f, e.widths.getOrElse(page) { 612f }, e.heights.getOrElse(page) { 792f })
			st.locked = old.style.locked
			val box = if (old.anchorId > 0) RectF(old.box.left, old.box.top, old.box.left + 18f, old.box.top + 18f)
				else Callout.refit(old.box, text, st.size, area)
			val sh = Callout.Shape(old.tip, box, text, st, old.k1, old.k2, old.anchorId)
			e.updateCallout(page, an.id, sh) { list, id -> edited(d, page, list, "Callout changed", newId = id) }
		}
	}

	override fun onResize(page: Int, id: Int, from: RectF, to: RectF) {
		val d = cur ?: return
		d.engine?.resizeAnnot(page, id, from, to) { list, _ -> edited(d, page, list, "Resized", { pages.selectAnnotById(page, id) }) }
	}

	/** Tells the engine what to leave out when drawing: the object being written. */
	private fun applyFilter(then: (() -> Unit)? = null) {
		val d = cur ?: return
		val e = d.engine ?: return
		val skip = if (inlineExisting != 0) setOf(inlineExisting) else emptySet()
		e.setDrawFilter(0, skip) { changed -> if (cur === d) { if (changed) pages.redrawAll(); then?.invoke() } }
	}

	private fun sep(): View = View(this).apply { setBackgroundColor(Ui.LINE); layoutParams = LinearLayout.LayoutParams(1, Ui.dp(context, 24f)).apply { setMargins(Ui.dp(context, 8f), 0, Ui.dp(context, 8f), 0) } }

	private fun colourDots(row: LinearLayout, key: String, enabled: Boolean) {
		val c = this
		val sel = Store.toolColour(c, key)
		for (i in 0..3) {
			row.addView(View(c).apply {
				val on = i == sel && enabled
				background = Ui.ripple(Ui.round(colours[i], Ui.dpf(c, 13f), Ui.dp(c, if (on) 3f else 1f), if (on) Ui.INK else Ui.LINE), Ui.dpf(c, 13f))
				alpha = if (enabled) 1f else 0.4f
				isClickable = true
				setOnClickListener {
					Store.setToolColour(c, key, i)
					if (tool == Tool.ERASER) tool = Tool.PEN
					setTool(tool, keep = true)
				}
			}, LinearLayout.LayoutParams(Ui.dp(c, 26f), Ui.dp(c, 26f)).apply { setMargins(Ui.dp(c, 6f), 0, Ui.dp(c, 6f), 0) })
		}
	}

	private fun fillToolStrip() {
		val c = this
		toolStrip.removeAllViews()
		if (tool == Tool.NONE) { toolStrip.visibility = View.GONE; return }
		toolStrip.visibility = View.VISIBLE
		val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(c, 8f), 0, Ui.dp(c, 8f), 0) }
		when (tool) {
			Tool.NOTE -> {
				row.addView(Ui.text(c, "Tap the page where the note goes", 13f, Ui.MUTED).apply { setPadding(0, 0, Ui.dp(c, 12f), 0) })
				colourDots(row, "note", true)
			}
			Tool.PLACE -> {
				val hint = when (placeKind) {
					"picture" -> "Tap where the picture goes"
					"stamp" -> "Tap where the stamp goes"
					"file" -> "Tap where the file goes"
					"callout" -> "Press the word, then drag to where the box goes"
					else -> "Tap where the text goes"
				}
				row.addView(Ui.text(c, hint, 13f, Ui.MUTED).apply { setPadding(0, 0, Ui.dp(c, 12f), 0) })
				if (placeKind == "textbox") colourDots(row, "note", true)
			}
			Tool.SELECT -> {
				row.addView(Ui.text(c, "Drag under text to select", 13f, Ui.MUTED))
			}
			Tool.HIGHLIGHTER -> {
				colourDots(row, "highlighter", true)
				row.addView(sep())
				val k = Store.markKind(c)
				for ((i, lbl) in listOf("H", "U", "S", "~").withIndex()) row.addView(stripText(lbl, k == i) { Store.setMarkKind(c, i); fillToolStrip() })
			}
			else -> {
				// Pen · Highlighter pen · Shapes · Eraser
				row.addView(stripIcon(R.drawable.ic_pen, tool == Tool.PEN) { setTool(Tool.PEN, keep = true) })
				row.addView(stripIcon(R.drawable.ic_hpen, tool == Tool.HPEN) { setTool(Tool.HPEN, keep = true) })
				row.addView(stripIcon(R.drawable.ic_shapes, tool == Tool.SHAPE) { setTool(Tool.SHAPE, keep = true) })
				row.addView(stripIcon(R.drawable.ic_eraser, tool == Tool.ERASER) { setTool(Tool.ERASER, keep = true) })
				row.addView(sep())
				if (tool != Tool.ERASER) colourDots(row, if (tool == Tool.HPEN) "hpen" else "pen", true)
				row.addView(sep())
				when (tool) {
					Tool.SHAPE -> {
						val sk = Store.shapeKind(c)
						for ((i, ic) in listOf(R.drawable.ic_rect, R.drawable.ic_oval, R.drawable.ic_line, R.drawable.ic_arrow).withIndex())
							row.addView(stripIcon(ic, sk == i) { Store.setShapeKind(c, i); setTool(Tool.SHAPE, keep = true) })
						row.addView(stripText(if (Store.penWide(c)) "Thick" else "Thin", false) { Store.setPenWide(c, !Store.penWide(c)); setTool(Tool.SHAPE, keep = true) })
					}
					Tool.ERASER -> {
						val part = Store.eraserPartial(c)
						row.addView(stripText("Whole", !part) { Store.setEraserPartial(c, false); setTool(Tool.ERASER, keep = true) })
						row.addView(stripText("Partial", part) { Store.setEraserPartial(c, true); setTool(Tool.ERASER, keep = true) })
					}
					Tool.PEN -> {
						val wide = Store.penWide(c)
						row.addView(stripText("Thin", !wide) { Store.setPenWide(c, false); setTool(Tool.PEN, keep = true) })
						row.addView(stripText("Thick", wide) { Store.setPenWide(c, true); setTool(Tool.PEN, keep = true) })
					}
					else -> { }
				}
				// Saved styles: tap to use, long-press to delete, + to save the current one.
				if (tool == Tool.PEN || tool == Tool.HPEN) {
					row.addView(sep())
					val styles = Store.penStyles(c)
					for (st in styles) row.addView(styleChip(st, styles))
					row.addView(stripText("+", false) {
						val ns = Store.PenStyle(if (tool == Tool.HPEN) 1 else 0, Store.toolColour(c, if (tool == Tool.HPEN) "hpen" else "pen"), Store.penWide(c))
						val l = Store.penStyles(c)
						if (l.none { it.kind == ns.kind && it.colour == ns.colour && it.wide == ns.wide }) { l.add(ns); Store.setPenStyles(c, l.takeLast(6)); toast("Style saved") }
						fillToolStrip()
					})
				}
				row.addView(sep())
				if ("undo" !in dockIds) row.addView(stripIcon(R.drawable.ic_undo, false) { undo(false) })
			}
		}
		row.addView(stripIcon(R.drawable.ic_close, false) { setTool(Tool.NONE) })
		toolStrip.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(row) }, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP))
	}

	private fun styleChip(st: Store.PenStyle, all: MutableList<Store.PenStyle>): View {
		val c = this
		return LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER
			background = Ui.ripple(Ui.round(Color.TRANSPARENT, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 14f))
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 6f), Ui.dp(c, 10f), Ui.dp(c, 6f))
			val col = colours[st.colour.coerceIn(0, 3)]
			val h = if (st.kind == 1) Ui.dp(c, 8f) else if (st.wide) Ui.dp(c, 5f) else Ui.dp(c, 2f)
			addView(View(c).apply { background = Ui.round(if (st.kind == 1) (col and 0x00FFFFFF) or 0x66000000 else col, Ui.dpf(c, 2f)) }, LinearLayout.LayoutParams(Ui.dp(c, 22f), h))
			isClickable = true
			setOnClickListener {
				Store.setToolColour(c, if (st.kind == 1) "hpen" else "pen", st.colour)
				Store.setPenWide(c, st.wide)
				setTool(if (st.kind == 1) Tool.HPEN else Tool.PEN, keep = true)
			}
			setOnLongClickListener { all.remove(st); Store.setPenStyles(c, all); fillToolStrip(); toast("Style removed"); true }
			layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { setMargins(Ui.dp(c, 3f), 0, Ui.dp(c, 3f), 0) }
		}
	}

	private fun stripText(s: String, on: Boolean, click: () -> Unit): View =
		Ui.text(this, s, 14f, if (on) Ui.ACCENT else Ui.INK, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER
			when (s) {
				"U" -> paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
				"S" -> paintFlags = paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
				"H" -> { setBackgroundColor(0); }
			}
			setPadding(Ui.dp(context, 12f), Ui.dp(context, 10f), Ui.dp(context, 12f), Ui.dp(context, 10f))
			background = if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(context, 10f)) else Ui.ripple(null, Ui.dpf(context, 10f))
			isClickable = true
			setOnClickListener { click() }
		}

	private fun stripIcon(res: Int, on: Boolean, click: () -> Unit): View = ImageView(this).apply {
		setImageResource(res)
		imageTintList = ColorStateList.valueOf(if (on) Ui.ACCENT else Ui.INK)
		scaleType = ImageView.ScaleType.CENTER
		background = if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(context, 10f)) else Ui.ripple(null, Ui.dpf(context, 20f))
		layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 42f), Ui.dp(context, 42f))
		isClickable = true
		setOnClickListener { click() }
	}

	/* ---------- the selection bar and the note card ---------- */

	private fun hideSelBar() { selScroll.visibility = View.GONE; noteCard.visibility = View.GONE; closeNotePopover() }

	/* ---------- the note popover (sticky notes and text boxes) ---------- */

	private var notePop: NotePopover? = null
	private var notePopKey: String? = null
	private fun closeNotePopover() { notePop?.dismiss(); notePop = null; notePopKey = null }

	private fun popBounds(): android.graphics.Rect {
		val m = Ui.dp(this, 8f)
		val top = (if (barsShown) topWrap.bottom else 0) + m
		val bottom = root.height - (if (barsShown) bottomBar.height else 0) - m
		return android.graphics.Rect(m, top, maxOf(m + 1, root.width - m), maxOf(top + 1, bottom))
	}

	/** One popover in place of the action bar and note card: text, pictures, colours and actions together. */
	private fun showNotePopover(p: Int, an: PdfEngine.Annot, r: RectF) {
		val c = this
		val replies = pages.annotsOf(p).filter { it.replyTo == an.id }
		val key = "${cur?.uri}:$p:${an.id}:${an.text.hashCode()}:${an.pics}:${replies.size}:${an.style?.json() ?: ""}:${an.obj?.style?.json() ?: ""}:${an.files.size}:${an.link?.json() ?: ""}"
		notePop?.let { if (key == notePopKey) { it.markColour(an.color); it.reanchor(r); return } }
		closeNotePopover()
		val isBox = an.obj?.kind == Obj.TEXTBOX
		val isCo = an.co.isNotEmpty() || an.isCallout
		val hasMore = an.pics > 0 || an.files.isNotEmpty() || an.link != null
		val body = if (an.text.isBlank() && hasMore) null else Ui.text(c, "", 15f).also {
			if (an.text.isBlank()) { it.text = "Empty note — tap to write"; it.setTextColor(Ui.MUTED) } else styledText(it, an.text, an.obj?.style ?: an.style)
		}
		val extras = ArrayList<View>()
		if (an.files.isNotEmpty() || an.link != null) {
			val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
			for ((k, f) in an.files.withIndex()) row.addView(cardChip(R.drawable.ic_attach, f) { openNoteFile(p, an.id, k) })
			an.link?.let { l -> row.addView(cardChip(R.drawable.ic_link, l.chip(cur?.book?.key)) { openLink(l) }) }
			extras += HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(row) }
		}
		for (rp in replies) extras += Ui.text(c, "↳ " + rp.contents, 13.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 6f), 0, 0) }
		val pop = NotePopover(root, if (isCo) "Note / Comment" else if (isBox) "Text box" else "Note", body, extras, colours, an.color, an.pics,
			NotePopover.Actions(
				edit = { editSelected() },
				share = { Images.shareText(c, an.text, "Share note") },
				delete = { deleteSelected() },
				close = { pages.clearSelection() },
				colour = { i, col -> if (isCo) calloutRecolour(col) else { if (isBox) Store.setToolColour(c, "note", i); recolour(col) } },
				same = { a, b -> sameColour(a, b) },
				reply = if (an.isNote) ({ replySelected() }) else null,
				more = if (isBox) ({ v: View -> objMore(v) }) else if (isCo) ({ v: View -> calloutMore(v) }) else null,
				shareImage = { Images.share(c, it) },
				copyImage = { Images.copy(c, it) },
				saveImage = { savePicture(it) },
				release = { list -> list.forEach { if (!it.isRecycled && it !== pendingImage) it.recycle() } }),
			{ popBounds() })
		notePop = pop; notePopKey = key
		pop.show(r)
		if (an.pics > 0) cur?.engine?.loadPictures(p, an.id) { list -> pop.setImages(list.mapNotNull { Art.decode(it, 2400) }) }
	}

	private fun updateSelBar() {
		if (editor.visibility == View.VISIBLE) { hideSelBar(); return }
		val sel = pages.selection
		val sa = pages.selectedAnnot
		val ep = emptyPress
		if ((sel == null && sa == null && ep == null) || pages.isDraggingSelection) { hideSelBar(); return }
		val r: RectF = if (ep != null) {
			val (x, y) = pages.lastTouch()
			RectF(x - 1f, y - 1f, x + 1f, y + 1f)
		} else pages.selectionRect() ?: run { hideSelBar(); return }
		val longCallout = sa != null && sa.second.co.isNotEmpty() && Callout.parse(sa.second.co, sa.second.contents)?.let { Callout.isCut(it) } == true
		if (ep == null && sel == null && sa != null && (sa.second.isNote || sa.second.obj?.kind == Obj.TEXTBOX || sa.second.co.isNotEmpty() || sa.second.isCallout || (sa.second.isMarkup && sa.second.contents.isNotBlank()) || longCallout)) {
			selScroll.visibility = View.GONE; noteCard.visibility = View.GONE
			showNotePopover(sa.first, sa.second, r); return
		}
		closeNotePopover()
		val kind = when {
			ep != null -> "e"
			sel != null -> "t"
			else -> "a" + sa!!.second.id + ":" + sa.second.color + ":" + sa.second.type + ":" + sa.second.text.hashCode() + ":" + sa.second.pics + ":" + (sa.second.obj?.json() ?: "") + ":" + sa.second.files.size + ":" + (sa.second.link != null)
		}
		if (selBar.tag != kind || selScroll.visibility != View.VISIBLE) {
			selBar.tag = kind
			fillSelBar(sel != null, sa?.second, ep != null)
			selScroll.scrollTo(0, 0)
		}
		selScroll.visibility = View.VISIBLE
		showBars(true)
		selBar.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
		val w = minOf(selBar.measuredWidth, maxOf(1, root.width - Ui.dp(this, 16f)))
		if (selScroll.layoutParams.width != w) { selScroll.layoutParams = selScroll.layoutParams.apply { width = w } }
		val h = Ui.dp(this, 46f)
		val m = Ui.dpf(this, 8f)
		val topLimit = (if (barsShown) topWrap.bottom.toFloat() else 0f) + m
		val bottomLimit = root.height - (if (barsShown) bottomBar.height.toFloat() else 0f) - m
		var y = r.top - h - Ui.dpf(this, 14f)
		var below = false
		if (y < topLimit) { y = r.bottom + Ui.dpf(this, 30f); below = true }
		if (y + h > bottomLimit) y = maxOf(topLimit, minOf(r.centerY(), bottomLimit - h))
		val x = (r.centerX() - w / 2f).coerceIn(m, maxOf(m, root.width - w - m))
		selScroll.translationX = x
		selScroll.translationY = y
		// The note card: a note's text, its pictures and replies, under the bar.
		val an = sa?.second
		val p = sa?.first ?: -1
		val replies = if (an != null) pages.annotsOf(p).filter { it.replyTo == an.id } else emptyList()
		val extra = an != null && (an.pics > 0 || an.files.isNotEmpty() || an.link != null)
		val showCard = an != null && !((an.isNote || an.obj?.kind == Obj.TEXTBOX) && (an.pics > 0 || an.link != null)) && (an.isNote || an.isAttachment || (an.isMarkup && (an.contents.isNotBlank() || extra)) || replies.isNotEmpty() || (an.obj?.isText == true && an.files.isNotEmpty()))
		if (showCard && an != null) {
			val key = p.toString() + ":" + an.id + ":" + an.text.hashCode() + ":" + an.pics + ":" + replies.size + ":" + (an.style?.json() ?: "") + ":" + an.files.size + ":" + (an.link?.json() ?: "")
			if (key != cardKey || noteCard.visibility != View.VISIBLE) { cardKey = key; fillNoteCard(p, an, replies) }
			noteCard.visibility = View.VISIBLE
			noteCard.measure(View.MeasureSpec.makeMeasureSpec(noteCard.layoutParams.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
			val cw = noteCard.measuredWidth
			val ch = noteCard.measuredHeight
			val cx = (r.centerX() - cw / 2f).coerceIn(m, maxOf(m, root.width - cw - m))
			var cy = if (below) y + h + Ui.dpf(this, 8f) else r.bottom + Ui.dpf(this, 12f)
			if (cy + ch > bottomLimit) cy = maxOf(topLimit, y - ch - Ui.dpf(this, 8f))
			noteCard.translationX = cx
			noteCard.translationY = cy
		} else noteCard.visibility = View.GONE
	}

	/** A note's text with its style (sizes in points shown at [panelK]). */
	private fun styledText(tv: TextView, text: String, st: TextStyle?) {
		val s = st ?: TextStyle()
		tv.setTextColor(s.color)
		tv.setTypeface(Typeface.SANS_SERIF, (if (s.bold) Typeface.BOLD else 0) or (if (s.italic) Typeface.ITALIC else 0))
		tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, s.pt * panelK)
		tv.text = s.spanned(text, panelK)
	}

	private fun cardChip(icon: Int, label: String, click: () -> Unit): View {
		val c = this
		return LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.ripple(Ui.round(Ui.GROUND, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 14f))
			setPadding(Ui.dp(c, 8f), Ui.dp(c, 4f), Ui.dp(c, 10f), Ui.dp(c, 4f))
			addView(ImageView(c).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(Ui.ACCENT) }, LinearLayout.LayoutParams(Ui.dp(c, 16f), Ui.dp(c, 16f)).apply { rightMargin = Ui.dp(c, 5f) })
			addView(Ui.text(c, label, 13f, Ui.ACCENT).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.END; maxWidth = Ui.dp(c, 220f) })
			isClickable = true
			setOnClickListener { click() }
			layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 6f); topMargin = Ui.dp(c, 8f) }
		}
	}

	private fun fillNoteCard(p: Int, an: PdfEngine.Annot, replies: List<PdfEngine.Annot>) {
		val c = this
		noteCard.removeAllViews()
		val tv = Ui.text(c, "", 15f).apply { maxLines = 8; ellipsize = TextUtils.TruncateAt.END }
		if (an.isAttachment) {
			tv.text = "📎 " + an.fileName.ifEmpty { an.contents.ifEmpty { "Attached file" } }
		} else {
			val t = an.text.ifBlank { if (an.pics > 0 || an.files.isNotEmpty() || an.link != null) "" else "Empty note — tap to write" }
			styledText(tv, t, an.obj?.style ?: an.style)
		}
		if (tv.text.isNotEmpty()) noteCard.addView(tv)
		if (an.pics > 0 && !an.isPicture) {
			val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, Ui.dp(c, 8f), 0, 0) }
			noteCard.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(row) })
			val e = cur?.engine
			e?.loadPictures(p, an.id) { list ->
				for ((k, bytes) in list.withIndex()) {
					val bm = Art.decode(bytes, 240) ?: continue
					row.addView(ImageView(c).apply {
						setImageBitmap(bm)
						scaleType = ImageView.ScaleType.CENTER_CROP
						background = Ui.round(Ui.GROUND, Ui.dpf(c, 6f))
						clipToOutline = true
						setOnClickListener { openPictures(p, an.id, k) }
					}, LinearLayout.LayoutParams(Ui.dp(c, 64f), Ui.dp(c, 64f)).apply { rightMargin = Ui.dp(c, 6f) })
				}
				updateSelBar()
			}
		}
		// Files kept in the note, and where it links to.
		if (an.files.isNotEmpty() || an.link != null) {
			val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
			for ((k, f) in an.files.withIndex()) row.addView(cardChip(R.drawable.ic_attach, f) { openNoteFile(p, an.id, k) })
			an.link?.let { l -> row.addView(cardChip(R.drawable.ic_link, l.chip(cur?.book?.key)) { openLink(l) }) }
			noteCard.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(row) })
		}
		for (r in replies) noteCard.addView(Ui.text(c, "↳ " + r.contents, 13.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 6f), 0, 0); maxLines = 4 })
	}

	/** The long-press menu on an empty place: Note · Text box · … (arranged in Settings). */
	private fun emptyAction(id: String, v: View?) {
		val ep = emptyPress ?: return
		val (p, x, y) = ep
		fun go(f: () -> Unit) { emptyPress = null; hideSelBar(); f() }
		when (id) {
			"note" -> go { openEditor(EditTarget.NewNote(p, x - 10f, y - 10f, colourFor("note")), "") }
			"textbox" -> go { newObj(p, Obj.TEXTBOX, RectF(x, y, x + 120f, y + 20f), Float.NaN, Float.NaN) }
			"typewriter" -> go { newObj(p, Obj.TYPEWRITER, RectF(x, y - 8f, x + 120f, y + 8f), Float.NaN, Float.NaN) }
			"picture" -> pictureSource(v ?: selBar) { bm -> go { addPictureAt(p, x, y, bm) } }
			"file" -> go { pendingAttach = Triple(p, x, y); pickAttachment() }
			"stamp" -> stampMenu(v ?: selBar, p, x, y)
			"copylink" -> go { copyLink(p, y) }
			"capture" -> go { val (sx, sy) = pages.lastTouch(); capture(RectF(sx - Ui.dp(this, 90f), sy - Ui.dp(this, 60f), sx + Ui.dp(this, 90f), sy + Ui.dp(this, 60f))) }
		}
	}

	/** The menu on selected text: colours, then the items arranged in Settings, then ⋯ with the rest. */
	private fun textAction(id: String, v: View?) {
		val c = this
		when (id) {
			"underline" -> markup(PDFAnnotation.TYPE_UNDERLINE, Store.toolColour(c, "highlighter"))
			"strike" -> markup(PDFAnnotation.TYPE_STRIKE_OUT, Store.toolColour(c, "highlighter"))
			"squiggly" -> markup(PDFAnnotation.TYPE_SQUIGGLY, Store.toolColour(c, "highlighter"))
			"note" -> {
				val sel = pages.selection ?: return
				val quads = pages.selectionQuads()
				if (quads.isEmpty()) return
				pages.clearSelection()
				openEditor(EditTarget.HighlightNote(sel.page, quads, colourFor("highlighter"), PDFAnnotation.TYPE_HIGHLIGHT), "")
			}
			"copy" -> { copy(pages.selectionText()); pages.clearSelection() }
			"callout" -> createCalloutFromSelection()
			"tonote" -> selectionToNotebook(null)
			"bookmark" -> { val page = pages.selection?.page ?: pages.page; togglePageBookmark(page) }
			"capture" -> capture(pages.selectionRect())
			"copylink" -> {
				val sel = pages.selection ?: return
				val q = pages.selectionQuads().firstOrNull()
				pages.clearSelection()
				copyLink(sel.page, q?.get(1) ?: 0f)
			}
			"share" -> { Images.shareText(this, pages.selectionText(), cur?.title ?: ""); pages.clearSelection() }
			"search" -> { val t = pages.selectionText(); cur?.query = t.trim().take(120); pages.clearSelection(); openPanel(P_SEARCH); runSearch(cur?.query ?: "") }
		}
	}

	private fun fillSelBar(text: Boolean, an: PdfEngine.Annot?, empty: Boolean) {
		val c = this
		selBar.removeAllViews()
		val isPdf = cur?.engine?.isPdf == true
		fun more(items: List<String>, run: (String, View) -> Unit) {
			if (items.isEmpty()) return
			selBar.addView(barIcon(R.drawable.ic_more_w) { v ->
				val m = PopupMenu(c, v)
				for ((k, id) in items.withIndex()) m.menu.add(0, k, k, Store.itemLabel(id))
				m.setOnMenuItemClickListener { item -> run(items[item.itemId], v); true }
				m.show()
			})
		}
		if (empty) {
			val shown = Store.emptyMenu(c)
			for (id in shown) selBar.addView(barTextButton(Store.itemLabel(id), 0) { v -> emptyAction(id, v) })
			more(Store.EMPTY_ITEMS.filter { it !in shown }) { id, v -> emptyAction(id, v) }
			return
		}
		fun dots(onPick: (Int, Int) -> Unit) {
			for ((i, col) in colours.withIndex()) {
				val on = an != null && sameColour(an.color, col)
				selBar.addView(View(c).apply {
					background = Ui.ripple(Ui.round(col, Ui.dpf(c, 11f), Ui.dp(c, if (on) 3f else 0f), Color.WHITE), Ui.dpf(c, 11f))
					isClickable = true
					setOnClickListener { onPick(i, col) }
				}, LinearLayout.LayoutParams(Ui.dp(c, 22f), Ui.dp(c, 22f)).apply { setMargins(Ui.dp(c, 6f), 0, Ui.dp(c, 6f), 0) })
			}
		}
		fun divider() = selBar.addView(View(c).apply { setBackgroundColor(0x33FFFFFF) }, LinearLayout.LayoutParams(1, Ui.dp(c, 22f)).apply { setMargins(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), 0) })
		if (text) {
			val pdfOnly = setOf("underline", "strike", "squiggly", "note")
			val all = Store.TEXT_ITEMS.filter { (isPdf || it !in pdfOnly) && (pages === mainPages || it !in setOf("tonote", "bookmark")) }
			val shown = Store.textMenu(c).filter { it in all }
			if (isPdf) dots { i, _ -> markup(PDFAnnotation.TYPE_HIGHLIGHT, i) }
			var divided = !isPdf
			for (id in shown) {
				val isMark = id == "underline" || id == "strike" || id == "squiggly"
				if (!isMark && !divided) { divider(); divided = true }
				selBar.addView(when (id) {
					"underline" -> barText("U", 1) { textAction(id, null) }
					"strike" -> barText("S", 2) { textAction(id, null) }
					"squiggly" -> barText("~", 0) { textAction(id, null) }
					"note" -> barIcon(R.drawable.ic_note_w) { v -> textAction(id, v) }
					"tonote" -> if (pages === notePages) View(c) else dragButton(R.drawable.ic_tonote_w, { pieceCard(pages.selectionText(), null) }) { at -> selectionToNotebook(at) }
					"copy" -> barIcon(R.drawable.ic_copy) { v -> textAction(id, v) }
					"copylink" -> barIcon(R.drawable.ic_link_w) { v -> textAction(id, v) }
					"share" -> barIcon(R.drawable.ic_share_w) { v -> textAction(id, v) }
					"bookmark" -> barIcon(R.drawable.ic_star) { v -> textAction(id, v) }
					"capture" -> barIcon(R.drawable.ic_crop) { v -> textAction(id, v) }
					"callout" -> barIcon(R.drawable.ic_callout_w) { v -> textAction(id, v) }
					else -> barTextButton("Find", 0) { v -> textAction(id, v) }
				})
			}
			more(all.filter { it !in shown }) { id, v -> textAction(id, v) }
			return
		}
		if (an == null) return
		val o = an.obj
		when {
			an.isAttachment -> {
				selBar.addView(barTextButton("Open", R.drawable.ic_open_w) { openAttachment(false) })
				selBar.addView(barTextButton("Share", R.drawable.ic_share_w) { openAttachment(true) })
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
			}
			an.isPicture -> {
				selBar.addView(barTextButton("View", R.drawable.ic_image_w) { val (p, a) = pages.selectedAnnot ?: return@barTextButton; openPictures(p, a.id, 0) })
				selBar.addView(barTextButton("Text box", R.drawable.ic_text_w) {
					val (p, a) = pages.selectedAnnot ?: return@barTextButton
					val b = a.obj?.box ?: return@barTextButton
					pages.clearSelection()
					val ob = Obj(Obj.TEXTBOX, RectF(b.left, b.top - 26f, b.left + maxOf(130f, b.width()), b.top - 6f), color = colourFor("note"), group = a.id)
					ob.style = Store.lastStyle(c, "textbox") ?: TextStyle()
					openEditor(EditTarget.NewObj(p, ob), "")
				})
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
			}
			o != null && o.kind == Obj.STAMP -> {
				dots { _, col -> recolour(col) }
				divider()
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
			}
			o != null -> {
				dots { i, col -> Store.setToolColour(c, "note", i); recolour(col) }
				divider()
				selBar.addView(barIcon(R.drawable.ic_edit_w) { editSelected() })
				if (an.pics > 0) selBar.addView(barIcon(R.drawable.ic_image_w) { val (p, a) = pages.selectedAnnot ?: return@barIcon; openPictures(p, a.id, 0) })
				an.link?.let { l -> selBar.addView(barIcon(R.drawable.ic_link_w) { openLink(l) }) }
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
				selBar.addView(barIcon(R.drawable.ic_more_w) { v -> objMore(v) })
			}
			an.co.isNotEmpty() -> {
				val locked = Callout.parse(an.co, an.contents)?.style?.locked == true
				selBar.addView(barIcon(R.drawable.ic_edit_w) { editSelected() })
				selBar.addView(barTextButton(if (locked) "Unlock" else "Lock", 0) { toggleCalloutLock() })
				selBar.addView(barIcon(R.drawable.ic_note_w) { calloutBackToNote() })
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
			}
			an.isNote -> {
				dots { _, col -> recolour(col) }
				divider()
				selBar.addView(barIcon(R.drawable.ic_edit_w) { editSelected() })
				selBar.addView(barIcon(R.drawable.ic_reply_w) { replySelected() })
				selBar.addView(barIcon(R.drawable.ic_callout_w) { noteAsCallout() })
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
			}
			an.isMarkup -> {
				dots { _, col -> recolour(col) }
				if (an.type == PDFAnnotation.TYPE_HIGHLIGHT || an.type == PDFAnnotation.TYPE_UNDERLINE)
					selBar.addView(barText(if (an.type == PDFAnnotation.TYPE_HIGHLIGHT) "U" else "H", if (an.type == PDFAnnotation.TYPE_HIGHLIGHT) 1 else 0) { switchType() })
				divider()
				if (pages === mainPages) selBar.addView(dragButton(R.drawable.ic_tonote_w, { pieceCard(pages.annotText(), null) }) { at -> highlightToNotebook(at) })
				selBar.addView(barIcon(R.drawable.ic_note_w) { editSelected() })
				selBar.addView(barIcon(R.drawable.ic_copy) { copy(pages.annotText()); pages.clearSelection() })
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
				selBar.addView(barIcon(R.drawable.ic_more_w) { v -> selMore(v, false) })
			}
			else -> {
				dots { _, col -> recolour(col) }
				divider()
				selBar.addView(barIcon(R.drawable.ic_trash) { deleteSelected() })
			}
		}
	}

	/* ---------- links ---------- */

	/** "4.2 Photosynthesis · p.12": the chapter (from the contents) and the page. */
	private fun placeLabel(d: Doc, page: Int): String {
		val items = d.outline
		if (items == null) d.engine?.outline { list -> d.outline = list }
		val ch = items?.lastOrNull { it.page in 0..page }?.title?.trim()
		return if (ch.isNullOrEmpty()) "p." + (page + 1) else (if (ch.length > 22) ch.take(21) + "…" else ch) + " · p." + (page + 1)
	}

	/** Copies a link to this place (PDF, page, height on the page); paste it in a note's Link. */
	private fun copyLink(page: Int, y: Float) {
		val d = cur ?: return
		val e = d.engine ?: return
		// The label names the chapter, so wait for the contents list the first time.
		if (d.outline == null) { e.outline { list -> d.outline = list; if (cur === d) copyLink(page, y) }; return }
		val b = d.book ?: return
		val l = NoteLink('p', key = b.key, name = b.name, page = page, y = y, label = placeLabel(d, page), uri = b.uri)
		(getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Margin link", l.clip()))
		toast("Link copied — paste it into a note with Link")
	}

	/** Follows a note's link: a website, a place in this PDF, or another PDF (opened in a tab). */
	private fun openLink(l: NoteLink) {
		if (l.isWeb) {
			try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(l.url))) } catch (_: Throwable) { toast("No app can open " + l.url) }
			return
		}
		// A link in the notebook opens its place in the book beside it.
		focusPane(false)
		val d = cur
		fun go(e: PdfEngine) {
			val p = l.page.coerceIn(0, e.pageCount - 1)
			val h = e.heights[p]
			pages.goToPage(p, if (h > 0f) ((l.y - e.originY[p]) / h - 0.1f).coerceIn(0f, 0.95f) else 0f)
		}
		fun same(x: Book?) = x != null && (x.key == l.key || (l.uri.isNotEmpty() && x.uri == l.uri) || x.name == l.name)
		if (d != null && same(d.book) && d.opened) { hideSelBar(); pages.clearSelection(); d.engine?.let { go(it) }; return }
		val open = docs.firstOrNull { same(it.book) }
		if (open != null) {
			open.book?.page = l.page
			activate(open)
			if (open.opened) open.engine?.let { go(it) }
			return
		}
		// A closed PDF: by its key, its address, or its name (the key changes when notes are saved into it).
		val all = Store.books(this)
		val b = all.firstOrNull { it.key == l.key }
			?: (if (l.uri.isNotEmpty()) all.firstOrNull { it.uri == l.uri } else null)
			?: all.filter { it.name == l.name }.let { if (it.size == 1) it[0] else it.maxByOrNull { x -> x.opened } }
		if (b != null && canOpen(Uri.parse(b.uri))) {
			b.page = l.page
			Store.put(this, b)
			openTab(Uri.parse(b.uri))
			return
		}
		// Not found (moved or never opened here): let the person find the file once.
		pendingLink = l
		AlertDialog.Builder(this, R.style.MarginDialog).setTitle("Find “" + Files.prettyName(l.name) + "”")
			.setMessage("Margin can't find this PDF (it may have been moved). Choose the file once; the link will work from then on.")
			.setPositiveButton("Find this PDF") { _, _ ->
				val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf")
					.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
				try { startActivityForResult(i, REQ_FIND_LINK) } catch (_: Throwable) { toast("No file picker on this device") }
			}
			.setNegativeButton("Cancel", null).show()
	}

	private var pendingLink: NoteLink? = null

	/** Can this address still be opened (file there, permission kept)? */
	private fun canOpen(u: Uri): Boolean = try {
		if (u.scheme == "file") java.io.File(u.path ?: "").exists()
		else contentResolver.openFileDescriptor(u, "r")?.use { true } ?: false
	} catch (_: Throwable) { false }

	private fun openNoteFile(page: Int, id: Int, index: Int) {
		val e = cur?.engine ?: return
		e.openNoteFile(page, id, index) { f ->
			if (f == null) { toast("Could not open the file. More → Open log has details."); return@openNoteFile }
			val u = ShareProvider.uriFor(this, f)
			val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "*/*"
			val i = Intent(Intent.ACTION_VIEW).setDataAndType(u, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
			i.clipData = ClipData.newRawUri("", u)
			try { startActivity(i) } catch (_: Throwable) { toast("No app can open " + f.name) }
		}
	}



	private fun sameColour(a: Int, b: Int) =
		Math.abs(Color.red(a) - Color.red(b)) < 12 && Math.abs(Color.green(a) - Color.green(b)) < 12 && Math.abs(Color.blue(a) - Color.blue(b)) < 12

	private fun barIcon(res: Int, click: (View) -> Unit): View = ImageView(this).apply {
		setImageResource(res)
		scaleType = ImageView.ScaleType.CENTER
		background = Ui.ripple(null, Ui.dpf(context, 20f))
		layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 42f), Ui.dp(context, 42f))
		isClickable = true
		setOnClickListener { click(it) }
	}

	/** A text button in the dark bar; deco 1 underlines, 2 strikes through the letter. */
	private fun barText(s: String, deco: Int, click: () -> Unit): View =
		Ui.text(this, s, 16f, Color.WHITE, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER
			if (deco == 1) paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
			if (deco == 2) paintFlags = paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
			background = Ui.ripple(null, Ui.dpf(context, 20f))
			layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 38f), Ui.dp(context, 42f))
			isClickable = true
			setOnClickListener { click() }
		}

	private fun barTextButton(s: String, icon: Int, click: (View) -> Unit): View = LinearLayout(this).apply {
		orientation = LinearLayout.HORIZONTAL
		gravity = Gravity.CENTER_VERTICAL
		setPadding(Ui.dp(context, 10f), 0, Ui.dp(context, 10f), 0)
		background = Ui.ripple(null, Ui.dpf(context, 20f))
		if (icon != 0) addView(ImageView(context).apply { setImageResource(icon) }, LinearLayout.LayoutParams(Ui.dp(context, 22f), Ui.dp(context, 22f)).apply { rightMargin = Ui.dp(context, 6f) })
		addView(Ui.text(context, s, 14.5f, Color.WHITE, Ui.SANS_MEDIUM))
		layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.dp(context, 42f))
		isClickable = true
		setOnClickListener { click(it) }
	}

	private fun selMore(anchor: View, text: Boolean) {
		val t = if (text) pages.selectionText() else pages.annotText()
		val sa = pages.selectedAnnot
		val m = PopupMenu(this, anchor)
		m.menu.add(0, 1, 0, "Share text")
		m.menu.add(0, 2, 1, "Search in this PDF")
		if (!text) m.menu.add(0, 3, 2, "Reply")
		if (!text && sa != null) m.menu.add(0, 4, 3, "Copy link to here")
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				1 -> Images.shareText(this, t, cur?.title ?: "")
				2 -> { cur?.query = t.trim().take(120); pages.clearSelection(); openPanel(P_SEARCH); runSearch(cur?.query ?: "") }
				3 -> replySelected()
				4 -> { val (p, an) = pages.selectedAnnot ?: return@setOnMenuItemClickListener true; pages.clearSelection(); copyLink(p, an.rect.top) }
			}
			true
		}
		m.show()
	}

	private fun objMore(anchor: View) {
		val d = cur ?: return
		val (p, an) = pages.selectedAnnot ?: return
		val o0 = an.obj ?: return
		val m = PopupMenu(this, anchor)
		m.menu.add(0, 1, 0, if (o0.solid) "See-through background" else "Solid background")
		m.menu.add(0, 3, 4, "Add a picture")
		m.menu.add(0, 6, 5, "Copy link to here")
		m.setOnMenuItemClickListener { item ->
			val o = o0.copy()
			when (item.itemId) {
				1 -> { o.solid = !o.solid; Store.setLastSolid(this, "textbox", o.solid) }
				6 -> { pages.clearSelection(); copyLink(p, o.box.top); return@setOnMenuItemClickListener true }
				3 -> { pictureSource(anchor) { bm -> d.engine?.addPictures(p, an.id, listOf(Art.jpeg(bm))) { list, _ -> edited(d, p, list, "Picture added") } }; return@setOnMenuItemClickListener true }
			}
			d.engine?.updateObj(p, an.id, o) { list, nid -> edited(d, p, list, null, { n -> if (n != 0) pages.selectAnnotById(p, n) }, nid) }
			true
		}
		m.show()
	}

	private fun copy(t: String) {
		if (t.isEmpty()) { toast("No text here"); return }
		(getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Margin", t))
		toast("Copied")
	}

	private fun markup(type: Int, colourIndex: Int) {
		val d = cur ?: return
		val e = d.engine ?: return
		val sel = pages.selection ?: return
		val quads = pages.selectionQuads()
		if (quads.isEmpty()) return
		Store.setToolColour(this, "highlighter", colourIndex)
		pages.clearSelection()
		e.addMarkup(sel.page, type, quads, colours[colourIndex], null, null, emptyList()) { list, _ -> edited(d, sel.page, list, markLabel(type)) }
	}

	private fun recolour(col: Int) {
		val d = cur ?: return
		val (p, an) = pages.selectedAnnot ?: return
		d.engine?.recolor(p, an.id, col) { list, nid -> edited(d, p, list, null, { n -> if (n != 0 && n != an.id) pages.selectAnnotById(p, n) }, nid) }
	}

	private fun switchType() {
		val d = cur ?: return
		val (p, an) = pages.selectedAnnot ?: return
		pages.clearSelection()
		d.engine?.switchType(p, an.id) { list, _ -> edited(d, p, list, "Changed") }
	}

	private fun deleteSelected() {
		val d = cur ?: return
		val (p, an) = pages.selectedAnnot ?: return
		pages.clearSelection()
		d.engine?.deleteAnnots(p, listOf(an.id)) { list, _ -> edited(d, p, list, "Deleted") }
	}

	private fun replySelected() {
		val (p, an) = pages.selectedAnnot ?: return
		openEditor(EditTarget.Reply(p, an.id), "")
	}

	/* ---------- new objects ---------- */

	private fun newObj(page: Int, kind: Int, box: RectF, tipX: Float, tipY: Float) {
		val key = if (kind == Obj.TYPEWRITER) "typewriter" else "textbox"
		val o = Obj(kind, box, tipX, tipY, if (kind == Obj.TYPEWRITER) Art.INK else colourFor("note"), Store.lastStyle(this, key) ?: TextStyle(),
			Store.lastSolid(this, key), 0)
		openEditor(EditTarget.NewObj(page, o), "")
	}

	/** Stamps: the five built in, then your own (long-press to delete), then "+ New stamp". */
	private fun stampMenu(anchor: View, page: Int, x: Float, y: Float) {
		val c = this
		emptyPress = null
		hideSelBar()
		val all = ArrayList<Store.Stamp>()
		for ((l, col) in STAMPS) all.add(Store.Stamp(l, col, 0))
		val mine = Store.stamps(c)
		all.addAll(mine)
		var dlg: Dialog? = null
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		var row: LinearLayout? = null
		fun place(s: Store.Stamp) {
			dlg?.dismiss()
			val d = cur ?: return
			val h = Store.stampH(c)
			val o = Obj(Obj.STAMP, RectF(x, y, x + h * 2.5f, y + h), color = s.colour, design = s.design, label = s.label)
			d.engine?.addObj(page, o, emptyList()) { list, id -> edited(d, page, list, "Stamp added", { n -> if (n != 0) pages.selectAnnotById(page, n) }, id) }
		}
		val tiles = all.size + 1
		for (k in 0 until tiles) {
			if (k % 3 == 0) { row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }; box.addView(row) }
			val cell: View = if (k < all.size) {
				val s = all[k]
				ImageView(c).apply {
					setImageBitmap(stampPicture(s))
					scaleType = ImageView.ScaleType.CENTER_INSIDE
					setPadding(Ui.dp(c, 8f), Ui.dp(c, 8f), Ui.dp(c, 8f), Ui.dp(c, 8f))
					background = Ui.ripple(Ui.round(Color.WHITE, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 10f))
					setOnClickListener { place(s) }
					if (k >= STAMPS.size) setOnLongClickListener {
						AlertDialog.Builder(c, R.style.MarginDialog).setTitle("Delete this stamp?")
							.setMessage("Stamps already on pages stay.")
							.setPositiveButton("Delete") { _, _ -> Store.setStamps(c, Store.stamps(c).filter { it.label != s.label || it.colour != s.colour || it.design != s.design }); dlg?.dismiss(); stampMenu(anchor, page, x, y) }
							.setNegativeButton("Cancel", null).show()
						true
					}
				}
			} else Ui.text(c, "+ New stamp", 14f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
				gravity = Gravity.CENTER
				background = Ui.ripple(Ui.round(Color.TRANSPARENT, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.ACCENT), Ui.dpf(c, 10f))
				setOnClickListener { dlg?.dismiss(); newStamp { s -> place(s) } }
			}
			row!!.addView(cell, LinearLayout.LayoutParams(0, Ui.dp(c, 56f), 1f).apply { setMargins(Ui.dp(c, 4f), Ui.dp(c, 4f), Ui.dp(c, 4f), Ui.dp(c, 4f)) })
		}
		val left = (3 - tiles % 3) % 3
		for (k in 0 until left) row?.addView(View(c), LinearLayout.LayoutParams(0, 1, 1f))
		if (mine.isNotEmpty()) box.addView(Ui.text(c, "Long-press one of your stamps to delete it. Select a stamp on the page and drag its corner to make it bigger or smaller.", 12f, Ui.MUTED).apply { setPadding(Ui.dp(c, 4f), Ui.dp(c, 8f), 0, 0) })
		dlg = Sheets.bottom(this, "Stamps", ScrollView(c).apply { addView(box) })
	}

	private fun stampPicture(s: Store.Stamp): Bitmap {
		val o = Obj(Obj.STAMP, RectF(0f, 0f, 60f, 24f), color = s.colour, design = s.design, label = s.label)
		Art.fit(o)
		return Art.render(o, null, 240f).first
	}

	private val STAMP_SYMBOLS = arrayOf("", "✓", "★", "!", "?", "✗", "♥", "⚑", "☐", "➜", "☺")

	/** "+ New stamp": text, an optional symbol, colour and design, with a preview. */
	private fun newStamp(done: (Store.Stamp) -> Unit) {
		val c = this
		var symbol = ""
		var colour = 0xFFD7263D.toInt()
		var design = 0
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0) }
		val preview = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_INSIDE; background = Ui.round(Ui.GROUND, Ui.dpf(c, 10f)); setPadding(Ui.dp(c, 8f), Ui.dp(c, 8f), Ui.dp(c, 8f), Ui.dp(c, 8f)) }
		val text = EditText(c).apply { hint = "Text, e.g. EXAM (can be empty with a symbol)"; setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS }
		val syms = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
		val cols = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
		val shapes = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
		fun label() = (if (symbol.isEmpty()) "" else symbol + (if (text.text.isBlank()) "" else " ")) + text.text.toString().trim()
		fun build() {
			val l = label()
			preview.setImageBitmap(if (l.isEmpty()) null else stampPicture(Store.Stamp(l, colour, design)))
			syms.removeAllViews()
			for (s in STAMP_SYMBOLS) syms.addView(toolText(if (s.isEmpty()) "None" else s, symbol == s) { symbol = s; build() }.apply { setTextColor(if (symbol == s) Ui.ACCENT else colour) })
			cols.removeAllViews()
			val list = colours.toMutableList(); for (x in intArrayOf(0xFFD7263D.toInt(), 0xFF1E5EFF.toInt(), 0xFF2E9E5B.toInt(), Art.INK)) if (x !in list) list.add(x)
			if (colour !in list) list.add(colour)
			for (col in list) cols.addView(View(c).apply {
				val on = col == colour
				background = Ui.ripple(Ui.round(col, Ui.dpf(c, 14f), Ui.dp(c, if (on) 3f else 1f), if (on) Ui.INK else Ui.LINE), Ui.dpf(c, 14f))
				setOnClickListener { colour = col; build() }
			}, LinearLayout.LayoutParams(Ui.dp(c, 28f), Ui.dp(c, 28f)).apply { rightMargin = Ui.dp(c, 8f) })
			cols.addView(Ui.text(c, "Other…", 14f, Ui.ACCENT).apply { setPadding(Ui.dp(c, 4f), Ui.dp(c, 6f), Ui.dp(c, 4f), Ui.dp(c, 6f)); setOnClickListener { Sheets.pickColour(c, "Stamp colour", colour) { col -> colour = col; build() } } })
			shapes.removeAllViews()
			for ((k, n) in listOf("Box", "Text only", "Round").withIndex()) shapes.addView(toolText(n, design == k) { design = k; build() })
		}
		text.addTextChangedListener(object : android.text.TextWatcher {
			override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
			override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
			override fun afterTextChanged(s: android.text.Editable?) { build() }
		})
		box.addView(preview, LinearLayout.LayoutParams(Ui.MATCH, Ui.dp(c, 64f)))
		box.addView(text)
		box.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(syms) })
		box.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(cols); setPadding(0, Ui.dp(c, 8f), 0, Ui.dp(c, 4f)) })
		box.addView(shapes)
		build()
		AlertDialog.Builder(c, R.style.MarginDialog).setTitle("New stamp").setView(ScrollView(c).apply { addView(box) })
			.setPositiveButton("Save and place") { _, _ ->
				val l = label()
				if (l.isEmpty()) { toast("Write a text or choose a symbol"); return@setPositiveButton }
				val s = Store.Stamp(l, colour, design)
				val all = Store.stamps(c); all.add(s); Store.setStamps(c, all)
				done(s)
			}
			.setNegativeButton("Cancel", null).show()
	}

	private fun addPictureAt(page: Int, x: Float, y: Float, bm: Bitmap) {
		val d = cur ?: return
		val jpeg = Art.jpeg(bm)
		d.engine?.addPicture(page, x, y, jpeg, bm.width, bm.height) { list, id -> edited(d, page, list, "Picture added", { n -> if (n != 0) pages.selectAnnotById(page, n) }, id) }
	}

	/* ---------- pictures: where they come from, and seeing them ---------- */

	/** Asks where a picture should come from (last capture, clipboard, gallery, camera), then calls [done]. */
	private fun pictureSource(anchor: View, done: (Bitmap) -> Unit) {
		val m = PopupMenu(this, anchor)
		val clips = Clips.list(this)
		if (lastCapture != null || clips.isNotEmpty()) m.menu.add(0, 1, 0, "Last capture")
		if (clips.isNotEmpty()) m.menu.add(0, 5, 0, "Clips (" + clips.size + ")…")
		m.menu.add(0, 2, 1, "Paste from clipboard")
		m.menu.add(0, 3, 2, "Gallery")
		m.menu.add(0, 4, 3, "Camera")
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				1 -> (lastCapture ?: clips.firstOrNull()?.let { Clips.load(it) })?.let { done(it) }
				5 -> clipsGrid(done)
				2 -> {
					val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
					val clip = cm.primaryClip
					var bm: Bitmap? = null
					if (clip != null) for (k in 0 until clip.itemCount) { val u = clip.getItemAt(k).uri ?: continue; bm = Art.load(this, u); if (bm != null) break }
					if (bm != null) done(bm) else toast("There is no picture in the clipboard. Use Copy after a capture, or copy a picture in another app.")
				}
				3 -> {
					pendingPicture = done
					val i = Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
					try { startActivityForResult(i, REQ_GALLERY) } catch (_: Throwable) { pendingPicture = null; toast("No gallery app") }
				}
				4 -> {
					pendingPicture = done
					val f = java.io.File(ShareProvider.dir(this), "camera-" + System.currentTimeMillis() + ".jpg")
					cameraFile = f
					val u = ShareProvider.uriFor(this, f)
					val i = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE).putExtra(android.provider.MediaStore.EXTRA_OUTPUT, u)
						.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
					i.clipData = ClipData.newRawUri("", u)
					try { startActivityForResult(i, REQ_CAMERA) } catch (_: Throwable) { pendingPicture = null; toast("No camera app") }
				}
			}
			true
		}
		m.show()
	}

	/** The last captures, to put into a note (any PDF). */
	private fun clipsGrid(done: (Bitmap) -> Unit) {
		val c = this
		val files = Clips.list(c)
		var dlg: Dialog? = null
		val grid = GridView(c).apply {
			numColumns = GridView.AUTO_FIT
			columnWidth = Ui.dp(c, 100f)
			stretchMode = GridView.STRETCH_COLUMN_WIDTH
			horizontalSpacing = Ui.dp(c, 8f)
			verticalSpacing = Ui.dp(c, 8f)
		}
		grid.adapter = object : BaseAdapter() {
			override fun getCount() = files.size
			override fun getItem(p: Int) = files[p]
			override fun getItemId(p: Int) = p.toLong()
			override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
				val img = (cv as? ImageView) ?: ImageView(c).apply {
					scaleType = ImageView.ScaleType.CENTER_CROP
					background = Ui.round(Ui.GROUND, Ui.dpf(c, 6f), 1, Ui.LINE)
					layoutParams = AbsListView.LayoutParams(Ui.MATCH, Ui.dp(c, 100f))
				}
				img.setImageBitmap(Clips.load(files[p], 300))
				return img
			}
		}
		grid.setOnItemClickListener { _, _, p, _ -> dlg?.dismiss(); Clips.load(files[p])?.let { done(it) } ?: toast("Could not read that clip") }
		dlg = Sheets.bottom(this, "Clips", FrameLayout(c).apply { addView(grid, FrameLayout.LayoutParams(Ui.MATCH, minOf(Ui.dp(c, 420f), (resources.displayMetrics.heightPixels * 0.6f).toInt()))) })
	}

	private fun updateAnnotationPreview() {
		val selected = pages.selectedAnnot
		val an = selected?.second
		val eligible = editor.visibility != View.VISIBLE && an != null && an.isCallout && (an.obj?.mode ?: 0) in 1..2
		val key = if (eligible) "${cur?.uri}:${selected?.first}:${an?.id}:${an?.obj?.mode}:${an?.text?.hashCode()}:${an?.pics}:${an?.link?.json()}" else null
		if (key == previewKey) return
		previewKey = key
		closePopup()
		if (key != null && selected != null && an != null) openPictures(selected.first, an.id, 0)
	}

	private fun openPictures(page: Int, id: Int, start: Int) {
		val d = cur ?: return
		val e = d.engine ?: return
		val an = pages.selectedAnnot?.takeIf { it.first == page && it.second.id == id }?.second
		val generation = ++previewGeneration
		e.loadPictures(page, id) { list ->
			if (generation != previewGeneration || cur !== d) return@loadPictures
			val bms = list.mapNotNull { Art.decode(it, 2400) }
			if (bms.isEmpty() && an?.link == null && an?.text.isNullOrBlank()) { toast("No picture found"); return@loadPictures }
			showViewer(bms, start, an?.text.orEmpty(), an?.link, true, an != null)
		}
	}

	/** Shared floating annotation preview; images keep their pinch/pan and swipe gestures. */
	private fun showViewer(bms: List<Bitmap>, start: Int, content: String = "", link: NoteLink? = null, owned: Boolean = false, canEdit: Boolean = false) {
		closePopup()
		val c = this
		val frame = FrameLayout(c).apply { background = Ui.round(Ui.PANEL, Ui.dpf(c, 16f), Ui.dp(c, 1f), Ui.LINE); elevation = Ui.dpf(c, 12f); isClickable = true; clipToOutline = true }
		popupBox = frame
		val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		val head = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; orientation = LinearLayout.HORIZONTAL }
		val title = Ui.text(c, "Annotation preview", 14f, Ui.INK, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 12f), 0, 0, 0) }
		head.addView(title, Ui.lp(0, Ui.WRAP, 1f))
		if (canEdit && pages.selectedAnnot != null) head.addView(Ui.icon(c, R.drawable.ic_edit_w, Ui.INK, 40f) { closePopup(); editSelected() })
		head.addView(Ui.icon(c, R.drawable.ic_close, Ui.INK, 40f) { closePopup() })
		col.addView(head, Ui.lp(Ui.MATCH, Ui.dp(c, 44f)))
		// Fixed pop-up size, whatever the text length: the text scrolls inside its own area.
		val w = minOf(root.width, maxOf(Ui.dp(c, 240f), (root.width * .64f).toInt()))
		val h = if (bms.isEmpty()) minOf(root.height, maxOf(Ui.dp(c, 200f), (root.height * .4f).toInt()))
			else minOf(root.height, maxOf(Ui.dp(c, 200f), (root.height * .55f).toInt()))
		if (content.isNotBlank()) {
			val textLimit = maxOf(Ui.dp(c, 64f), (h * 0.3f).toInt())
			val textScroll = object : ScrollView(c) {
				override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
					// With pictures, the text never takes more than ~30% of the pop-up.
					val hs = if (bms.isEmpty()) heightMeasureSpec else View.MeasureSpec.makeMeasureSpec(textLimit, View.MeasureSpec.AT_MOST)
					super.onMeasure(widthMeasureSpec, hs)
				}
			}.apply {
				isFillViewport = false
				isVerticalScrollBarEnabled = true
				addView(Ui.text(c, content, 14f, Ui.INK).apply {
					setPadding(Ui.dp(c, 12f), 0, Ui.dp(c, 12f), 0)
					setTextIsSelectable(true)
				})
			}
			col.addView(textScroll, if (bms.isEmpty()) Ui.lp(Ui.MATCH, 0, 1f) else Ui.lp(Ui.MATCH, Ui.WRAP))
		} else if (bms.isEmpty()) col.addView(View(c), Ui.lp(Ui.MATCH, 0, 1f))
		if (link != null) col.addView(Ui.text(c, if (link.isWeb) link.url else "Open source PDF", 13f, Ui.ACCENT).apply { setPadding(Ui.dp(c, 12f), Ui.dp(c, 8f), Ui.dp(c, 12f), Ui.dp(c, 8f)); setOnClickListener { openLink(link) } })
		if (bms.isNotEmpty()) {
			var index = start.coerceIn(0, bms.lastIndex)
			val img = ZoomImage(c)
			val buttons = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
			val counter = Ui.text(c, "", 12f, Ui.INK)
			fun show() { img.bitmap = bms[index]; counter.text = "${index + 1} / ${bms.size}" }
			img.onSwipe = { dir -> index = (index + dir).coerceIn(0, bms.lastIndex); show() }
			col.addView(img, Ui.lp(Ui.MATCH, 0, 1f))
			buttons.addView(Ui.text(c, "‹", 24f, Ui.ACCENT).apply { setPadding(12,0,12,0); setOnClickListener { index = (index-1).coerceAtLeast(0); show() } })
			buttons.addView(counter)
			buttons.addView(Ui.text(c, "›", 24f, Ui.ACCENT).apply { setPadding(12,0,12,0); setOnClickListener { index = (index+1).coerceAtMost(bms.lastIndex); show() } })
			buttons.addView(Ui.icon(c, R.drawable.ic_share_w, Ui.INK, 36f) { Images.share(c, bms[index]) })
			buttons.addView(Ui.icon(c, R.drawable.ic_copy, Ui.INK, 36f) { Images.copy(c, bms[index]) })
			buttons.addView(Ui.icon(c, R.drawable.ic_camera_w, Ui.INK, 36f) { savePicture(bms[index]) })
			col.addView(buttons); show()
			if (owned) frame.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
				override fun onViewAttachedToWindow(v: View) {}
				override fun onViewDetachedFromWindow(v: View) { img.bitmap = null; bms.forEach { if (!it.isRecycled && it !== pendingImage) it.recycle() } }
			})
		}
		val grip = Ui.text(c, "Resize  ↘", 12f, Ui.MUTED).apply { gravity = Gravity.END; setPadding(0, 8, 12, 8) }
		col.addView(grip)
		frame.addView(col, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
		root.addView(frame, FrameLayout.LayoutParams(w, h).apply { leftMargin = (root.width-w)/2; topMargin = (root.height-h)/2 })
		var dx = 0f; var dy = 0f; var sw = 0; var sh = 0
		title.setOnTouchListener { _, ev ->
			val lp = frame.layoutParams as FrameLayout.LayoutParams
			when (ev.actionMasked) {
				android.view.MotionEvent.ACTION_DOWN -> { dx = ev.rawX - lp.leftMargin; dy = ev.rawY - lp.topMargin }
				android.view.MotionEvent.ACTION_MOVE -> { lp.leftMargin = (ev.rawX-dx).toInt().coerceIn(0, maxOf(0, root.width-frame.width)); lp.topMargin = (ev.rawY-dy).toInt().coerceIn(0, maxOf(0, root.height-frame.height)); frame.layoutParams = lp }
			}; true
		}
		grip.setOnTouchListener { _, ev ->
			val lp = frame.layoutParams as FrameLayout.LayoutParams
			when (ev.actionMasked) {
				android.view.MotionEvent.ACTION_DOWN -> { dx = ev.rawX; dy = ev.rawY; sw = frame.width; sh = frame.height }
				android.view.MotionEvent.ACTION_MOVE -> {
					val mw = maxOf(1, root.width-lp.leftMargin); val mh = maxOf(1, root.height-lp.topMargin)
					lp.width = (sw+ev.rawX-dx).toInt().coerceIn(minOf(Ui.dp(c, 220f), mw),mw)
					lp.height = (sh+ev.rawY-dy).toInt().coerceIn(minOf(Ui.dp(c, 180f), mh),mh)
					frame.layoutParams = lp
				}
			}; true
		}
	}

	private fun savePicture(bm: Bitmap) {
		if (!Images.saveToGallery(this, bm)) pendingImage = bm
	}

	/* ---------- attachments ---------- */

	private fun pickAttachment() {
		val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
		try { startActivityForResult(i, REQ_ATTACH) } catch (_: Throwable) { toast("No file picker") }
	}

	private fun openAttachment(share: Boolean) {
		val e = cur?.engine ?: return
		val (p, an) = pages.selectedAnnot ?: return
		e.openAttachment(p, an.id) { f ->
			if (f == null) { toast("Could not open the file. More → Open log has details."); return@openAttachment }
			val u = ShareProvider.uriFor(this, f)
			val mime = contentResolver.getType(u) ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "*/*"
			val i = if (share) Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, u)
			else Intent(Intent.ACTION_VIEW).setDataAndType(u, mime)
			i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
			i.clipData = ClipData.newRawUri("", u)
			try { startActivity(if (share) Intent.createChooser(i, "Share file") else i) } catch (_: Throwable) { toast("No app can open " + f.name) }
		}
	}

	/* ---------- the text designer (notes in a panel; callouts and text boxes on the page) ---------- */

	private fun editSelected() {
		val (p, an) = pages.selectedAnnot ?: return
		if (an.co.isNotEmpty()) { editCallout(p, an); return }
		openEditor(EditTarget.Existing(p, an), an.obj?.text ?: an.text)
	}

	private fun targetObjKind(t: EditTarget?): Int = when (t) {
		is EditTarget.NewObj -> t.o.kind
		is EditTarget.Existing -> t.an.obj?.kind ?: -1
		else -> -1
	}

	private fun targetIsNote(t: EditTarget?) = t is EditTarget.NewNote || (t is EditTarget.Existing && t.an.isNote)

	private fun styleKey(t: EditTarget?) = when (targetObjKind(t)) { Obj.CALLOUT -> "callout"; Obj.TEXTBOX -> "textbox"; Obj.TYPEWRITER -> "typewriter"; else -> "note" }

	private fun curEdit(): RichEdit = if (inline != null) inlineText else editorText
	private fun curK(): Float = if (inline != null) inlineK else panelK

	private fun faceOf(st: TextStyle): Typeface = Typeface.create(Art.family(st.font), (if (st.bold) Typeface.BOLD else 0) or (if (st.italic) Typeface.ITALIC else 0))

	/** The editor's base look (the parts with their own style keep it). */
	private fun applyBase(et: EditText, k: Float) {
		et.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, edStyle.pt * k)
		et.setTextColor(edStyle.color)
		et.typeface = faceOf(edStyle)
	}

	private fun openEditor(t: EditTarget, text: String) {
		closePopup()
		if (editor.visibility == View.VISIBLE) closeEditor(true)
		editTarget = t
		emptyPress = null
		hideSelBar()
		edNewPics.clear(); edOldPics.clear(); edRemoved.clear()
		edNewFiles.clear(); edOldFiles.clear(); edRemovedFiles.clear()
		edStyle = Store.lastStyle(this, styleKey(t)) ?: TextStyle()
		edIcon = "Note"; edCat = ""; edNoteColour = colourFor("note"); edNoteSize = Store.noteSize(this)
		edLink = null; edLinkChanged = false; edShowMore = false
		edDesign = 0
		edSolid = Store.lastSolid(this, styleKey(t))
		when (t) {
			is EditTarget.Existing -> {
				val an = t.an
				edStyle = (an.obj?.style ?: an.style ?: TextStyle()).copy()
				edIcon = an.icon.ifEmpty { "Note" }
				edCat = an.cat
				edNoteColour = an.color
				if (an.isNote) edNoteSize = Math.round(an.rect.width()).coerceIn(10, 72)
				edLink = an.link
				edOldFiles.addAll(an.files)
				an.obj?.let { edDesign = it.design; edSolid = it.solid }
				if (an.pics > 0 && !an.isPicture) cur?.engine?.loadPictures(t.page, an.id) { list ->
					if (editTarget !== t) return@loadPictures
					for (b in list) edOldPics.add(Art.decode(b, 240))
					fillEditorAttach()
				}
			}
			is EditTarget.NewObj -> { edStyle = t.o.style.copy(); edDesign = t.o.design; edSolid = t.o.solid }
			is EditTarget.NewNote -> edNoteColour = t.colour
			else -> { }
		}
		val kind = targetObjKind(t)
		if (kind == Obj.CALLOUT || kind == Obj.TEXTBOX || kind == Obj.TYPEWRITER) { startInline(t, text); return }
		editorTitle.text = when (t) {
			is EditTarget.HighlightNote -> "Note on the highlight"
			is EditTarget.NewNote -> "New note"
			is EditTarget.Reply -> "Reply"
			is EditTarget.Existing -> "Edit note"
			else -> "Note"
		}
		editorTitle.visibility = View.VISIBLE
		editorText.visibility = View.VISIBLE
		editorButtons.visibility = View.VISIBLE
		applyBase(editorText, panelK)
		editorText.setText(edStyle.spanned(text, panelK))
		editorText.setSelection(editorText.text.length)
		fillEditorTools()
		fillEditorAttach()
		editor.visibility = View.VISIBLE
		positionEditor()
		editorText.requestFocus()
		editorText.postDelayed({ (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(editorText, 0) }, 120)
	}

	/** The editor sits just above the keyboard. */
	private fun positionEditor() {
		val lp = editor.layoutParams as FrameLayout.LayoutParams
		val m = Ui.dp(this, 8f)
		if (lp.bottomMargin != m) { lp.bottomMargin = m; editor.layoutParams = lp }
	}

	private fun onKeyboard() {
		if (editor.visibility == View.VISIBLE) { positionEditor(); editor.post { layoutInline() } }
	}

	/* ----- writing on the page ----- */

	private var inlineGrowLeft = false
	private var inlineMinW = 40f
	private var inlineBusy = false

	private fun startInline(t: EditTarget, text: String) {
		closePopup()
		val page: Int
		val o: Obj
		when (t) {
			is EditTarget.NewObj -> { page = t.page; o = t.o.copy() }
			is EditTarget.Existing -> { page = t.page; o = t.an.obj?.copy() ?: return }
			else -> return
		}
		o.style = edStyle; o.design = edDesign; o.solid = edSolid; o.text = text
		inline = Pair(page, o)
		inlineExisting = if (t is EditTarget.Existing) t.an.id else 0
		if (inlineExisting != 0) applyFilter()
		inlineK = pages.screenScale(page)
		inlineGrowLeft = o.hasTip && o.box.right <= o.tipX + 1f
		inlineMinW = if (inlineExisting != 0) o.box.width() else 40f
		inlineBusy = true
		applyBase(inlineText, inlineK)
		inlineText.setText(edStyle.spanned(text, inlineK))
		inlineText.setSelection(inlineText.text.length)
		inlineBusy = false
		inlineText.visibility = View.VISIBLE
		pages.previewText = false
		inlineChanged()
		editorTitle.visibility = View.GONE
		editorText.visibility = View.GONE
		editorButtons.visibility = View.GONE
		fillEditorTools()
		fillEditorAttach()
		editor.visibility = View.VISIBLE
		positionEditor()
		inlineText.requestFocus()
		inlineText.postDelayed({ (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(inlineText, 0) }, 120)
	}

	private fun inlineMaxW(page: Int, o: Obj): Float {
		if (o.kind == Obj.CALLOUT) return maxOf(40f, inlineMinW, o.box.width())
		val area = pages.pageArea(page) ?: return 200f
		val lim = maxOf(inlineMinW, area.width() * 0.4f)
		val room = if (inlineGrowLeft) o.box.right - area.left - 6f else area.right - 6f - o.box.left
		return maxOf(40f, minOf(lim, room))
	}

	/** The text changed: the box takes the text's size, the frame is drawn again under the text. */
	private fun inlineChanged() {
		if (inlineBusy) return
		val (page, o) = inline ?: return
		o.text = inlineText.text.toString()
		o.style = TextStyle.fromSpanned(inlineText.text, edStyle)
		o.design = edDesign; o.solid = edSolid
		o.pics = edOldPics.indices.count { it !in edRemoved } + edNewPics.size
		val right = o.box.right
		if (o.kind == Obj.CALLOUT) Art.fit(o)
		else Art.autoSize(o, minOf(inlineMinW, inlineMaxW(page, o)), inlineMaxW(page, o))
		if (inlineGrowLeft && o.kind != Obj.CALLOUT) o.box.offset(right - o.box.right, 0f)
		pages.editPreview = Pair(page, o)
		layoutInline()
	}

	/** Puts the text field exactly over the box on the screen, and keeps it above the keyboard. */
	private fun layoutInline() {
		val (page, o) = inline ?: return
		if (inlineBusy) return
		if (pages === notePages) {
			val a = IntArray(2); val b = IntArray(2)
			root.getLocationInWindow(a); notePages.getLocationInWindow(b)
			notePages.screenDx = (b[0]-a[0]).toFloat()-notePages.translationX
			notePages.screenDy = (b[1]-a[1]).toFloat()-notePages.translationY
		}
		val k = pages.screenScale(page)
		if (Math.abs(k - inlineK) > 0.001f) {
			// Zoomed: the text is drawn at the new size.
			inlineK = k
			val st = TextStyle.fromSpanned(inlineText.text, edStyle)
			val a = inlineText.selectionStart; val b = inlineText.selectionEnd
			val txt = inlineText.text.toString()
			inlineBusy = true
			applyBase(inlineText, k)
			inlineText.setText(st.spanned(txt, k))
			if (a >= 0 && b <= txt.length) inlineText.setSelection(a, b)
			inlineBusy = false
		}
		val r = pages.toScreen(page, o.box)
		// Keep the box between the top bar and the editor above the keyboard.
		// The screen above the keyboard (the window gets shorter while it is open).
		val visible = root.height - root.paddingTop - root.paddingBottom
		val editorTop = visible - (if (editor.height > 0) editor.height else Ui.dp(this, 120f)) - Ui.dp(this, 16f)
		val topLimit = (if (barsShown) topWrap.bottom else 0) + Ui.dp(this, 8f)
		var ty = 0f
		if (r.bottom > editorTop) ty = editorTop - r.bottom
		if (r.top + ty < topLimit) ty = topLimit - r.top
		ty = minOf(0f, ty)
		if (Math.abs(pages.translationY - ty) > 1f) pages.translationY = ty
		r.offset(0f, ty)
		val pad = (Art.textInset(o) * k).toInt()
		val lp = inlineText.layoutParams as FrameLayout.LayoutParams
		val w = maxOf(r.width().toInt(), Ui.dp(this, 24f))
		val h = maxOf(r.height().toInt() + pad, Ui.dp(this, 20f))
		if (lp.leftMargin != r.left.toInt() || lp.topMargin != r.top.toInt() || lp.width != w || lp.height != h) {
			lp.leftMargin = r.left.toInt(); lp.topMargin = r.top.toInt(); lp.width = w; lp.height = h
			inlineText.layoutParams = lp
		}
		if (inlineText.paddingLeft != pad || inlineText.paddingTop != pad) inlineText.setPadding(pad, pad, pad, 0)
	}

	private fun endInline() {
		inline = null
		inlineText.visibility = View.GONE
		pages.translationY = 0f
	}

	/* ----- the tools: colour, size, B, I, pictures, files, link ----- */

	/** Colour, bold, italic and size where the cursor (or the start of the selection) is. */
	private fun effective(): IntArray {
		val et = curEdit()
		val a = et.selectionStart; val b = et.selectionEnd
		val e = et.text
		if (e == null || a < 0 || b <= a) return intArrayOf(edStyle.color, if (edStyle.bold) 1 else 0, if (edStyle.italic) 1 else 0, edStyle.pt)
		return TextStyle.fromSpanned(e, edStyle).at(a)
	}

	private fun copySpan(sp: Any): Any = when (sp) {
		is ColSpan -> ColSpan(sp.c); is BoldSpan -> BoldSpan(sp.on); is ItalSpan -> ItalSpan(sp.on); is PtSpan -> PtSpan(sp.pt, sp.k); else -> sp
	}

	/** Sets colour ('c'), bold ('b'), italic ('i') or size ('p'): on the selected words, or on the whole text when nothing is selected. */
	private fun setAttr(type: Char, v: Int) {
		val et = curEdit()
		val e = et.text ?: return
		val a = et.selectionStart; val b = et.selectionEnd
		if (a >= 0 && b > a) {
			val cls: Class<*> = when (type) { 'c' -> ColSpan::class.java; 'b' -> BoldSpan::class.java; 'i' -> ItalSpan::class.java; else -> PtSpan::class.java }
			for (sp in e.getSpans(a, b, cls)) {
				val s0 = e.getSpanStart(sp); val e0 = e.getSpanEnd(sp)
				e.removeSpan(sp)
				if (s0 < a) e.setSpan(copySpan(sp), s0, a, Spanned.SPAN_EXCLUSIVE_INCLUSIVE)
				if (e0 > b) e.setSpan(copySpan(sp), b, e0, Spanned.SPAN_EXCLUSIVE_INCLUSIVE)
			}
			val span: Any = when (type) { 'c' -> ColSpan(v); 'b' -> BoldSpan(v == 1); 'i' -> ItalSpan(v == 1); else -> PtSpan(v, curK()) }
			e.setSpan(span, a, b, Spanned.SPAN_EXCLUSIVE_INCLUSIVE)
		} else {
			when (type) { 'c' -> edStyle.color = v; 'b' -> edStyle.bold = v == 1; 'i' -> edStyle.italic = v == 1; else -> edStyle.pt = v }
			applyBase(et, curK())
		}
		inlineChanged()
		fillEditorTools()
	}

	private fun toolText(s: String, on: Boolean, click: (View) -> Unit): TextView =
		Ui.text(this, s, 14f, if (on) Ui.ACCENT else Ui.INK, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER
			setPadding(Ui.dp(context, 10f), Ui.dp(context, 10f), Ui.dp(context, 10f), Ui.dp(context, 10f))
			background = if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(context, 10f)) else Ui.ripple(null, Ui.dpf(context, 10f))
			isClickable = true
			setOnClickListener { click(it) }
		}

	private var shownEff = IntArray(0)

	/** The cursor moved: show the style there (only rebuilt when it differs). */
	private fun toolsIfChanged() {
		if (editTarget == null) return
		if (!effective().contentEquals(shownEff)) fillEditorTools()
	}

	private fun fillEditorTools() {
		val c = this
		val t = editTarget ?: return
		shownEff = effective()
		editorTools.removeAllViews()
		editorExtra.removeAllViews()
		if (t is EditTarget.Reply) { editorTools.visibility = View.GONE; editorExtra.visibility = View.GONE; return }
		editorTools.visibility = View.VISIBLE
		val eff = effective()
		val kind = targetObjKind(t)
		// Text colour: "A" over a bar in the colour.
		editorTools.addView(LinearLayout(c).apply {
			orientation = LinearLayout.VERTICAL
			gravity = Gravity.CENTER
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 4f), Ui.dp(c, 10f), Ui.dp(c, 4f))
			background = Ui.ripple(null, Ui.dpf(c, 10f))
			addView(Ui.text(c, "A", 17f, Ui.INK, Ui.SANS_MEDIUM).apply { gravity = Gravity.CENTER })
			addView(View(c).apply { background = Ui.round(eff[0], Ui.dpf(c, 2f), 1, Ui.LINE) }, LinearLayout.LayoutParams(Ui.dp(c, 18f), Ui.dp(c, 4f)))
			isClickable = true
			setOnClickListener { v -> colourPalette(v, eff[0]) }
		})
		editorTools.addView(sep())
		editorTools.addView(toolText("• List", false) { curEdit().toggleBullet() })
		editorTools.addView(toolText("⇥", false) { curEdit().indentBullet(true) })
		editorTools.addView(toolText("⇤", false) { curEdit().indentBullet(false) })
		// Size in points.
		editorTools.addView(toolText("−", false) { setAttr('p', PT_SIZES.lastOrNull { it < eff[3] } ?: maxOf(4, eff[3] - 1)) })
		editorTools.addView(toolText(eff[3].toString() + " pt", false) { v -> sizeMenu(v, eff[3]) }.apply { minWidth = Ui.dp(c, 52f) })
		editorTools.addView(toolText("+", false) { setAttr('p', PT_SIZES.firstOrNull { it > eff[3] } ?: minOf(96, eff[3] + 1)) })
		editorTools.addView(sep())
		editorTools.addView(toolText("B", eff[1] == 1) { setAttr('b', if (eff[1] == 1) 0 else 1) }.apply { setTypeface(Ui.SANS, Typeface.BOLD) })
		editorTools.addView(toolText("I", eff[2] == 1) { setAttr('i', if (eff[2] == 1) 0 else 1) }.apply { setTypeface(Ui.SANS, Typeface.ITALIC) })
		editorTools.addView(sep())
		if (kind != Obj.TYPEWRITER) {
			editorTools.addView(stripIcon(R.drawable.ic_image, false) { pictureSource(editorTools) { bm -> edNewPics.add(bm); fillEditorAttach(); inlineChanged() } })
			if (kind < 0) editorTools.addView(stripIcon(R.drawable.ic_attach, false) { pickNoteFile() })
			editorTools.addView(stripIcon(R.drawable.ic_link, edLink != null) { linkMenu(editorTools) })
		}
		if (inline != null) {
			if (kind == Obj.TEXTBOX || kind == Obj.TYPEWRITER) editorTools.addView(stripIcon(R.drawable.ic_more, edShowMore) { edShowMore = !edShowMore; fillEditorTools() })
			editorTools.addView(sep())
			editorTools.addView(stripIcon(R.drawable.ic_close, false) { closeEditor(false) })
			editorTools.addView(toolText("Done", true) { closeEditor(true) })
		}
		// More rows: kinds of sticky note, or (⋯) the look of a text box.
		editorExtra.removeAllViews()
		editorExtra.visibility = View.GONE
		fun row(title: String? = null): LinearLayout {
			val r = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
			if (title != null) r.addView(Ui.text(c, title, 12f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 2f), 0, Ui.dp(c, 8f), 0) })
			editorExtra.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(r); setPadding(0, Ui.dp(c, 3f), 0, Ui.dp(c, 3f)) }, Ui.lp(Ui.MATCH, Ui.WRAP))
			editorExtra.visibility = View.VISIBLE
			return r
		}
		if (targetIsNote(t)) {
			val r = row()
			for ((k, name) in NOTE_ICONS.withIndex()) r.addView(noteChip(NOTE_ICON_RES[k], name, null, edCat.isEmpty() && edIcon == name) { edIcon = name; edCat = ""; fillEditorTools() })
			val cats = Store.noteCats(c)
			for (cat in cats) r.addView(noteChip(iconRes(cat.icon), cat.name, cat.colour, edCat == cat.name, {
				AlertDialog.Builder(c, R.style.MarginDialog).setTitle("Delete the kind “" + cat.name + "”?")
					.setMessage("Notes of this kind stay as they are.")
					.setPositiveButton("Delete") { _, _ -> Store.setNoteCats(c, Store.noteCats(c).filter { it.name != cat.name }); if (edCat == cat.name) edCat = ""; fillEditorTools() }
					.setNegativeButton("Cancel", null).show()
			}) { edIcon = cat.icon; edCat = cat.name; edNoteColour = cat.colour; fillEditorTools() })
			r.addView(toolText("+ New", false) { newNoteKind() })
			r.addView(sep())
			// Icon size: S standard (20 pt), M, L. The corner handle on the page sets any size.
			for ((lbl, sz) in listOf(Pair("S", 20), Pair("M", 40), Pair("L", 60))) r.addView(toolText(lbl, edNoteSize == sz) { edNoteSize = sz; fillEditorTools() })
			return
		}
		val o = inline?.second
		if (inline == null || !edShowMore || o == null) return
		fun redo() { inlineChanged(); fillEditorTools() }
		val r3 = row()
		if (kind != Obj.TYPEWRITER) {
			r3.addView(stripText("See-through", !edSolid) { edSolid = false; redo() })
			r3.addView(stripText("Solid", edSolid) { edSolid = true; redo() })
			r3.addView(sep())
		}
		r3.addView(Ui.text(c, "Font", 12f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 4f), 0, Ui.dp(c, 6f), 0) })
		for ((k, n) in listOf("Sans", "Comic", "Serif").withIndex()) r3.addView(toolText(n, edStyle.font == k) {
			edStyle.font = k; applyBase(inlineText, inlineK); redo()
		}.apply { typeface = Art.family(k) })
	}



	private fun noteChip(icon: Int, label: String, colour: Int?, on: Boolean, longClick: (() -> Unit)? = null, click: () -> Unit): View {
		val c = this
		return LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 7f), Ui.dp(c, 12f), Ui.dp(c, 7f))
			background = if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.ACCENT) else Ui.ripple(Ui.round(Color.TRANSPARENT, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.LINE), Ui.dpf(c, 10f))
			addView(ImageView(c).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(if (on) Ui.ACCENT else Ui.INK) }, LinearLayout.LayoutParams(Ui.dp(c, 18f), Ui.dp(c, 18f)).apply { rightMargin = Ui.dp(c, 6f) })
			if (colour != null) addView(View(c).apply { background = Ui.round(colour, Ui.dpf(c, 5f)) }, LinearLayout.LayoutParams(Ui.dp(c, 10f), Ui.dp(c, 10f)).apply { rightMargin = Ui.dp(c, 6f) })
			addView(Ui.text(c, label, 13f, if (on) Ui.ACCENT else Ui.INK))
			isClickable = true
			setOnClickListener { click() }
			if (longClick != null) setOnLongClickListener { longClick(); true }
			layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 6f) }
		}
	}

	/** "+ New": the user's own kind of sticky note (name, icon, colour), for every PDF. */
	private fun newNoteKind() {
		val c = this
		var icon = "Note"
		var colour = colours[0]
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0) }
		val name = EditText(c).apply { hint = "Name, e.g. Exam or Ask sir"; setSingleLine() }
		box.addView(name)
		val icons = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, Ui.dp(c, 12f), 0, 0) }
		val cols = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, Ui.dp(c, 12f), 0, 0) }
		fun build() {
			icons.removeAllViews()
			for ((k, n) in NOTE_ICONS.withIndex()) icons.addView(ImageView(c).apply {
				setImageResource(NOTE_ICON_RES[k])
				val on = icon == n
				imageTintList = ColorStateList.valueOf(if (on) Ui.ACCENT else Ui.INK)
				scaleType = ImageView.ScaleType.CENTER
				background = if (on) Ui.round(Ui.ACCENT_SOFT, Ui.dpf(c, 10f)) else Ui.ripple(null, Ui.dpf(c, 10f))
				setOnClickListener { icon = n; build() }
			}, LinearLayout.LayoutParams(Ui.dp(c, 40f), Ui.dp(c, 40f)))
			cols.removeAllViews()
			val list = colours.toMutableList()
			if (colour !in list) list.add(colour)
			for (col in list) cols.addView(View(c).apply {
				val on = col == colour
				background = Ui.ripple(Ui.round(col, Ui.dpf(c, 14f), Ui.dp(c, if (on) 3f else 1f), if (on) Ui.INK else Ui.LINE), Ui.dpf(c, 14f))
				setOnClickListener { colour = col; build() }
			}, LinearLayout.LayoutParams(Ui.dp(c, 28f), Ui.dp(c, 28f)).apply { rightMargin = Ui.dp(c, 10f) })
			cols.addView(Ui.text(c, "Other…", 14f, Ui.ACCENT).apply { setPadding(Ui.dp(c, 4f), Ui.dp(c, 6f), Ui.dp(c, 4f), Ui.dp(c, 6f)); setOnClickListener { Sheets.pickColour(c, "Note colour", colour) { col -> colour = col; build() } } })
		}
		build()
		box.addView(icons)
		box.addView(cols)
		AlertDialog.Builder(c, R.style.MarginDialog).setTitle("New kind of note").setView(box)
			.setPositiveButton("Add") { _, _ ->
				val n = name.text.toString().trim()
				if (n.isEmpty()) return@setPositiveButton
				val l = Store.noteCats(c).filter { it.name != n }.toMutableList()
				l.add(Store.NoteCat(n, icon, colour))
				Store.setNoteCats(c, l)
				edIcon = icon; edCat = n; edNoteColour = colour
				fillEditorTools()
			}
			.setNegativeButton("Cancel", null).show()
	}

	/** The text colours: black, grey, the four colours, red, blue, green, purple, your own; + adds one. */
	private fun colourPalette(anchor: View, current: Int) {
		val c = this
		val row = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 8f), Ui.dp(c, 10f), Ui.dp(c, 8f))
		}
		val holder = HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(row); background = Ui.round(Ui.PANEL, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE); elevation = Ui.dpf(c, 8f) }
		val pw = android.widget.PopupWindow(holder, minOf(root.width - Ui.dp(c, 24f), Ui.dp(c, 560f)), Ui.WRAP, false).apply { isOutsideTouchable = true; elevation = Ui.dpf(c, 8f) }
		val mine = Store.textColours(c)
		val all = ArrayList<Int>()
		all.add(TEXT_COLOURS[0]); all.add(TEXT_COLOURS[1]); for (x in colours) all.add(x); for (k in 2 until TEXT_COLOURS.size) all.add(TEXT_COLOURS[k])
		for (x in mine) if (x !in all) all.add(x)
		for (col in all) row.addView(View(c).apply {
			val on = sameColour(col, current)
			background = Ui.ripple(Ui.round(col, Ui.dpf(c, 15f), Ui.dp(c, if (on) 3f else 1f), if (on) Ui.ACCENT else Ui.LINE), Ui.dpf(c, 15f))
			isClickable = true
			setOnClickListener { pw.dismiss(); setAttr('c', col) }
			if (col in mine) setOnLongClickListener { Store.setTextColours(c, Store.textColours(c).filter { it != col }); pw.dismiss(); toast("Colour removed"); true }
		}, LinearLayout.LayoutParams(Ui.dp(c, 30f), Ui.dp(c, 30f)).apply { setMargins(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), 0) })
		row.addView(Ui.text(c, "+", 20f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
			gravity = Gravity.CENTER
			setPadding(Ui.dp(c, 12f), 0, Ui.dp(c, 8f), 0)
			setOnClickListener {
				pw.dismiss()
				Sheets.pickColour(c, "Text colour", current) { col ->
					val l = Store.textColours(c).filter { it != col }.toMutableList(); l.add(col)
					Store.setTextColours(c, l.takeLast(8))
					setAttr('c', col)
				}
			}
		})
		val loc = IntArray(2)
		editor.getLocationInWindow(loc)
		val rl = IntArray(2)
		root.getLocationInWindow(rl)
		pw.showAtLocation(root, Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, maxOf(0, loc[1] - Ui.dp(c, 58f)))
	}

	private fun sizeMenu(anchor: View, current: Int) {
		val m = PopupMenu(this, anchor)
		for ((k, pt) in PT_SIZES.withIndex()) m.menu.add(0, k, k, (if (pt == current) "✓ " else "") + pt + " pt")
		m.setOnMenuItemClickListener { item -> setAttr('p', PT_SIZES[item.itemId]); true }
		m.show()
	}

	/** Link: paste a copied place link or web address, type a web address, or remove the link. */
	private fun linkMenu(anchor: View) {
		val c = this
		val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
		val clip = try { cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(c)?.toString() } catch (_: Throwable) { null }
		val pasted = NoteLink.fromClip(clip)
		val m = PopupMenu(c, anchor)
		if (pasted != null) m.menu.add(0, 1, 0, "Paste link: " + pasted.chip(cur?.book?.key))
		else m.menu.add(0, 9, 0, "Copy a link first (long-press → Copy link)").isEnabled = false
		m.menu.add(0, 2, 1, "Website address…")
		if (edLink != null) m.menu.add(0, 3, 2, "Remove the link")
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				1 -> { edLink = pasted; edLinkChanged = true; fillEditorAttach(); fillEditorTools() }
				2 -> {
					val e = EditText(c).apply { hint = "https://"; setSingleLine(); inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI; setText(if (edLink?.isWeb == true) edLink?.url else "") }
					val pad = FrameLayout(c).apply { setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0); addView(e) }
					AlertDialog.Builder(c, R.style.MarginDialog).setTitle("Link to a website").setView(pad)
						.setPositiveButton("OK") { _, _ ->
							var u = e.text.toString().trim()
							if (u.isNotEmpty()) {
								if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
								edLink = NoteLink('u', url = u); edLinkChanged = true; fillEditorAttach(); fillEditorTools()
							}
						}
						.setNegativeButton("Cancel", null).show()
				}
				3 -> { edLink = null; edLinkChanged = true; fillEditorAttach(); fillEditorTools() }
			}
			true
		}
		m.show()
	}

	private fun pickNoteFile() {
		val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
		noteFilePickerOpen = true
		try { startActivityForResult(i, REQ_NOTE_FILE) } catch (_: Throwable) { noteFilePickerOpen = false; toast("No file picker") }
	}

	private fun fillEditorAttach() {
		fillEditorPics()
		val c = this
		editorLinks.removeAllViews()
		fun chip(icon: Int, label: String, remove: () -> Unit) = editorLinks.addView(LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.round(Ui.GROUND, Ui.dpf(c, 14f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 8f), Ui.dp(c, 3f), Ui.dp(c, 2f), Ui.dp(c, 3f))
			addView(ImageView(c).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(Ui.ACCENT) }, LinearLayout.LayoutParams(Ui.dp(c, 16f), Ui.dp(c, 16f)).apply { rightMargin = Ui.dp(c, 5f) })
			addView(Ui.text(c, label, 13f, Ui.INK).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.END; maxWidth = Ui.dp(c, 200f) })
			addView(ImageView(c).apply { setImageResource(R.drawable.ic_close_s); scaleType = ImageView.ScaleType.CENTER; setOnClickListener { remove() } }, LinearLayout.LayoutParams(Ui.dp(c, 28f), Ui.dp(c, 28f)))
		}, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 6f) })
		for ((k, n) in edOldFiles.withIndex()) if (k !in edRemovedFiles) chip(R.drawable.ic_attach, n) { edRemovedFiles.add(k); fillEditorAttach() }
		for (f in edNewFiles.toList()) chip(R.drawable.ic_attach, f.second) { edNewFiles.remove(f); fillEditorAttach() }
		edLink?.let { l -> chip(R.drawable.ic_link, l.chip(cur?.book?.key)) { edLink = null; edLinkChanged = true; fillEditorAttach(); fillEditorTools() } }
		(editorLinks.parent as View).visibility = if (editorLinks.childCount > 0) View.VISIBLE else View.GONE
	}

	private fun fillEditorPics() {
		val c = this
		editorPics.removeAllViews()
		fun thumb(bm: Bitmap?, remove: () -> Unit) {
			val f = FrameLayout(c)
			f.addView(ImageView(c).apply {
				setImageBitmap(bm); scaleType = ImageView.ScaleType.CENTER_CROP; background = Ui.round(Ui.GROUND, Ui.dpf(c, 6f)); clipToOutline = true
				if (bm != null) setOnClickListener { showViewer(listOf(bm), 0) }
			}, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
			f.addView(ImageView(c).apply {
				setImageResource(R.drawable.ic_close_w)
				background = Ui.round(0xAA000000.toInt(), Ui.dpf(c, 10f))
				setOnClickListener { remove() }
			}, FrameLayout.LayoutParams(Ui.dp(c, 20f), Ui.dp(c, 20f), Gravity.TOP or Gravity.END))
			editorPics.addView(f, LinearLayout.LayoutParams(Ui.dp(c, 60f), Ui.dp(c, 60f)).apply { rightMargin = Ui.dp(c, 8f) })
		}
		for ((k, bm) in edOldPics.withIndex()) if (k !in edRemoved) thumb(bm) { edRemoved.add(k); fillEditorPics(); inlineChanged() }
		for (bm in edNewPics.toList()) thumb(bm) { edNewPics.remove(bm); fillEditorPics(); inlineChanged() }
		(editorPics.parent as View).visibility = if (editorPics.childCount > 0) View.VISIBLE else View.GONE
	}

	private fun closeEditor(save: Boolean) {
		if (editor.visibility != View.VISIBLE) return
		val t = editTarget
		val inl = inline
		val et = curEdit()
		val raw = et.text?.toString() ?: ""
		val text = raw.trimEnd()
		val st = TextStyle.fromSpanned(et.text ?: android.text.SpannableString(""), edStyle)
		st.spans.removeAll { it.start >= text.length }
		for (sp in st.spans) if (sp.end > text.length) sp.end = text.length
		editor.visibility = View.GONE
		editTarget = null
		(getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(et.windowToken, 0)
		if (inl != null) endInline()
		val d = cur
		val e = d?.engine
		val wasExisting = inlineExisting
		inlineExisting = 0
		if (d == null || e == null || !save || t == null || (inl != null && text.isBlank() && t is EditTarget.NewObj)) {
			pages.editPreview = null
			if (wasExisting != 0) applyFilter()
			updateSelBar()
			return
		}
		// The saved object replaces the preview when its page is drawn again.
		if (inl != null) {
			inl.second.text = text; inl.second.style = st
			pages.previewText = true
			pages.editPreview = inl
			if (wasExisting != 0) e.setDrawFilter(0, emptySet()) { }
		}
		Store.setLastStyle(this, styleKey(t), st)
		val pics = edNewPics.map { Art.jpeg(it) }
		val sizeNow = (t as? EditTarget.Existing)?.an?.let { if (it.isNote) Math.round(it.rect.width()) else null }
		val noteSize = if (targetIsNote(t) && (t is EditTarget.NewNote || sizeNow != edNoteSize)) edNoteSize else null
		if (targetIsNote(t)) Store.setNoteSize(this, edNoteSize)
		val ex = PdfEngine.Extras(edLink, edLinkChanged, if (targetIsNote(t)) edCat else null, edNewFiles.map { it.first }, edRemovedFiles.toList(), noteSize)
		val hasContent = text.isNotEmpty() || pics.isNotEmpty() || edNewFiles.isNotEmpty() || edLink != null
		when (t) {
			is EditTarget.HighlightNote ->
				e.addMarkup(t.page, t.type, t.quads, t.colour, text.ifEmpty { null }, st, pics, ex) { list, id ->
					edited(d, t.page, list, if (hasContent) "Note added" else "Highlighted", { nid -> if (nid != 0 && hasContent) pages.selectAnnotById(t.page, nid) }, id)
				}
			is EditTarget.NewNote -> {
				if (!hasContent) return
				e.addNote(t.page, t.x, t.y, edNoteColour, text, st, edIcon, pics, ex) { list, id -> edited(d, t.page, list, "Note added", null, id) }
				if (tool == Tool.NOTE) setTool(Tool.NONE)
			}
			is EditTarget.Reply -> if (text.isNotEmpty()) e.addReply(t.page, t.parentId, text) { list, _ -> edited(d, t.page, list, "Reply added", { pages.selectAnnotById(t.page, t.parentId) }) }
			is EditTarget.NewObj -> {
				val o = inl?.second ?: t.o
				o.text = text; o.style = st; o.design = edDesign; o.solid = edSolid
				saveObjLook(o)
				e.addObj(t.page, o, pics, ex) { list, id -> edited(d, t.page, list, "Added", { nid -> if (nid != 0 && cur === d && inline == null && !(d === noteDoc && o.kind == Obj.TYPEWRITER)) pages.selectAnnotById(t.page, nid) }, id) }
			}
			is EditTarget.Existing -> {
				val an = t.an
				val removed = edRemoved.sortedDescending()
				fun more(id: Int) {
					for (k in removed) e.removePicture(t.page, id, k) { list, _ -> edited(d, t.page, list, null) }
					if (pics.isNotEmpty()) e.addPictures(t.page, id, pics) { list, _ -> edited(d, t.page, list, null) }
					if (!ex.empty) e.setExtras(t.page, id, ex) { list, _ -> edited(d, t.page, list, null) }
				}
				val o0 = an.obj
				if (o0 != null) {
					val o = inl?.second ?: o0.copy()
					o.text = text; o.style = st; o.design = edDesign; o.solid = edSolid
					saveObjLook(o)
					e.updateObj(t.page, an.id, o) { list, nid ->
						if (list != null && nid != 0) more(nid)
						edited(d, t.page, list, "Changed", { n -> if (n != 0) pages.selectAnnotById(t.page,n) }, nid)
					}
				} else {
					e.setText(t.page, an.id, text, st) { list, _ -> edited(d, t.page, list, "Changed") }
					if (an.isNote && (edIcon != an.icon || edNoteColour != an.color)) e.setIcon(t.page, an.id, edIcon, if (edNoteColour != an.color) edNoteColour else null) { list, _ -> edited(d, t.page, list, null) }
					more(an.id)
				}
			}
		}
	}

	/** The next text box starts with this one's look. */
	private fun saveObjLook(o: Obj) {
		if (o.kind == Obj.CALLOUT) return
		Store.setLastSolid(this, if (o.kind == Obj.TYPEWRITER) "typewriter" else "textbox", o.solid)
	}

	/* ---------- PageSlider.Listener ---------- */

	override fun onSeekStart() { pages.fastMode = true }

	override fun onSeek(page: Int) {
		pages.goToPage(page)
		subView.text = "Page " + (page + 1) + " of " + (cur?.engine?.pageCount ?: 0)
	}

	override fun onSeekEnd(page: Int) {
		pages.goToPage(page)
		pages.fastMode = false
	}

	/* ---------- bars ---------- */

	private fun updateSub() {
		val d = cur ?: return
		val e = d.engine ?: return
		if (!d.opened) return
		val p = pages.page
		var s = if (pages.pagesPerScreen == 2 && p + 1 < e.pageCount) "Pages " + (p + 1) + "–" + (p + 2) + " of " + e.pageCount else "Page " + (p + 1) + " of " + e.pageCount
		if (d.totalNotes > 0) s += " · " + d.totalNotes + (if (d.totalNotes == 1) " note" else " notes")
		if (d.saving) s += " · Saving…" else if (d.saveProblemShown) s += " · Save failed · Retry" else if (e.dirty || e.pendingEdits) s += " · Not saved yet" else if (d.savedOnce) s += " · Saved"
		if (d === noteDoc) s = "Notebook · $s"
		subView.text = s
	}

	private fun showBars(show: Boolean) {
		val changed = show != barsShown
		barsShown = show
		mainPages.marginMarkers = show && Store.marginMarkers(this)
		placeNotebookPane()
		applyBarGeometry(changed)
	}

	private fun applyBarGeometry(animate: Boolean = false) {
		fun place(v: View, x: Float, y: Float) {
			v.animate().cancel()
			v.visibility = View.VISIBLE
			if (animate) v.animate().translationX(x).translationY(y).setDuration(180).start()
			else { v.translationX = x; v.translationY = y }
		}
		place(topWrap, 0f, if (barsShown) 0f else -topWrap.height.toFloat())
		place(bottomBar, 0f, if (barsShown) 0f else bottomBar.height.toFloat())
		if (slider.vertical) {
			place(slider, if (barsShown) 0f else Ui.dpf(this, 48f), 0f)
			sliderMargins()
		} else { slider.animate().cancel(); slider.translationX = 0f; slider.translationY = 0f; slider.visibility = View.VISIBLE }
		if (undoBar.visibility == View.VISIBLE) undoBar.translationY = -(if (barsShown) bottomBar.height.toFloat() else 0f) - Ui.dpf(this, 10f)
	}

	/** The page slider along the bottom (in the bottom bar) or down the right edge (Settings). */
	private fun placeSlider() {
		val v = Store.sliderVertical(this)
		(slider.parent as? ViewGroup)?.removeView(slider)
		slider.vertical = v
		slider.visibility = View.VISIBLE
		slider.translationX = 0f
		if (v) {
			root.addView(slider, root.indexOfChild(topWrap), FrameLayout.LayoutParams(Ui.dp(this, 140f), Ui.MATCH, Gravity.END))
			sliderMargins()
			if (!barsShown) slider.translationX = Ui.dpf(this, 48f)
		} else bottomBar.addView(slider, 1, Ui.lp(Ui.MATCH, Ui.dp(this, 46f)))
	}

	/** Vertical slider: between the top and bottom bars, beside a docked panel. */
	private fun sliderMargins() {
		val lp = slider.layoutParams as? FrameLayout.LayoutParams ?: return
		slider.visibility = if (!barsShown || panel.visibility == View.VISIBLE && !isWide()) View.INVISIBLE else View.VISIBLE
		val t = topWrap.height + Ui.dp(this, 10f)
		val b = bottomBar.height + Ui.dp(this, 10f)
		val rm = when { notesOpen() && !noteFloat -> noteBox.layoutParams.width; panel.visibility == View.VISIBLE -> panel.layoutParams.width; else -> 0 }
		if (lp.topMargin != t || lp.bottomMargin != b || lp.rightMargin != rm) { lp.topMargin = t; lp.bottomMargin = b; lp.rightMargin = rm; slider.layoutParams = lp }
	}

	private fun applyColourToBars() {
		val c = if (colourOf(cur) >= Store.NIGHT) 0xFF1A1917.toInt() else Ui.PANEL
		window.statusBarColor = c
		if (android.os.Build.VERSION.SDK_INT >= 23) {
			@Suppress("DEPRECATION")
			window.decorView.systemUiVisibility = if (c == Ui.PANEL) View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR else 0
		}
	}

	/* ---------- the side panel ---------- */

	/** Wide screens (the Fire in landscape) keep the panel beside the pages instead of over them. */
	private fun isWide() = resources.displayMetrics.widthPixels / resources.displayMetrics.density >= 900f

	/**
	 * The same button opens and closes: tapping it while its own tab is showing closes the panel;
	 * tapping it while another tab is showing switches to its tab.
	 */
	private fun togglePanel(t: Int) {
		val mine = if (t == P_SEARCH) panelTab == P_SEARCH else panelTab != P_SEARCH
		if (panel.visibility == View.VISIBLE && mine) closePanel() else openPanel(t)
	}

	private fun openPanel(t: Int) {
		if (cur?.opened != true) return
		if (notesOpen() && !noteFloat) hideNotebook()
		val wasOpen = panel.visibility == View.VISIBLE
		panel.visibility = View.VISIBLE
		val lp = panel.layoutParams as FrameLayout.LayoutParams
		lp.width = panelWidth()
		panel.layoutParams = lp
		if (!wasOpen) panel.elevation = Ui.dpf(this, 3f)
		placeNotebookPane()
		showBars(true)
		showPanelTab(t)
	}

	private fun closePanel() {
		panel.visibility = View.GONE
		hideKeyboard()
		placeNotebookPane()
	}

	private fun showPanelTab(t: Int) {
		panelTab = t
		if (t != P_SEARCH) lastSideTab = t
		for ((i, v) in panelTabs.withIndex()) {
			v.setTextColor(if (i == t) Ui.ACCENT else Ui.MUTED)
			v.paintFlags = if (i == t) v.paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG else v.paintFlags and android.graphics.Paint.UNDERLINE_TEXT_FLAG.inv()
		}
		panelBody.removeAllViews()
		val d = cur ?: return
		if (!d.opened) return
		when (t) {
			P_CONTENTS -> showOutline(d)
			P_NOTES -> showNotes(d)
			P_PAGES -> showPages(d)
			else -> showSearch(d)
		}
	}

	private fun padded(s: String) = Ui.text(this, s, 14f, Ui.MUTED).apply { setPadding(Ui.dp(context, 20f), Ui.dp(context, 20f), Ui.dp(context, 20f), 0) }

	private fun jumpTo(page: Int) {
		pages.goToPage(page)
		if (!isWide()) closePanel()
	}

	private fun showOutline(d: Doc) {
		val items = d.outline
		if (items == null) {
			panelBody.addView(padded("Loading contents…"))
			d.engine?.outline { list ->
				d.outline = list
				if (cur === d && panel.visibility == View.VISIBLE && panelTab == P_CONTENTS) showPanelTab(P_CONTENTS)
			}
			return
		}
		if (items.isEmpty()) { panelBody.addView(padded("This PDF has no contents list.")); return }
		val cx = this
		// The chapter you are in: the last entry at or before the current page.
		val here = items.indexOfLast { it.page in 0..pages.page }
		fun hasKids(i: Int) = i + 1 < items.size && items[i + 1].depth > items[i].depth
		// At first only chapters show, plus the way down to where you are; ▸ opens the parts of a chapter.
		if (!d.openSet) {
			d.openSet = true
			if (here >= 0) { var dep = items[here].depth; for (k in here downTo 0) if (items[k].depth < dep) { d.open.add(k); dep = items[k].depth } }
		}
		val vis = ArrayList<Int>()
		fun rebuild() {
			vis.clear()
			var hide = -1
			for (i in items.indices) {
				val dp = items[i].depth
				if (hide >= 0 && dp > hide) continue
				hide = -1
				vis.add(i)
				if (hasKids(i) && i !in d.open) hide = dp
			}
		}
		rebuild()
		val lv = ListView(cx).apply { divider = null; selector = Ui.ripple(null) }
		val ad = object : BaseAdapter() {
			override fun getCount() = vis.size
			override fun getItem(p: Int) = vis[p]
			override fun getItemId(p: Int) = p.toLong()
			override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
				val i = vis[p]
				val it = items[i]
				val row = (cv as? LinearLayout) ?: LinearLayout(cx).apply {
					orientation = LinearLayout.HORIZONTAL
					gravity = Gravity.CENTER_VERTICAL
					minimumHeight = Ui.dp(cx, 44f)
					addView(ImageView(cx).apply { scaleType = ImageView.ScaleType.CENTER; background = Ui.ripple(null, Ui.dpf(cx, 16f)) }, LinearLayout.LayoutParams(Ui.dp(cx, 32f), Ui.dp(cx, 32f)).apply { rightMargin = Ui.dp(cx, 4f) })
					addView(Ui.text(cx, "", 14.5f), Ui.lp(0, Ui.WRAP, 1f))
					addView(Ui.text(cx, "", 12.5f, Ui.MUTED))
				}
				val chev = row.getChildAt(0) as ImageView
				if (hasKids(i)) {
					chev.setImageResource(if (i in d.open) R.drawable.ic_chev_d else R.drawable.ic_chev_r)
					chev.visibility = View.VISIBLE
					chev.setOnClickListener { if (!d.open.remove(i)) d.open.add(i); rebuild(); notifyDataSetChanged() }
				} else { chev.setImageDrawable(null); chev.visibility = View.INVISIBLE; chev.setOnClickListener(null) }
				val t = row.getChildAt(1) as TextView
				t.text = it.title
				t.typeface = if (it.depth == 0) Ui.SANS_MEDIUM else Ui.SANS
				t.setTextColor(if (i == here) Ui.ACCENT else Ui.INK)
				row.setBackgroundColor(if (i == here) Ui.ACCENT_SOFT else Color.TRANSPARENT)
				(row.getChildAt(2) as TextView).text = if (it.page >= 0) (it.page + 1).toString() else ""
				row.setPadding(Ui.dp(cx, 8f + 16f * minOf(it.depth, 5)), Ui.dp(cx, 6f), Ui.dp(cx, 20f), Ui.dp(cx, 6f))
				return row
			}
		}
		lv.adapter = ad
		lv.setOnItemClickListener { _, _, p, _ ->
			val i = vis[p]
			val it = items[i]
			if (it.page >= 0) jumpTo(it.page)
			else if (hasKids(i)) { if (!d.open.remove(i)) d.open.add(i); rebuild(); ad.notifyDataSetChanged() }
		}
		panelBody.addView(lv)
		val pos = vis.indexOf(here)
		if (pos > 3) lv.setSelection(pos - 3)
	}

	/* ----- Notes ----- */

	private fun noteMatches(it: PdfEngine.NoteItem): Boolean {
		val a = it.annot
		return when (notesFilter) {
			0 -> true
			in 1..4 -> sameColour(a.color, colours[notesFilter - 1])
			5 -> a.isNote || (a.isMarkup && a.contents.isNotBlank()) || (a.obj?.isText == true)
			6 -> a.isMarkup
			7 -> a.isInk || a.isShape
			8 -> a.pics > 0 || a.isPicture
			9 -> a.isAttachment
			in 100..199 -> a.obj?.tag == tagList.getOrNull(notesFilter - 100)?.name
			else -> true
		}
	}

	private fun kindLabel(a: PdfEngine.Annot) = when {
		a.isAttachment -> "File: " + a.fileName
		a.isPicture -> "Picture"
		a.obj?.kind == Obj.STAMP -> "Stamp: " + (a.obj?.label ?: "")
		a.obj?.kind == Obj.TEXTBOX -> "Text box"
		a.obj?.kind == Obj.TYPEWRITER -> "Typewriter"
		a.isShape -> "Shape"
		a.type == PDFAnnotation.TYPE_STRIKE_OUT -> "Strike-out"
		a.type == PDFAnnotation.TYPE_SQUIGGLY -> "Squiggly"
		a.isCallout -> "Callout"
		a.isNote -> "Note"
		a.isInk -> "Pen"
		a.type == PDFAnnotation.TYPE_UNDERLINE -> "Underline"
		a.type == PDFAnnotation.TYPE_HIGHLIGHT -> "Highlight"
		else -> "Mark"
	}

	private fun showNotes(d: Doc) {
		val c = this
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		// Filters.
		val chips = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(c, 12f), Ui.dp(c, 10f), Ui.dp(c, 12f), Ui.dp(c, 6f)) }
		val names = Store.colourNames(c)
		fun chip(label: String?, colour: Int?, idx: Int): View = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			val on = notesFilter == idx
			background = Ui.ripple(Ui.round(if (on) Ui.ACCENT_SOFT else Color.TRANSPARENT, Ui.dpf(c, 14f), Ui.dp(c, 1f), if (on) Ui.ACCENT else Ui.LINE), Ui.dpf(c, 14f))
			setPadding(Ui.dp(c, 10f), Ui.dp(c, 5f), Ui.dp(c, 10f), Ui.dp(c, 5f))
			if (colour != null) addView(View(c).apply { background = Ui.round(colour, Ui.dpf(c, 6f)) }, LinearLayout.LayoutParams(Ui.dp(c, 12f), Ui.dp(c, 12f)).apply { if (!label.isNullOrEmpty()) rightMargin = Ui.dp(c, 6f) })
			if (!label.isNullOrEmpty()) addView(Ui.text(c, label, 13f, if (on) Ui.ACCENT else Ui.INK))
			isClickable = true
			setOnClickListener { notesFilter = idx; showPanelTab(P_NOTES) }
			layoutParams = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { rightMargin = Ui.dp(c, 6f) }
		}
		chips.addView(chip("All", null, 0))
		for (i in 0..3) chips.addView(chip(names[i], colours[i], i + 1))
		chips.addView(chip("With notes", null, 5))
		chips.addView(chip("Highlights", null, 6))
		chips.addView(chip("Pen & shapes", null, 7))
		chips.addView(chip("Pictures", null, 8))
		chips.addView(chip("Files", null, 9))
		// Callout labels used in this PDF.
		tagList = Store.tags(c)
		val used = d.notes?.mapNotNull { it.annot.obj?.tag?.takeIf { t -> t.isNotEmpty() } }?.toSet() ?: emptySet()
		for ((k, tg) in tagList.withIndex()) if (tg.name in used || notesFilter == 100 + k) chips.addView(chip(tg.name, tg.colour, 100 + k))
		box.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(chips) })
		// Actions.
		val acts = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(c, 20f), 0, Ui.dp(c, 8f), 0) }
		val status = Ui.text(c, "", 12.5f, Ui.MUTED)
		notesStatus = status
		acts.addView(status, Ui.lp(0, Ui.WRAP, 1f))
		acts.addView(Ui.icon(c, R.drawable.ic_copy, Ui.INK, 40f) { copy(notesText(d)) })
		acts.addView(Ui.icon(c, R.drawable.ic_share, Ui.INK, 40f) { Images.shareText(this, notesText(d), d.title) })
		box.addView(acts)
		box.addView(Ui.line(c))
		// List: "CHAPTER · PAGE n" headers and notes.
		val rows = ArrayList<Any>()
		if (d.outline == null) d.engine?.outline { l -> d.outline = l; if (cur === d && panel.visibility == View.VISIBLE && panelTab == P_NOTES) showPanelTab(P_NOTES) }
		fun rebuild() {
			rows.clear()
			val list = d.notes ?: emptyList<PdfEngine.NoteItem>()
			var lastPage = -1
			for (it in list) if (noteMatches(it)) {
				if (it.page != lastPage) { rows.add(it.page); lastPage = it.page }
				rows.add(it)
			}
			val shown = rows.count { it is PdfEngine.NoteItem }
			status.text = when {
				!d.notesDone -> "Loading notes… $shown"
				list.isEmpty() -> "No notes yet. Highlight text or add a note."
				else -> "$shown of " + list.size
			}
		}
		val lv = ListView(c).apply { divider = null; selector = Ui.ripple(null) }
		val ad = object : BaseAdapter() {
			override fun getCount() = rows.size
			override fun getItem(p: Int) = rows[p]
			override fun getItemId(p: Int) = p.toLong()
			override fun getViewTypeCount() = 2
			override fun getItemViewType(p: Int) = if (rows[p] is Int) 0 else 1
			override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
				val r = rows[p]
				if (r is Int) {
					val tv = (cv as? TextView) ?: Ui.text(c, "", 12f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 20f), Ui.dp(c, 14f), Ui.dp(c, 20f), Ui.dp(c, 4f)) }
					val ch = d.outline?.lastOrNull { o -> o.page in 0..r }?.title?.trim()
					tv.text = (if (ch.isNullOrEmpty()) "" else ch.uppercase() + " · ") + "PAGE " + (r + 1)
					return tv
				}
				val it = r as PdfEngine.NoteItem
				val row = (cv as? LinearLayout) ?: LinearLayout(c).apply {
					orientation = LinearLayout.HORIZONTAL
					setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), Ui.dp(c, 8f))
					addView(View(c), LinearLayout.LayoutParams(Ui.dp(c, 4f), Ui.MATCH).apply { rightMargin = Ui.dp(c, 12f) })
					val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
					col.addView(Ui.text(c, "", 14f).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END })
					col.addView(Ui.text(c, "", 14f, Ui.ACCENT).apply { maxLines = 4; ellipsize = TextUtils.TruncateAt.END; setPadding(0, Ui.dp(c, 4f), 0, 0) })
					addView(col, Ui.lp(0, Ui.WRAP, 1f))
				}
				row.getChildAt(0).background = Ui.round(it.annot.color, Ui.dpf(c, 2f))
				val col = row.getChildAt(1) as LinearLayout
				val q = col.getChildAt(0) as TextView
				val note = col.getChildAt(1) as TextView
				val a = it.annot
				if (it.quote.isNotEmpty()) { q.text = "“" + it.quote + "”"; q.setTypeface(Ui.SERIF, Typeface.ITALIC); q.setTextColor(Ui.INK) }
				else { q.text = kindLabel(a); q.typeface = Ui.SANS_MEDIUM; q.setTextColor(Ui.MUTED) }
				val nt = a.text
				note.text = nt
				note.visibility = if (nt.isBlank() || (it.quote.isEmpty() && a.isInk)) View.GONE else View.VISIBLE
				return row
			}
		}
		notesAdapter = ad
		lv.adapter = ad
		lv.setOnItemClickListener { _, _, p, _ ->
			val r = rows[p]
			if (r is Int) jumpTo(r)
			else if (r is PdfEngine.NoteItem) { jumpTo(r.page); pages.selectAnnotById(r.page, r.annot.id) }
		}
		box.addView(lv, Ui.lp(Ui.MATCH, 0, 1f))
		panelBody.addView(box)
		if (d.notes == null) {
			d.notes = ArrayList()
			d.notesDone = false
			d.notesToken?.stopped = true
			d.notesToken = d.engine?.allNotes({ _, items ->
				d.notes?.addAll(items)
				if (cur === d && panelTab == P_NOTES) { rebuild(); ad.notifyDataSetChanged() }
			}, {
				d.notesDone = true
				if (cur === d && panelTab == P_NOTES) { rebuild(); ad.notifyDataSetChanged() }
			})
		}
		rebuild()
		ad.notifyDataSetChanged()
	}

	/** All notes as text, for copying or sending (WhatsApp, email…). */
	private fun notesText(d: Doc): String {
		val sb = StringBuilder()
		sb.append("# ").append(d.title).append("\n")
		var last = -1
		for (it in d.notes ?: emptyList<PdfEngine.NoteItem>()) {
			if (!noteMatches(it)) continue
			val a = it.annot
			val nt = a.text.trim()
			if (it.quote.isEmpty() && nt.isEmpty()) continue
			if (it.page != last) {
				val ch = d.outline?.lastOrNull { o -> o.page in 0..it.page }?.title?.trim()
				sb.append("\n## ").append(if (ch.isNullOrEmpty()) "" else "$ch · ").append("Page ").append(it.page + 1).append("\n"); last = it.page
			}
			if (it.quote.isNotEmpty()) sb.append("> ").append(it.quote.replace("\n", " ")).append("\n")
			if (nt.isNotEmpty()) sb.append(if (it.quote.isNotEmpty()) "  " else "- ").append(nt).append("\n")
		}
		return sb.toString()
	}

	/* ----- Pages ----- */

	private fun showPages(d: Doc) {
		val e = d.engine ?: return
		val c = this
		val n = e.pageCount
		val thumbW = Ui.dp(c, 96f)
		val previewView = if (d === noteDoc) notePages else mainPages
		val grid = GridView(c).apply {
			numColumns = GridView.AUTO_FIT
			columnWidth = Ui.dp(c, 104f)
			stretchMode = GridView.STRETCH_COLUMN_WIDTH
			horizontalSpacing = Ui.dp(c, 8f)
			verticalSpacing = Ui.dp(c, 12f)
			setPadding(Ui.dp(c, 12f), Ui.dp(c, 12f), Ui.dp(c, 12f), Ui.dp(c, 12f))
			clipToPadding = false
			selector = Ui.ripple(null)
		}
		val asked = HashSet<Int>()
		grid.adapter = object : BaseAdapter() {
			override fun getCount() = n
			override fun getItem(p: Int) = p
			override fun getItemId(p: Int) = p.toLong()
			override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
				val cell = (cv as? LinearLayout) ?: LinearLayout(c).apply {
					orientation = LinearLayout.VERTICAL
					gravity = Gravity.CENTER_HORIZONTAL
					val f = FrameLayout(c)
					f.addView(ImageView(c).apply { scaleType = ImageView.ScaleType.FIT_CENTER }, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
					f.addView(View(c).apply { background = Ui.round(Ui.MARK, Ui.dpf(c, 5f), Ui.dp(c, 2f), Color.WHITE) },
						FrameLayout.LayoutParams(Ui.dp(c, 12f), Ui.dp(c, 12f), Gravity.TOP or Gravity.END).apply { setMargins(0, Ui.dp(c, 4f), Ui.dp(c, 4f), 0) })
					addView(f, LinearLayout.LayoutParams(Ui.MATCH, Ui.dp(c, 128f)))
					addView(Ui.text(c, "", 12f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 4f), 0, 0) })
					layoutParams = AbsListView.LayoutParams(Ui.MATCH, Ui.WRAP)
				}
				val f = cell.getChildAt(0) as FrameLayout
				val img = f.getChildAt(0) as ImageView
				val here = p == pages.page
				f.background = Ui.round(Color.WHITE, Ui.dpf(c, 4f), Ui.dp(c, if (here) 2f else 1f), if (here) Ui.ACCENT else Ui.LINE)
				f.getChildAt(1).visibility = if (p < d.noteCounts.size && d.noteCounts[p] > 0) View.VISIBLE else View.GONE
				val lbl = cell.getChildAt(1) as TextView
				lbl.text = (p + 1).toString()
				lbl.setTextColor(if (here) Ui.ACCENT else Ui.MUTED)
				img.tag = p
				val bm = d.pageThumbs.get(p) ?: previewView.copyPreview(p, thumbW)?.also { d.pageThumbs.put(p, it) }
				img.setImageBitmap(bm)
				if (bm == null && asked.add(p)) {
					val revision = d.thumbRevision
					e.post(e.RenderJob(p, thumbW, null, PdfEngine.P_PREFETCH) { _, b ->
						asked.remove(p)
						if (b == null) return@RenderJob
						if (d.engine !== e || revision != d.thumbRevision) { b.recycle(); return@RenderJob }
						d.pageThumbs.put(p, b)
						if (img.tag == p) img.setImageBitmap(b)
					})
				}
				return cell
			}
		}
		grid.setOnItemClickListener { _, _, p, _ -> jumpTo(p) }
		panelBody.addView(grid)
		grid.setSelection(maxOf(0, pages.page - 3))
	}

	/* ----- Search ----- */

	private fun showSearch(d: Doc) {
		val c = this
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		val e = EditText(c).apply {
			hint = "Search in this PDF"
			setSingleLine()
			imeOptions = EditorInfo.IME_ACTION_SEARCH
			background = Ui.round(Color.WHITE, Ui.dpf(c, 10f), Ui.dp(c, 1f), Ui.LINE)
			setPadding(Ui.dp(c, 14f), Ui.dp(c, 10f), Ui.dp(c, 14f), Ui.dp(c, 10f))
			setText(d.query)
			setSelection(text.length)
			setOnEditorActionListener { _, action, ev ->
				if (action == EditorInfo.IME_ACTION_SEARCH || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { runSearch(text.toString()); true } else false
			}
		}
		searchBox = e
		box.addView(e, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { setMargins(Ui.dp(c, 16f), Ui.dp(c, 14f), Ui.dp(c, 16f), Ui.dp(c, 6f)) })
		val status = Ui.text(c, if (d.hits.isEmpty()) "" else d.hits.size.toString() + " results", 12.5f, Ui.MUTED).apply { setPadding(Ui.dp(c, 20f), Ui.dp(c, 4f), Ui.dp(c, 20f), Ui.dp(c, 8f)) }
		searchStatus = status
		box.addView(status)
		val lv = ListView(c).apply { divider = null; selector = Ui.ripple(null) }
		val ad = object : BaseAdapter() {
			override fun getCount() = d.hits.size
			override fun getItem(p: Int) = d.hits[p]
			override fun getItemId(p: Int) = p.toLong()
			override fun getView(p: Int, cv: View?, parent: ViewGroup?): View {
				val h = d.hits[p]
				val row = (cv as? LinearLayout) ?: LinearLayout(c).apply {
					orientation = LinearLayout.VERTICAL
					setPadding(Ui.dp(c, 20f), Ui.dp(c, 10f), Ui.dp(c, 20f), Ui.dp(c, 10f))
					addView(Ui.text(c, "", 12f, Ui.ACCENT, Ui.SANS_MEDIUM))
					addView(Ui.text(c, "", 14f).apply { setPadding(0, Ui.dp(c, 4f), 0, 0); maxLines = 3 })
				}
				(row.getChildAt(0) as TextView).text = "Page " + (h.page + 1)
				(row.getChildAt(1) as TextView).text = marked(h.snippet.ifEmpty { "…" }, d.query)
				return row
			}
		}
		hitsAdapter = ad
		lv.adapter = ad
		lv.setOnItemClickListener { _, _, p, _ ->
			val h = d.hits[p]
			pages.showHit(h.page, h.quads)
			if (!isWide()) closePanel()
		}
		box.addView(lv, Ui.lp(Ui.MATCH, 0, 1f))
		panelBody.addView(box)
		if (d.query.isEmpty()) {
			e.requestFocus()
			e.postDelayed({ (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(e, 0) }, 150)
		}
	}

	private fun marked(s: String, q: String): CharSequence {
		val sp = SpannableString(s)
		if (q.isEmpty()) return sp
		var i = s.indexOf(q, 0, true)
		while (i >= 0) {
			sp.setSpan(BackgroundColorSpan(0x66F2B33D), i, i + q.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
			sp.setSpan(StyleSpan(Typeface.BOLD), i, i + q.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
			i = s.indexOf(q, i + q.length, true)
		}
		return sp
	}

	private fun runSearch(q0: String) {
		val d = cur ?: return
		val e = d.engine ?: return
		val q = q0.trim()
		d.token?.stopped = true
		d.hits.clear()
		hitsAdapter?.notifyDataSetChanged()
		pages.clearHits()
		slider.setHits(BooleanArray(0))
		d.query = q
		searchBox?.let { if (it.text.toString() != q) it.setText(q) }
		hideKeyboard()
		if (q.isEmpty()) { searchStatus?.text = ""; return }
		searchStatus?.text = "Searching…"
		val from = pages.page
		d.token = e.search(q, from,
			{ h -> d.hits.add(h); if (cur === d) { hitsAdapter?.notifyDataSetChanged(); if (d.hits.size % 20 == 1) slider.setHits(sliderHits(d)) } },
			{ done, n -> if (cur === d) searchStatus?.text = "Searching… " + done + " / " + n + " pages · " + d.hits.size + " found" },
			{ found -> if (cur === d) { slider.setHits(sliderHits(d)); searchStatus?.text = if (found == 0) "No results" else found.toString() + (if (found == 1) " result" else " results") + " (from page " + (from + 1) + ")" } })
	}

	private fun hideKeyboard() {
		val e = searchBox ?: return
		(getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(e.windowToken, 0)
	}

	/* ---------- View, Go to page, More ---------- */


	/** Layout of the PDF that is open now (the button at the top). */
	private fun layoutSheet() {
		val d = cur ?: return
		if (!d.opened) return
		val c = this
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		val opts = listOf(Triple("Scroll", "Pages one below the other", Store.SCROLL), Triple("Single page", "One page at a time, swipe sideways", Store.SINGLE), Triple("Two pages", "Two pages side by side", Store.TWO))
		var dlg: Dialog? = null
		for ((name, sub, mode) in opts) {
			val on = d.layout == mode
			box.addView(LinearLayout(c).apply {
				orientation = LinearLayout.VERTICAL
				setPadding(Ui.dp(c, 14f), Ui.dp(c, 10f), Ui.dp(c, 14f), Ui.dp(c, 10f))
				background = Ui.ripple(Ui.round(if (on) Ui.ACCENT_SOFT else Color.TRANSPARENT, Ui.dpf(c, 12f), Ui.dp(c, 1f), if (on) Ui.ACCENT else Ui.LINE), Ui.dpf(c, 12f))
				addView(Ui.text(c, name, 15f, if (on) Ui.ACCENT else Ui.INK, Ui.SANS_MEDIUM))
				addView(Ui.text(c, sub, 12.5f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 3f), 0, 0) })
				isClickable = true
				setOnClickListener {
					d.book?.layout = mode
					d.book?.let { Store.put(c, it) }
					pages.setLayout(mode, d.book?.crop == true)
					updateSub()
					dlg?.dismiss()
				}
			}, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { bottomMargin = Ui.dp(c, 8f) })
		}
		box.addView(Sheets.switchRow(c, "Crop margins", d.book?.crop == true) { v ->
			d.book?.crop = v
			d.book?.let { Store.put(c, it) }
			pages.setLayout(d.layout, v)
		})
		box.addView(Sheets.row(c, R.drawable.ic_crop, "Manual crop · odd pages") { dlg?.dismiss(); manualCrop(d, false) })
		box.addView(Sheets.row(c, R.drawable.ic_crop, "Manual crop · even pages") { dlg?.dismiss(); manualCrop(d, true) })
		box.addView(Sheets.row(c, R.drawable.ic_crop, "Reset manual crop") {
			d.book?.let { b -> b.oddManualCrop = ""; b.evenManualCrop = ""; b.evenCrop = false; b.cropPages = ""; b.crop = false; Store.put(c,b); pages.setManualCrop("",""); pages.setLayout(d.layout,false,false,null) }
			dlg?.dismiss()
		})

		// Page colour (this PDF).
		box.addView(Ui.text(c, "Page colour", 13f, Ui.MUTED).apply { setPadding(0, Ui.dp(c, 12f), 0, Ui.dp(c, 8f)) })
		val names = arrayOf("Day", "Sepia", "Night", "Black")
		val paper = intArrayOf(0xFFFFFFFF.toInt(), 0xFFF5E6C7.toInt(), 0xFF2B2A27.toInt(), 0xFF000000.toInt())
		val inkc = intArrayOf(Ui.INK, 0xFF4A3B22.toInt(), 0xFFD8D4CC.toInt(), 0xFFCDCDCD.toInt())
		val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
		val tiles = ArrayList<TextView>()
		for (i in 0..3) {
			val t = Ui.text(c, "Aa\n" + names[i], 13f, inkc[i], Ui.SANS_MEDIUM).apply {
				gravity = Gravity.CENTER; setPadding(0, Ui.dp(c, 10f), 0, Ui.dp(c, 10f)); setLineSpacing(Ui.dpf(c, 3f), 1f); isClickable = true
			}
			tiles.add(t)
			row.addView(t, LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply { setMargins(Ui.dp(c, 4f), 0, Ui.dp(c, 4f), 0) })
		}
		fun mark(sel: Int) { for (i in 0..3) tiles[i].background = Ui.round(paper[i], Ui.dpf(c, 12f), Ui.dp(c, if (i == sel) 2f else 1f), if (i == sel) Ui.ACCENT else Ui.LINE) }
		mark(colourOf(d))
		for (i in 0..3) tiles[i].setOnClickListener {
			d.book?.colour = i
			d.book?.let { Store.put(c, it) }
			pages.setPageColour(i)
			applyColourToBars()
			mark(i)
		}
		box.addView(row)
		dlg = Sheets.bottom(this, "Layout", ScrollView(c).apply { addView(box) })
	}

	private fun cropSet(b: Book): Set<Int>? = if (b.cropPages.isBlank()) null else b.cropPages.split(',').mapNotNull { it.toIntOrNull() }.filter { it >= 0 }.toSet()

	private fun manualCrop(d: Doc, even: Boolean) {
		val b = d.book ?: return
		val e = d.engine ?: return
		val parity = if (even) 1 else 0
		val current = pages.page
		val page = if (current % 2 == parity) current else if (current+1 < e.pageCount) current+1 else current-1
		if (page !in 0 until e.pageCount || page % 2 != parity) { toast("No matching page in this PDF"); return }
		e.post(e.RenderJob(page, 700, null, PdfEngine.P_VISIBLE) { _, bm ->
			if (bm == null) { toast("Could not render crop preview"); return@RenderJob }
			if (cur !== d || isFinishing) { bm.recycle(); return@RenderJob }
			val editor = CropEditor(this,bm,if (even) b.evenManualCrop else b.oddManualCrop)
			val holder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(Ui.text(this@ReaderActivity,"Drag the crop edges or corners. Applies to all ${if (even) "even" else "odd"} pages.",13f,Ui.MUTED)); addView(editor,Ui.lp(Ui.MATCH,(resources.displayMetrics.heightPixels*.52f).toInt())) }
			val dlg = AlertDialog.Builder(this,R.style.MarginDialog).setTitle("Manual crop · page ${page+1}").setView(holder)
				.setPositiveButton("Apply") { _,_ ->
					if (even) b.evenManualCrop = editor.value() else b.oddManualCrop = editor.value()
					b.crop=true; b.evenCrop=false; b.cropPages=""; Store.put(this,b)
					pages.setManualCrop(b.oddManualCrop,b.evenManualCrop)
				}.setNeutralButton("Reset",null).setNegativeButton("Cancel",null).create()
			dlg.setOnDismissListener { bm.recycle() }; dlg.show()
			dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { editor.reset() }
		})
	}

	private fun goToDialog() {
		val e = cur?.engine ?: return
		if (cur?.opened != true) return
		Sheets.askNumber(this, "Go to page", "1 – " + e.pageCount) { p -> pages.goToPage(p - 1) }
	}

	private fun moreSheet() {
		val c = this
		val d = cur
		val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		var dlg: Dialog? = null
		fun run(f: () -> Unit) { dlg?.dismiss(); f() }
		val grid = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		// Everything that is not in the bottom bar, then Settings.
		val bar = Store.mainBar(c)
		val tiles = ArrayList<Triple<Int, String, () -> Unit>>()
		for (id in Store.BAR_ITEMS) if (id !in bar && id !in setOf("contents", "goto", "search")) tiles.add(Triple(Store.itemIcon(id), Store.itemLabel(id)) { run { runItem(id, null) } })
		tiles.add(Triple(R.drawable.ic_settings, "Settings") { run { startActivity(Intent(c, SettingsActivity::class.java)) } })
		var r: LinearLayout? = null
		for ((k, t) in tiles.withIndex()) {
			if (k % 4 == 0) { r = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }; grid.addView(r) }
			r!!.addView(Ui.tile(c, t.first, t.second) { t.third() }.apply { setPadding(0, Ui.dp(c, 10f), 0, Ui.dp(c, 10f)) }, Ui.lp(0, Ui.WRAP, 1f))
		}
		val left = (4 - tiles.size % 4) % 4
		for (k in 0 until left) r?.addView(View(c), Ui.lp(0, 1, 1f))
		box.addView(grid)
		box.addView(Ui.line(c))
		box.addView(Sheets.row(c, R.drawable.ic_star, "Bookmarks") { run { showBookmarks() } })
		box.addView(Sheets.row(c, R.drawable.ic_image_w, "Debug screenshot · whole screen") { run { debugScreenshot() } })
		if (d != null && d.engine != null) {
			if (d.engine?.isPdf == true) box.addView(Sheets.row(c, R.drawable.ic_doc, "Save to this file now") {
				run {
					val e = d.engine
					if (e == null || (d !== noteDoc && !e.dirty && !e.pendingEdits && !d.saving)) toast("Everything is already saved in the file")
					else { d.saveProblemShown = false; saveDoc(d, force = d === noteDoc) { err -> if (err == null) toast("Saved in the file ✓") } }
				}
			})
			box.addView(Sheets.row(c, R.drawable.ic_doc, "Save a copy…") { run { saveCopy() } })
			box.addView(Sheets.row(c, R.drawable.ic_share, "Share this PDF") {
				run {
					val i = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, d.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
					try { startActivity(Intent.createChooser(i, "Share PDF")) } catch (t: Throwable) { toast("No app to share with") }
				}
			})
			box.addView(Sheets.row(c, R.drawable.ic_outline, "Open log") { run { Sheets.textDialog(c, "Open log", d.engine?.logText() ?: "") } })
		}
		box.addView(Ui.line(c))
		val closes = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, Ui.dp(c, 12f), 0, 0) }
		closes.addView(Ui.button(c, "Close PDF", false) { run { cur?.let { closeTab(it) } } }, Ui.lp(0, Ui.WRAP, 1f))
		closes.addView(View(c), LinearLayout.LayoutParams(Ui.dp(c, 8f), 1))
		closes.addView(Ui.button(c, "Close all tabs", false) { run { closeAllTabs() } }, Ui.lp(0, Ui.WRAP, 1f))
		closes.addView(View(c), LinearLayout.LayoutParams(Ui.dp(c, 8f), 1))
		closes.addView(Ui.button(c, "Close Margin", true) { run { closeMargin() } }, Ui.lp(0, Ui.WRAP, 1f))
		box.addView(closes)
		val sv = ScrollView(c).apply { addView(box) }
		dlg = Sheets.bottom(this, "More", sv)
	}

	/** Saves a full-window screenshot for layout debugging. */
	private fun debugScreenshot() {
		main.postDelayed({
			val w = window
			val screen = window.decorView
			val width = screen.width
			val height = screen.height
			if (width <= 0 || height <= 0) { toast("Screen is not ready"); return@postDelayed }
			val bm = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
			if (Build.VERSION.SDK_INT >= 26) {
				try {
					PixelCopy.request(w, bm, { result ->
						if (result == PixelCopy.SUCCESS) Images.saveToGallery(this, bm)
						else {
							val canvas = android.graphics.Canvas(bm)
							screen.draw(canvas)
							Images.saveToGallery(this, bm)
						}
						bm.recycle()
					}, main)
				} catch (_: Throwable) {
					screen.draw(android.graphics.Canvas(bm))
					Images.saveToGallery(this, bm)
					bm.recycle()
				}
			} else {
				screen.draw(android.graphics.Canvas(bm))
				Images.saveToGallery(this, bm)
				bm.recycle()
			}
		}, 250L)
	}

	/* ---------- Capture ---------- */

	private fun capture(preset: RectF? = null) {
		val local = preset?.let { RectF(it).apply { offset(-pages.screenDx, -pages.screenDy) } }
		pages.clearSelection()
		val bm = pages.snapshot() ?: run { toast("Not enough memory"); return }
		val c = this
		val holder = FrameLayout(c).apply { setBackgroundColor(Color.BLACK); isClickable = true }
		val cv = CaptureView(c, bm, local)
		holder.addView(cv, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
		val bar = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = Ui.round(Ui.DARK_BAR, Ui.dpf(c, 24f))
			setPadding(Ui.dp(c, 6f), 0, Ui.dp(c, 6f), 0)
		}
		fun done(): Bitmap { val b = cv.cropped(); lastCapture = b; Clips.add(this, b); root.removeView(holder); overlay = null; return b }
		bar.addView(barTextButton("Copy", R.drawable.ic_copy) { Images.copy(this, done()) })
		bar.addView(barTextButton("Note", R.drawable.ic_note_w) {
			val b = done()
			val pt = pages.centerPoint() ?: return@barTextButton
			edNewPics.clear()
			openEditor(EditTarget.NewNote(pt.first, pt.second, pt.third, colourFor("note")), "")
			edNewPics.add(b)
			fillEditorPics()
		})
		bar.addView(barTextButton("Picture", R.drawable.ic_image_w) {
			val b = done()
			val pt = pages.centerPoint() ?: return@barTextButton
			addPictureAt(pt.first, pt.second - 50f, pt.third - 40f, b)
		})
		if (pages === mainPages) bar.addView(barTextButton("Notebook", R.drawable.ic_tonote_w) {
			val region = pages.captureRegion(cv.bitmapRegion())
			val b = done()
			sendToNotebook("", b, region?.first ?: pages.page, region?.second)
		})
		bar.addView(barTextButton("Share", R.drawable.ic_share_w) { Images.share(this, done()) })
		bar.addView(barTextButton("Save", R.drawable.ic_camera_w) { savePicture(done()) })
		bar.addView(barIcon(R.drawable.ic_close_w) { root.removeView(holder); overlay = null })
		holder.addView(HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(bar) },
			FrameLayout.LayoutParams(Ui.WRAP, Ui.dp(c, 50f), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = Ui.dp(c, 24f) })
		holder.addView(Ui.text(c, "Drag the frame to choose a part", 13f, Color.WHITE).apply {
			background = Ui.round(Ui.DARK_BAR, Ui.dpf(c, 14f)); setPadding(Ui.dp(c, 14f), Ui.dp(c, 6f), Ui.dp(c, 14f), Ui.dp(c, 6f))
		}, FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = Ui.dp(c, 16f) })
		root.addView(holder, Ui.flp(Ui.MATCH, Ui.MATCH, Gravity.NO_GRAVITY))
		overlay = holder
	}

	/* ---------- notebooks (Study notes beside the book) ---------- */

	private lateinit var notePages: PageScrollView
	private lateinit var noteBox: LinearLayout
	private lateinit var noteHead: LinearLayout
	private lateinit var noteTitle: TextView
	private lateinit var noteGrip: View
	private var noteDoc: Doc? = null
	private var noteNb: Store.Notebook? = null
	/** The book's tab while the notebook is the active side. */
	private var mainCur: Doc? = null
	private var notesActive = false
	private var noteFloat = true
	private var defaultNoteFloat = true
	private var noteTyping = true
	private var defaultNoteTyping = true
	private lateinit var noteTypeButton: TextView
	private var notebookClosing = false
	private var floatX = Float.NaN
	private var floatY = Float.NaN
	private lateinit var noteResize: View
	private val NOTE_COLOUR = 0xFF2F6F6A.toInt()

	/** The book shown on the left (also while the notebook is active). */
	private fun bookDoc(): Doc? = if (notesActive) mainCur else cur

	private fun notesOpen() = noteBox.visibility == View.VISIBLE && noteDoc != null

	private fun buildNotebookPane() {
		val c = this
		defaultNoteFloat = Store.notebookFloating(c); noteFloat = defaultNoteFloat
		defaultNoteTyping = Store.directTyping(c); noteTyping = defaultNoteTyping
		noteBox = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			setBackgroundColor(Ui.PANEL)
			visibility = View.GONE
			elevation = Ui.dpf(c, 2f)
			isClickable = true
		}
		// The grip on the notebook's edge: drag it to make the notebook wider or narrower.
		val grip = FrameLayout(c).apply {
			setBackgroundColor(Ui.GROUND)
			addView(View(c).apply { background = Ui.round(0xFFB9B4AA.toInt(), Ui.dpf(c, 2f)) }, FrameLayout.LayoutParams(Ui.dp(c, 4f), Ui.dp(c, 40f), Gravity.CENTER))
			setOnTouchListener { _, ev ->
				if (ev.actionMasked == android.view.MotionEvent.ACTION_MOVE) {
					val loc = IntArray(2); root.getLocationOnScreen(loc)
					val w = root.width - (ev.rawX - loc[0])
					val f = (w / root.width.toFloat()).coerceIn(0.28f, 0.72f)
					Store.setNotebookWidth(c, f)
					placeNotebookPane()
				}
				true
			}
		}
		noteGrip = grip
		val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		noteHead = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			setPadding(Ui.dp(c, 10f), 0, Ui.dp(c, 2f), 0)
			minimumHeight = Ui.dp(c, 44f)
		}
		noteHead.addView(ImageView(c).apply { setImageResource(R.drawable.ic_notebook); imageTintList = ColorStateList.valueOf(NOTE_COLOUR) }, LinearLayout.LayoutParams(Ui.dp(c, 20f), Ui.dp(c, 20f)).apply { rightMargin = Ui.dp(c, 8f) })
		noteTitle = Ui.text(c, "Notebook", 14.5f, Ui.INK, Ui.SANS_MEDIUM).apply {
			setSingleLine(); ellipsize = TextUtils.TruncateAt.END
			setPadding(0, Ui.dp(c, 10f), 0, Ui.dp(c, 10f))
		}
		noteHead.addView(noteTitle, Ui.lp(0, Ui.WRAP, 1f))
		noteTypeButton = Ui.text(c, "Type", 12f, if (noteTyping) NOTE_COLOUR else Ui.MUTED, Ui.SANS_MEDIUM).apply {
			setPadding(Ui.dp(c, 8f), Ui.dp(c, 10f), Ui.dp(c, 8f), Ui.dp(c, 10f))
			setOnClickListener {
				noteTyping = !noteTyping
				updateNotebookTyping()
				if (noteTyping) { focusPane(true); setTool(Tool.NONE); toast("Tap a blank notebook page to type") }
			}
		}
		noteHead.addView(noteTypeButton)
		noteHead.addView(Ui.icon(c, R.drawable.ic_plus, Ui.INK, 40f) { addNotebookPage() })
		noteHead.addView(Ui.icon(c, R.drawable.ic_more, Ui.INK, 40f) { v -> notebookMenu(v) })
		noteHead.addView(Ui.icon(c, R.drawable.ic_close, Ui.INK, 40f) { closeNotebook() })
		// Floating: drag the notebook by its top.
		var dx = 0f; var dy = 0f
		val dragHeader = View.OnTouchListener { _, ev ->
			if (!noteFloat) return@OnTouchListener false
			when (ev.actionMasked) {
				android.view.MotionEvent.ACTION_DOWN -> { dx = noteBox.translationX - ev.rawX; dy = noteBox.translationY - ev.rawY }
				android.view.MotionEvent.ACTION_MOVE -> {
					floatX = (ev.rawX + dx).coerceIn(0f, maxOf(0f, root.width - noteBox.width.toFloat()))
					floatY = (ev.rawY + dy).coerceIn(0f, maxOf(0f, root.height - noteBox.height.toFloat()))
					noteBox.translationX = floatX; noteBox.translationY = floatY
					Store.setFloatPosition(c, floatX / maxOf(1, root.width), floatY / maxOf(1, root.height))
					placeNotebookPane()
				}
			}
			true
		}
		noteHead.setOnTouchListener(dragHeader)
		noteTitle.setOnTouchListener(dragHeader)
		notePages = PageScrollView(c)
		notePages.listener = Router(notePages)
		notePages.onTouchStart = { focusPane(true) }
		notePages.onBlankTap = { page, x, y ->
			if (!notesActive || notebookClosing || !noteTyping || noteDoc?.opened != true) false
			else {
				if (editor.visibility == View.VISIBLE) closeEditor(true)
				val area = notePages.pageArea(page)
				if (area == null || area.width() < 48f || area.height() < 30f) false else {
					val left = x.coerceIn(area.left + 2f, area.right - 44f)
					val top = y.coerceIn(area.top + 2f, area.bottom - 24f)
					val style = Store.lastStyle(this, "typewriter") ?: TextStyle(Art.INK, false, false, 11)
					val obj = Obj(Obj.TYPEWRITER, RectF(left, top, minOf(area.right - 2f, left + 120f), top + 20f), color = Art.INK, style = style)
					openEditor(EditTarget.NewObj(page, obj), ""); true
				}
			}
		}
		notePages.onFrame = { if (inline != null && pages === notePages) layoutInline() }
		notePages.onBackChip = { _, an -> an.link?.let { openLink(it) } ?: toast("This piece has no link") }
		col.addView(noteHead, Ui.lp(Ui.MATCH, Ui.WRAP))
		col.addView(Ui.line(c))
		col.addView(notePages, Ui.lp(Ui.MATCH, 0, 1f))
		noteResize = Ui.text(c, "Resize  ↘", 12f, Ui.MUTED).apply { gravity = Gravity.END; setPadding(0, 8, 12, 8) }
		var sx = 0f; var sy = 0f; var sw = 0; var sh = 0
		noteResize.setOnTouchListener { _, ev ->
			when (ev.actionMasked) {
				android.view.MotionEvent.ACTION_DOWN -> { sx = ev.rawX; sy = ev.rawY; sw = noteBox.width; sh = noteBox.height }
				android.view.MotionEvent.ACTION_MOVE -> {
					val w = (sw + ev.rawX - sx).coerceIn(minOf(Ui.dpf(c, 240f), root.width.toFloat()), root.width.toFloat())
					val h = (sh + ev.rawY - sy).coerceIn(minOf(Ui.dpf(c, 200f), root.height.toFloat()), root.height.toFloat())
					Store.setFloatSize(c, w / maxOf(1, root.width), h / maxOf(1, root.height))
					placeNotebookPane()
				}
			}; true
		}
		col.addView(noteResize)
		noteBox.addView(grip, Ui.lp(Ui.dp(c, 14f), Ui.MATCH))
		noteBox.addView(col, Ui.lp(0, Ui.MATCH, 1f))
		root.addView(noteBox, FrameLayout.LayoutParams(Ui.dp(c, 320f), Ui.MATCH, Gravity.END))
	}

	/** Puts the notebook beside the book (docked) or over it (floating), between the top and bottom bars. */
	private fun placeNotebookPane() {
		if (!::noteBox.isInitialized || root.width <= 0 || root.height <= 0) return
		val open = noteBox.visibility == View.VISIBLE
		val top = if (barsShown) topWrap.height else 0
		val bottom = if (barsShown) bottomBar.height else 0
		val lp = noteBox.layoutParams as FrameLayout.LayoutParams
		val mlp = mainPages.layoutParams as FrameLayout.LayoutParams
		var right = if (panel.visibility == View.VISIBLE && isWide()) panel.layoutParams.width else 0
		if (open && !noteFloat) {
			if (panel.visibility == View.VISIBLE) { panel.visibility = View.GONE; hideKeyboard(); right = 0 }
			val w = (root.width * Store.notebookWidth(this)).toInt()
			if (lp.width != w || lp.topMargin != top || lp.bottomMargin != bottom || lp.gravity != Gravity.END || lp.height != Ui.MATCH) {
				lp.width = w; lp.height = Ui.MATCH; lp.gravity = Gravity.END; lp.topMargin = top; lp.bottomMargin = bottom
				noteBox.layoutParams = lp
			}
			noteBox.translationX = 0f; noteBox.translationY = 0f
			right = maxOf(right, w)
			noteGrip.visibility = View.VISIBLE
			noteResize.visibility = View.GONE
		} else if (open) {
			val w = minOf(root.width, maxOf(Ui.dp(this, 260f), (root.width * Store.floatWidth(this)).toInt())); val h = minOf(root.height, maxOf(Ui.dp(this, 200f), (root.height * Store.floatHeight(this)).toInt()))
			if (lp.width != w || lp.height != h || lp.gravity != (Gravity.TOP or Gravity.START) || lp.topMargin != 0) {
				lp.width = w; lp.height = h; lp.gravity = Gravity.TOP or Gravity.START; lp.topMargin = 0; lp.bottomMargin = 0
				noteBox.layoutParams = lp
			}
			if (floatX.isNaN()) { floatX = Store.floatX(this).let { if (it.isNaN()) root.width - w - Ui.dpf(this, 16f) else it * root.width }; floatY = Store.floatY(this).let { if (it.isNaN()) top + Ui.dpf(this, 12f) else it * root.height } }
			floatX = floatX.coerceIn(0f, maxOf(0f, root.width - w.toFloat())); floatY = floatY.coerceIn(0f, maxOf(0f, root.height - h.toFloat()))
			noteBox.translationX = floatX; noteBox.translationY = floatY
			noteGrip.visibility = View.GONE
			noteResize.visibility = View.VISIBLE
		}
		if (barsShown && slider.vertical && (panel.visibility != View.VISIBLE || isWide())) right += Ui.dp(this, 44f)
		if (mlp.rightMargin != right) { mlp.rightMargin = right; mainPages.layoutParams = mlp }
		if (slider.vertical) sliderMargins()
		// Where the notebook's pages are on the reader screen (their own lift for the keyboard not counted).
		if (open) {
			val a = IntArray(2); val b = IntArray(2)
			root.getLocationInWindow(a); notePages.getLocationInWindow(b)
			notePages.screenDx = (b[0] - a[0]).toFloat() - notePages.translationX
			notePages.screenDy = (b[1] - a[1]).toFloat() - notePages.translationY
		}
	}

	/** Makes the book (false) or the notebook (true) the side the tools and bars work on. */
	private fun focusPane(notes: Boolean) {
		if (notesActive == notes) return
		closePopup(); previewKey = null
		if (notes && (notebookClosing || !notesOpen() || noteDoc?.opened != true)) return
		if (editor.visibility == View.VISIBLE) closeEditor(true)
		emptyPress = null
		pages.clearSelection()
		hideSelBar()
		val t = tool
		pages.setTool(Tool.NONE, 0, 1f)
		if (notes) { mainCur = cur; cur = noteDoc; pages = notePages }
		else { cur = mainCur ?: cur; mainCur = null; pages = mainPages }
		notesActive = notes
		if (t != Tool.NONE) setTool(t, keep = true)
		markNotebookFocus()
		val d = cur ?: return
		val e = d.engine ?: return
		titleView.text = d.title
		slider.count = e.pageCount
		slider.page = pages.page
		slider.setMarks(sliderMarks(d))
		slider.setHits(sliderHits(d))
		updateSub()
		renderTabs()
		if (panel.visibility == View.VISIBLE) showPanelTab(panelTab)
	}

	private fun updateNotebookTyping() {
		noteTypeButton.setTextColor(if (noteTyping) NOTE_COLOUR else Ui.MUTED)
		noteTypeButton.isSelected = noteTyping
		noteTypeButton.contentDescription = if (noteTyping) "Direct typing on" else "Direct typing off"
	}

	private fun markNotebookFocus() {
		noteHead.setBackgroundColor(if (notesActive) Ui.ACCENT_SOFT else Color.TRANSPARENT)
		noteTitle.setTextColor(if (notesActive) Ui.ACCENT else Ui.INK)
	}

	private fun hideNotebook() {
		if (notesActive) focusPane(false)
		noteBox.animate().cancel()
		noteBox.visibility = View.GONE
		notePages.trim()
		placeNotebookPane()
		noteDoc?.let { d ->
			val e = d.engine
			if (e != null && d.opened) saveDoc(d, force = true) { err -> if (err != null) toast("Notebook not saved: $err") }
		}
	}
	private fun toggleNotebook() { if (notesOpen()) hideNotebook() else openNotebook(null) }

	/** Opens the notebook of the book on screen (asks which one the first time). */
	private fun openNotebook(then: (() -> Unit)?) {
		val d = bookDoc() ?: run { toast("Open a PDF first"); return }
		val b = d.book ?: return
		val id = Store.notebookFor(this, b.key) ?: Store.notebookFor(this, b.name)
		val nb = id?.let { x -> Store.notebooks(this).firstOrNull { it.id == x } }
		if (nb != null) {
			val existing = try { Notebooks.file(this, nb.id) } catch (t: Throwable) { toast("Could not locate this notebook: ${t.message}"); return }
			if (!existing.isFile || existing.length() <= 0L) { toast("This notebook file is missing or empty. Margin did not create a replacement."); if (!Notebooks.hasPublicFolder(this)) promptNotebookStorage(); return }
			showNotebook(nb, then)
			if (!Notebooks.hasPublicFolder(this)) root.post { promptNotebookStorage() }
		} else chooseNotebook(b, then)
	}

	/** Which notebook this book's notes go to. Existing notebooks are listed individually with rename actions. */
	private fun chooseNotebook(b: Book, then: (() -> Unit)?) {
		val c = this
		val bookName = Files.prettyName(b.name)
		val subject = Shelf.subjectOf(b, Store.subjects(c)).let { if (it == Shelf.OTHER) "" else it }
		val stored = Store.notebooks(c)
		val mapped = Store.notebookFor(c, b.key) ?: Store.notebookFor(c, b.name)
		// Older versions only remembered the last selected notebook. Attach that record to this book
		// so new notebooks can be numbered together without changing their stable IDs.
		stored.filter { !it.subject && it.bookKey.isBlank() && it.name.equals(bookName, ignoreCase = true) }.forEach { it.bookKey = b.key; Store.putNotebook(c, it) }
		stored.firstOrNull { it.id == mapped && it.bookKey.isBlank() }?.let { it.bookKey = b.key; Store.putNotebook(c, it) }
		val all = Store.notebooks(c).filter { nb ->
			try { val f = Notebooks.file(c, nb.id); f.isFile && f.length() > 0L } catch (_: Throwable) { false }
		}.filter { it.bookKey == b.key || it.subject || it.bookKey.isBlank() }
		val bookNbs = all.filter { !it.subject && (it.bookKey == b.key || it.id == mapped) }
		val ordered = if (Store.subjectNotebooks(c)) listOf("New notebook for a subject…", "New notebook for this book") else listOf("New notebook for this book", "New notebook for a subject…")
		fun use(nb: Store.Notebook) { if (!nb.subject) nb.bookKey = b.key; Store.putNotebook(c, nb); Store.setNotebookFor(c, b.key, nb.id); showNotebook(nb, then) }
		fun make(name: String, subj: Boolean, folderName: String = if (subj) name else "") {
			val nb = Store.Notebook(Notebooks.newId(), name.ifBlank { "Notebook" }, subj, folder = folderName, bookKey = if (subj) "" else b.key)
			Store.putNotebook(c, nb)
			try { Notebooks.create(c, nb.id, Store.paper(c)) } catch (t: Throwable) { Store.setNotebooks(c, Store.notebooks(c).filter { it.id != nb.id }); toast("Could not make the notebook: " + (t.message ?: t)); return }
			use(Store.notebooks(c).firstOrNull { it.id == nb.id } ?: nb)
			if (!Notebooks.hasPublicFolder(c)) promptNotebookStorage()
		}
		val body = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 18f), Ui.dp(c, 8f), Ui.dp(c, 18f), Ui.dp(c, 8f)) }
		var chooser: AlertDialog? = null
		fun action(label: String, click: () -> Unit) {
			body.addView(Ui.text(c, label, 14.5f, Ui.ACCENT, Ui.SANS_MEDIUM).apply {
				gravity = Gravity.CENTER_VERTICAL; minHeight = Ui.dp(c, 46f); setPadding(Ui.dp(c, 10f), 0, Ui.dp(c, 10f), 0)
				background = Ui.ripple(null, Ui.dpf(c, 8f)); isClickable = true; setOnClickListener { chooser?.dismiss(); click() }
			}, Ui.lp(Ui.MATCH, Ui.WRAP))
		}
		ordered.forEach { label -> action("＋  $label") {
			if (label.contains("subject")) askText("Subject notebook", "Name, e.g. Surgery", subject) { make(it, true) }
			else make(bookName, false)
		} }
		action("＋  New book notebook in a subject folder…") { askText("Subject folder", "Name, e.g. ENT", subject) { make(bookName, false, it) } }
		if (all.isNotEmpty()) body.addView(Ui.text(c, "EXISTING NOTEBOOKS", 10f, Ui.MUTED, Ui.SANS_MEDIUM).apply { setPadding(Ui.dp(c, 10f), Ui.dp(c, 12f), 0, Ui.dp(c, 5f)) })
		val sameBookCount = bookNbs.size
		all.forEach { nb ->
			val index = bookNbs.indexOfFirst { it.id == nb.id }
			val label = when {
				nb.subject -> "Subject · ${nb.name}"
				nb.bookKey == b.key && sameBookCount > 1 -> "notebook${index + 1}"
				nb.bookKey == b.key -> "notebook1"
				else -> nb.name
			}
			val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
			row.addView(Ui.text(c, label, 14.5f, Ui.INK).apply {
				gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(c, 10f), 0, 0, 0); minHeight = Ui.dp(c, 46f)
				background = Ui.ripple(null, Ui.dpf(c, 8f)); isClickable = true; setOnClickListener { chooser?.dismiss(); use(nb) }
			}, LinearLayout.LayoutParams(0, Ui.dp(c, 46f), 1f))
			row.addView(Ui.icon(c, R.drawable.ic_edit_w, Ui.MUTED, 36f) { chooser?.dismiss(); askText("Rename notebook", "Name", nb.name) { renameNotebook(nb, it) } }, Ui.lp(Ui.dp(c, 36f), Ui.dp(c, 36f)))
			body.addView(row, Ui.lp(Ui.MATCH, Ui.WRAP))
		}
		val scroll = ScrollView(c).apply { isFillViewport = true; addView(body) }
		chooser = AlertDialog.Builder(c, R.style.MarginDialog).setTitle("Notebook for “${bookName.take(40)}”")
			.setView(scroll).setNegativeButton("Cancel", null).create()
		chooser?.show()
	}

	/** Ask once where the shared, user-visible notebook copies should live. */
	private fun promptNotebookStorage() {
		val prefs = getSharedPreferences("notebook_public", MODE_PRIVATE)
		if (Notebooks.hasPublicFolder(this) || prefs.getBoolean("asked", false)) return
		prefs.edit().putBoolean("asked", true).apply()
		AlertDialog.Builder(this, R.style.MarginDialog)
			.setTitle("Choose notebook storage")
			.setMessage("Choose the SD card or internal shared-storage root. Margin will create a folder named ‘Margin Notebooks’ there. Your notebook is already safely stored inside Margin until you choose.")
			.setPositiveButton("Choose folder") { _, _ ->
				try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION), REQ_NB_FOLDER) }
				catch (_: Throwable) { toast("Folder picker unavailable") }
			}
			.setNegativeButton("Later", null)
			.show()
	}

	private fun askText(title: String, hint: String, value: String, ok: (String) -> Unit) {
		val c = this
		val e = EditText(c).apply { this.hint = hint; setText(value); setSingleLine(); setSelection(text.length) }
		val pad = LinearLayout(c).apply { setPadding(Ui.dp(c, 20f), Ui.dp(c, 8f), Ui.dp(c, 20f), 0); addView(e, Ui.lp(Ui.MATCH, Ui.WRAP)) }
		AlertDialog.Builder(c, R.style.MarginDialog).setTitle(title).setView(pad)
			.setPositiveButton("OK") { _, _ -> val s = e.text.toString().trim(); if (s.isNotEmpty()) ok(s) }
			.setNegativeButton("Cancel", null).show()
	}

	/** Shows notebook [nb] (opens its file if another notebook, or none, was open). */
	private fun showNotebook(nb: Store.Notebook, then: (() -> Unit)? = null, page: Int = -1) {
		if (notebookClosing) { toast("Notebook is saving; try again shortly"); return }
		val have = noteDoc
		if (have != null && noteNb?.id == nb.id && have.engine != null) {
			showNotebookPane()
			if (page >= 0) notePages.goToPage(page)
			if (have.opened) then?.invoke()
			return
		}
		shutNotebook {
			val f = Notebooks.file(this, nb.id)
			if (!f.isFile || f.length() <= 0L) { toast("Notebook file is missing or empty; it was not replaced"); return@shutNotebook }
			val u = Uri.fromFile(f)
			val d = Doc(u)
			d.notebookId = nb.id
			if (page >= 0) nb.page = page
			d.book = Book(f.name + "|" + f.length(), u.toString(), f.name, f.length(), page = nb.page)
			noteDoc = d
			noteNb = nb
			noteTitle.text = nb.name
			val e = PdfEngine(applicationContext)
			d.engine = e
			showNotebookPane()
			e.open(u) { r ->
				if (d.engine !== e) return@open
				if (!r.ok) { toast("Could not open the notebook: " + (r.error ?: "")); closeNotebook(); return@open }
				d.opened = true
				val b = d.book ?: return@open
				b.pages = r.pages
				if (b.page >= r.pages) b.page = r.pages - 1
				notePages.setPageColour(Color.WHITE)
				notePages.show(e, maxOf(0, b.page), 0f, null, Store.SCROLL, false)
				notePages.calloutMode = 0
				notePages.marginHighlight = false
				then?.invoke()
			}
		}
	}

	private fun showNotebookPane() {
		closePopup()
		if (!noteFloat && panel.visibility == View.VISIBLE) closePanel()
		notePages.resumePreviews()
		if (noteBox.visibility != View.VISIBLE) {
			noteBox.visibility = View.VISIBLE
			noteBox.alpha = 0f
			noteBox.translationX = if (noteFloat) noteBox.translationX else 0f
			noteBox.animate().alpha(1f).setDuration(140).start()
		}
		markNotebookFocus()
		root.post { placeNotebookPane() }
		showBars(true)
	}

	/** Saves and closes the open notebook file (the pane stays), then runs [then]. */
	private fun shutNotebook(then: () -> Unit) {
		if (notebookClosing) return
		if (notebookExportPreparing) { toast("Preparing notebook export; try again shortly"); return }
		val d = noteDoc
		if (d == null) { then(); return }
		if (notesActive) focusPane(false)
		val nb = noteNb
		if (nb != null && d.opened) { nb.page = notePages.page; Store.putNotebook(this, nb) }
		val e = d.engine
		main.removeCallbacks(d.autosave)
		fun finishClose() {
			notePages.clearAll()
			noteDoc = null; noteNb = null
			d.engine = null
			fun closed() { notebookClosing = false; notePages.readOnly = false; if (!destroying) then() }
			if (e == null) closed() else e.close { closed() }
		}
		notebookClosing = true
		if (e == null || !d.opened) { finishClose(); return }
		notePages.readOnly = true
		// A normal-priority save runs after already queued text edits, even before dirty reaches UI.
		saveDoc(d, force = true, compact = true) { err ->
			if (err != null) {
				notebookClosing = false; notePages.readOnly = false
				e.log("notebook save failed: $err"); toast("Notebook not closed: $err"); showNotebookPane()
			} else finishClose()
		}
	}

	private fun closeNotebook() {
		if (notebookExportPreparing) { toast("Preparing notebook export; try again shortly"); return }
		if (notesActive) focusPane(false)
		hideSelBar()
		shutNotebook { }
		noteBox.visibility = View.GONE
		placeNotebookPane()
	}

	/* ----- the notebook's menu ----- */

	private fun syncNotebookPublic(id: String, snapshot: java.io.File) {
		Notebooks.enqueueSync(applicationContext,id,snapshot) { error ->
			main.post { if (!destroying && !isFinishing && error != null) toast("Notebook saved locally; folder sync failed: $error") }
		}
	}

	private fun notebookMenu(anchor: View) {
		val nb = noteNb ?: return
		val m = PopupMenu(this, anchor)
		m.menu.add(0, 2, 1, "Delete this page")
		m.menu.add(0, 3, 2, "Export PDF copy…")
		m.menu.add(0, 6, 5, "Share PDF")
		m.menu.add(0, 8, 7, if (noteFloat) "Dock beside the book" else "Float over the book")
		m.menu.add(0, 9, 8, "Rename…")
		m.menu.add(0, 10, 9, "Use another notebook for this book…")
		m.menu.add(0, 11, 10, "Choose SD card / shared storage folder…")
		m.setOnMenuItemClickListener { item ->
			when (item.itemId) {
				2 -> deleteNotebookPage()
				3 -> notebookReady { snapshot ->
					pendingNotebookExport?.delete(); pendingNotebookExport = snapshot
					createFile(REQ_NB_PDF, "application/pdf", "notebook-copy (" + nb.name + ").pdf")
				}
				6 -> notebookReady { snapshot -> sharePdf(nb,snapshot) }
				8 -> { noteFloat = !noteFloat; placeNotebookPane() }
				9 -> askText("Rename notebook", "Name", nb.name) { s -> renameNotebook(nb, s) }
				10 -> bookDoc()?.book?.let { b -> chooseNotebook(b, null) }
				11 -> try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION), REQ_NB_FOLDER) } catch (_: Throwable) { toast("Folder picker unavailable") }
			}
			true
		}
		m.show()
	}

	/** Save and close MuPDF before changing the actual PDF filename; then reopen the same ID. */
	private fun renameNotebook(nb: Store.Notebook, newName: String) {
		shutNotebook {
			Thread {
				var err: String? = null
				try { Notebooks.rename(applicationContext, nb.id, newName); Notebooks.queueClosedSnapshot(applicationContext,nb.id) }
				catch (t: Throwable) { err = t.message ?: t.toString() }
				main.post {
					if (err != null) toast("Could not rename notebook: $err")
					else toast("Notebook renamed")
					noteTitle.text = nb.name
					if (notesActive) titleView.text = nb.name
					showNotebook(nb)
				}
			}.start()
		}
	}

	/** Saves the notebook file, then runs [then]. */
	private fun notebookReady(then: (java.io.File) -> Unit) {
		val d = noteDoc ?: return
		val e = d.engine ?: return
		if (notebookExportPreparing || notebookClosing) { toast("Notebook is busy"); return }
		notebookExportPreparing = true
		if (notesActive && editor.visibility == View.VISIBLE) closeEditor(true)
		saveDoc(d, force = true) { err ->
			if (err != null) { notebookExportPreparing = false; toast("Could not save the notebook: $err") }
			else e.snapshotSaved { snapshot,error ->
				notebookExportPreparing = false
				if (snapshot == null) toast("Could not create PDF snapshot: $error")
				else if (destroying) snapshot.delete()
				else then(snapshot)
			}
		}
	}

	private fun createFile(req: Int, type: String, name: String) {
		val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(type).putExtra(Intent.EXTRA_TITLE, name)
		try { startActivityForResult(i, req) } catch (_: Throwable) {
			if (req == REQ_NB_PDF) { pendingNotebookExport?.delete(); pendingNotebookExport = null }
			toast("No file picker on this device")
		}
	}

	private fun notebookText(nb: Store.Notebook, done: (String) -> Unit) {
		Thread {
			val t = try { Notebooks.text(applicationContext, nb.id, nb.name) } catch (e: Throwable) { null }
			main.post { if (t == null) toast("Could not read the notebook") else done(t) }
		}.start()
	}

	private fun sharePdf(nb: Store.Notebook, snapshot: java.io.File) {
		try {
			val dir = ShareProvider.dir(this)
			dir.listFiles()?.filter { it.name.startsWith("notebook-share-") && System.currentTimeMillis()-it.lastModified() > 7L*24*60*60*1000 }?.forEach { it.delete() }
			val f = java.io.File.createTempFile("notebook-share-", ".pdf", dir)
			snapshot.copyTo(f,true); Notebooks.verifyPdf(f)
			val u = ShareProvider.uriFor(this, f)
			val i = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
			i.clipData = ClipData.newRawUri("", u)
			startActivity(Intent.createChooser(i, "Share " + nb.name))
		} catch (t: Throwable) { toast("Could not share: " + (t.message ?: t)) }
		finally { snapshot.delete() }
	}

	/** What the file pickers for saving the notebook returned. */
	private fun notebookSaved(req: Int, u: Uri) {
		if (req == REQ_NB_PDF) {
			val snapshot = pendingNotebookExport ?: run { toast("Export snapshot unavailable; export again"); return }
			pendingNotebookExport = null
			val app = applicationContext
			toast("Exporting PDF…")
			Thread {
				val err = try { Notebooks.writeVerified(app,snapshot,u); null }
				catch (t: Throwable) { t.message ?: t.toString() }
				finally { snapshot.delete() }
				main.post { if (!destroying) toast(if (err == null) "PDF exported ✓" else "Could not export: $err") }
			}.start()
			return
		}
		val nb = noteNb ?: return
		val app = applicationContext
		toast("Saving…")
		Thread {
			var err: String? = null
			try {
				when (req) {
					REQ_NB_TEXT -> contentResolver.openOutputStream(u, "wt")?.use { it.write(Notebooks.text(app, nb.id, nb.name).toByteArray()) } ?: throw java.io.IOException("can't write there")
					REQ_NB_PNG -> {
						val dir = android.provider.DocumentsContract.buildDocumentUriUsingTree(u, android.provider.DocumentsContract.getTreeDocumentId(u))
						val base = nb.name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
						Notebooks.renderPages(app, nb.id, 1240) { i, bm ->
							val f = android.provider.DocumentsContract.createDocument(contentResolver, dir, "image/png", base + "-p" + (i + 1) + ".png") ?: throw java.io.IOException("can't write there")
							contentResolver.openOutputStream(f)?.use { bm.compress(Bitmap.CompressFormat.PNG, 100, it) }
						}
					}
				}
			} catch (t: Throwable) { err = t.message ?: t.toString() }
			main.post { toast(if (err == null) "Saved ✓" else "Could not save: $err") }
		}.start()
	}

	/* ----- pages ----- */

	private fun addNotebookPage() = changeNotebookPages(after = notePages.page)

	private fun deleteNotebookPage() {
		val d = noteDoc ?: return
		if ((d.engine?.pageCount ?: 0) <= 1) { toast("A notebook keeps at least one page"); return }
		val p = notePages.page
		AlertDialog.Builder(this, R.style.MarginDialog).setTitle("Delete page " + (p + 1) + "?")
			.setMessage("Everything on this page goes too.")
			.setPositiveButton("Delete") { _, _ -> changeNotebookPages(delete = p) }
			.setNegativeButton("Cancel", null).show()
	}

	/** Adds or deletes a page: the notebook is saved, changed and opened again. */
	private fun changeNotebookPages(after: Int = -1, delete: Int = -1, then: (() -> Unit)? = null) {
		val nb = noteNb ?: return
		val go = if (delete >= 0) maxOf(0, delete - 1) else after + 1
		shutNotebook {
			Thread {
				val err = try { Notebooks.changePages(applicationContext, nb.id, Store.paper(this), after, delete); Notebooks.queueClosedSnapshot(applicationContext,nb.id); null } catch (t: Throwable) { t.message ?: t.toString() }
				main.post {
					if (err != null) toast("Could not change the pages: $err")
					showNotebook(nb, then, go)
				}
			}.start()
		}
	}

	/* ----- taking things into the notebook ----- */

	/** A place in the notebook for a new piece [h] points tall: under what is on the page on screen. */
	private fun nextPlace(h: Float, done: (Triple<Int, Float, Float>) -> Unit) {
		val e = noteDoc?.engine ?: return
		val p = notePages.page.coerceIn(0, e.pageCount - 1)
		e.annots(p) { list ->
			if (noteDoc?.engine !== e) return@annots
			val bottom = list.filter { !it.hidden && it.type != PDFAnnotation.TYPE_POPUP }.maxOfOrNull { it.rect.bottom } ?: 0f
			val y = maxOf(56f, bottom + 12f)
			// No room: on a new page.
			done(if (y + h > Notebooks.H - 40f && bottom > 0f) Triple(-1, 48f, 56f) else Triple(p, 48f, y))
		}
	}

	/**
	 * Puts a piece from the book into the notebook: [text] (an excerpt) or [pic] (a picture), with a
	 * link back to page [page] (place [rect]) of the book. [at]: where it was dropped (screen), or null.
	 */
	private fun sendToNotebook(text: String, pic: Bitmap?, page: Int, rect: RectF?, at: Pair<Float, Float>? = null) {
		val src = bookDoc() ?: return
		val b = src.book ?: return
		if (!notesOpen() || noteDoc?.opened != true) { openNotebook { sendToNotebook(text, pic, page, rect, null) }; return }
		val d = noteDoc ?: return
		val e = d.engine ?: return
		val nb = noteNb ?: return
		val link = NoteLink('p', key = b.key, name = b.name, page = page, y = rect?.top ?: 0f, label = placeLabel(src, page), uri = b.uri)
		val label = "↩ " + (if (pic != null) "Image · " else "Text · ") + Files.prettyName(b.name).take(22) + " · p." + (page + 1)
		val ex = PdfEngine.Extras(link, true, null, emptyList(), emptyList(), null)
		val w = 470f
		val est = if (pic != null) minOf(300f, w) * pic.height / maxOf(1, pic.width) + 8f else 18f + text.length / 70f * 14f
		val dropped = at?.let { notePages.pointAtScreen(it.first, it.second) }?.let { (p, x, y) -> Triple(p, x.coerceIn(20f, Notebooks.W - 120f), y.coerceIn(20f, Notebooks.H - 40f)) }
		if (dropped == null) {
			nextPlace(est) { pl ->
				if (pl.first < 0) changeNotebookPages(after = e.pageCount - 1) { sendToNotebook(text, pic, page, rect, null) }
				else putInNotebook(d, e, nb, b, text, pic, page, rect, pl, label, ex, w)
			}
			return
		}
		putInNotebook(d, e, nb, b, text, pic, page, rect, dropped, label, ex, w)
	}

	private fun putInNotebook(d: Doc, e: PdfEngine, nb: Store.Notebook, b: Book, text: String, pic: Bitmap?, page: Int, rect: RectF?,
		place: Triple<Int, Float, Float>, label: String, ex: PdfEngine.Extras, w: Float) {
		val (np, x, y) = place
		fun done(list: List<PdfEngine.Annot>?, id: Int) {
			edited(d, np, list, "Added to the notebook", { nid -> if (nid != 0) notePages.goToPage(np, ((y - 40f) / Notebooks.H).coerceIn(0f, 0.9f)) }, id)
			if (list != null && rect != null) {
				Store.addMark(this, b.name, Store.Mark(page, rect, nb.id, np, y))
				loadMarks()
			}
		}
		if (pic != null) {
			val long = if (pic.width >= pic.height) minOf(300f, Notebooks.W - x - 30f) else minOf(260f, Notebooks.H - y - 40f)
			e.addPicture(np, x, y, Art.jpeg(pic), pic.width, pic.height, long, label, ex) { list, id -> done(list, id) }
		} else {
			val o = Obj(Obj.TEXTBOX, RectF(x, y, minOf(Notebooks.W - 30f, x + w), y + 20f), color = NOTE_COLOUR, design = Art.EXCERPT, label = label)
			o.style = TextStyle(Art.INK, false, false, 11)
			o.text = text.trim()
			e.addObj(np, o, emptyList(), ex) { list, id -> done(list, id) }
		}
	}

	/** The corner marks on the book's pages: places taken into a notebook. */
	private fun loadMarks() {
		val b = bookDoc()?.book
		if (b == null) { mainPages.marks = emptyList(); return }
		val ms = Store.marks(this, b.name)
		mainPages.marks = ms.map { Pair(it.page, it.rect) }
		mainPages.onMarkTap = { i ->
			val m = Store.marks(this, b.name).getOrNull(i)
			val nb = m?.let { x -> Store.notebooks(this).firstOrNull { it.id == x.nb } }
			if (m != null && nb != null && Notebooks.file(this, nb.id).exists()) {
				showNotebook(nb, { notePages.goToPage(m.nbPage, ((m.nbY - 40f) / Notebooks.H).coerceIn(0f, 0.9f)) }, m.nbPage)
			} else toast("That notebook is gone")
		}
	}

	/* ----- dragging a piece to the notebook ----- */

	private var dragCard: View? = null

	/**
	 * A bar button that can be tapped (the piece goes under what is in the notebook) or dragged
	 * onto the notebook (it goes where the finger lets go). [preview] makes the card shown while dragging.
	 */
	private fun dragButton(res: Int, preview: () -> View?, drop: (Pair<Float, Float>?) -> Unit): View {
		val v = ImageView(this).apply {
			setImageResource(res)
			scaleType = ImageView.ScaleType.CENTER
			background = Ui.ripple(null, Ui.dpf(context, 20f))
			layoutParams = LinearLayout.LayoutParams(Ui.dp(context, 42f), Ui.dp(context, 42f))
		}
		var x0 = 0f; var y0 = 0f; var dragging = false
		val slop = Ui.dpf(this, 10f)
		v.setOnTouchListener { _, ev ->
			val loc = IntArray(2); root.getLocationOnScreen(loc)
			val x = ev.rawX - loc[0]; val y = ev.rawY - loc[1]
			when (ev.actionMasked) {
				android.view.MotionEvent.ACTION_DOWN -> { x0 = x; y0 = y; dragging = false; v.isPressed = true; v.parent?.requestDisallowInterceptTouchEvent(true) }
				android.view.MotionEvent.ACTION_MOVE -> {
					if (!dragging && Math.hypot((x - x0).toDouble(), (y - y0).toDouble()) > slop) {
						val card = preview()
						if (card != null) {
							dragging = true
							dragCard = card
							card.alpha = 0.95f
							root.addView(card, FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP))
							selScroll.visibility = View.INVISIBLE
						}
					}
					if (dragging) {
						val card = dragCard ?: return@setOnTouchListener true
						card.translationX = x - Ui.dpf(this, 24f); card.translationY = y - Ui.dpf(this, 20f)
						dropHint(overNotebook(x, y))
					}
				}
				android.view.MotionEvent.ACTION_UP -> {
					v.parent?.requestDisallowInterceptTouchEvent(false)
					v.isPressed = false
					if (dragging) {
						dragCard?.let { root.removeView(it) }; dragCard = null
						dropHint(false)
						if (notesOpen() && overNotebook(x, y)) drop(Pair(x, y))
						else { selScroll.visibility = View.VISIBLE; toast(if (notesOpen()) "Let go over the notebook" else "Tap to send it to the notebook") }
					} else drop(null)
				}
				android.view.MotionEvent.ACTION_CANCEL -> { v.parent?.requestDisallowInterceptTouchEvent(false); v.isPressed = false; dragCard?.let { root.removeView(it) }; dragCard = null; dropHint(false); selScroll.visibility = View.VISIBLE }
			}
			true
		}
		return v
	}

	private fun overNotebook(x: Float, y: Float): Boolean {
		if (!notesOpen()) return false
		val r = RectF(notePages.screenDx, notePages.screenDy, notePages.screenDx + notePages.width, notePages.screenDy + notePages.height)
		return r.contains(x, y)
	}

	private fun dropHint(on: Boolean) {
		if (!::noteBox.isInitialized) return
		if (android.os.Build.VERSION.SDK_INT >= 23) noteBox.foreground = if (on) Ui.round(Color.TRANSPARENT, 0f, Ui.dp(this, 3f), Ui.ACCENT) else null
	}

	/** The card that follows the finger: the first words (or a small picture) with a bar down its side. */
	private fun pieceCard(text: String, pic: Bitmap?): View {
		val c = this
		val card = LinearLayout(c).apply {
			orientation = LinearLayout.HORIZONTAL
			background = Ui.round(Color.WHITE, Ui.dpf(c, 12f), Ui.dp(c, 1f), Ui.LINE)
			elevation = Ui.dpf(c, 8f)
			setPadding(Ui.dp(c, 5f), Ui.dp(c, 6f), Ui.dp(c, 10f), Ui.dp(c, 6f))
		}
		card.addView(View(c).apply { background = Ui.round(NOTE_COLOUR, Ui.dpf(c, 3f)) }, LinearLayout.LayoutParams(Ui.dp(c, 3f), Ui.MATCH).apply { rightMargin = Ui.dp(c, 8f) })
		val details = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
		details.addView(Ui.text(c, if (pic != null) "IMAGE EXCERPT" else "TEXT EXCERPT", 10f, NOTE_COLOUR, Ui.SANS_MEDIUM))
		if (pic != null) {
			val scale = Ui.dpf(c, 120f) / maxOf(pic.width, pic.height)
			details.addView(ImageView(c).apply { setImageBitmap(pic) }, LinearLayout.LayoutParams(maxOf(1, (pic.width * scale).toInt()), maxOf(1, (pic.height * scale).toInt())))
		} else details.addView(Ui.text(c, text.trim().take(140), 13f).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END; maxWidth = Ui.dp(c, 225f); setPadding(0, Ui.dp(c, 4f), 0, Ui.dp(c, 4f)) })
		val page = pages.selection?.page ?: pages.selectedAnnot?.first ?: pages.page
		val name = bookDoc()?.book?.name?.let { Files.prettyName(it) } ?: "PDF"
		details.addView(Ui.text(c, "↩ " + name.take(24) + " · p." + (page + 1), 11f, Ui.MUTED).apply { setSingleLine(); maxWidth = Ui.dp(c, 225f); ellipsize = TextUtils.TruncateAt.END })
		card.addView(details)
		return card
	}

	/** Sends the selected text to the notebook. */
	private fun selectionToNotebook(at: Pair<Float, Float>?) {
		val sel = pages.selection ?: return
		val text = pages.selectionText()
		val r = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
		for (q in pages.selectionQuads()) for (k in 0 until 4) r.union(q[k * 2], q[k * 2 + 1])
		pages.clearSelection()
		if (text.isBlank()) return
		sendToNotebook(text, null, sel.page, if (r.left <= r.right) r else null, at)
	}

	/** Sends the selected highlight's words to the notebook. */
	private fun highlightToNotebook(at: Pair<Float, Float>?) {
		val (p, an) = pages.selectedAnnot ?: return
		val text = pages.annotText().ifBlank { an.contents }
		pages.clearSelection()
		if (text.isBlank()) { toast("No words under this highlight"); return }
		sendToNotebook(text, null, p, RectF(an.rect), at)
	}

	/* ---------- leaving ---------- */

	private fun versionName(): String = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (_: Throwable) { "" }

	private fun goLibrary() {
		if (noteDoc != null) {
			if (!notebookClosing) shutNotebook { goLibrary() }
			return
		}
		startActivity(Intent(this, LibraryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
		finish()
	}

	@Deprecated("Deprecated in Java")
	override fun onBackPressed() {
		val ov = overlay
		if (ov != null) { root.removeView(ov); overlay = null; return }
		if (popupBox != null) { closePopup(); return }
		if (editor.visibility == View.VISIBLE) { closeEditor(inline != null || notesActive); return }
		if (emptyPress != null) { emptyPress = null; hideSelBar(); return }
		if (pages.selection != null || pages.selectedAnnot != null) { pages.clearSelection(); return }
		if (tool != Tool.NONE) { setTool(Tool.NONE); return }
		if (panel.visibility == View.VISIBLE) { closePanel(); return }
		if (notesOpen()) { hideNotebook(); return }
		goLibrary()
	}

	override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
		if (editor.visibility == View.VISIBLE) return super.onKeyDown(keyCode, event)
		when (keyCode) {
			KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT -> { pages.pageBy(1); return true }
			KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT -> { pages.pageBy(-1); return true }
			KeyEvent.KEYCODE_Z -> if (event?.isCtrlPressed == true) { undo(event.isShiftPressed); return true }
			KeyEvent.KEYCODE_TAB -> if (event?.isCtrlPressed == true && docs.size > 1) {
				val i = docs.indexOf(cur)
				val n = if (event.isShiftPressed) (i - 1 + docs.size) % docs.size else (i + 1) % docs.size
				activate(docs[n]); return true
			}
		}
		return super.onKeyDown(keyCode, event)
	}

	override fun onPause() {
		super.onPause()
		if (notesActive && editor.visibility == View.VISIBLE && pendingPicture == null && !noteFilePickerOpen) closeEditor(true)
		noteDoc?.let { nd -> if (nd.opened && !notebookClosing) saveDoc(nd, force = true) { err -> if (err != null) toast("Notebook save failed: $err") }; noteNb?.let { nb -> if (nd.opened) { nb.page = notePages.page; Store.putNotebook(this, nb) } } }
		val d = bookDoc()
		if (d != null && d.opened) d.book?.page = mainPages.page
		for (x in docs) {
			x.book?.let { b -> if (x.totalNotes >= 0) b.notes = x.totalNotes; Store.put(this, b) }
			if (x.engine?.dirty == true) saveDoc(x)
		}
		saveTabs()
	}

	override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
		super.onConfigurationChanged(newConfig)
		// Do not close/reopen panes (which changes focus or commits editors).
		topWrap.animate().cancel(); bottomBar.animate().cancel(); slider.animate().cancel()
		root.requestLayout()
		val observer = root.viewTreeObserver
		observer.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
			override fun onGlobalLayout() {
				if (root.viewTreeObserver.isAlive) root.viewTreeObserver.removeOnGlobalLayoutListener(this)
				if (isDestroyed) return
				if (panel.visibility == View.VISIBLE) {
					val lp = panel.layoutParams as FrameLayout.LayoutParams
					lp.width = panelWidth(); panel.layoutParams = lp
				}
				applyBarGeometry()
				placeNotebookPane()
				if (editor.visibility == View.VISIBLE) {
					val ep = editor.layoutParams as FrameLayout.LayoutParams
					ep.width = minOf(Ui.dp(this@ReaderActivity, 600f), maxOf(1, root.width - Ui.dp(this@ReaderActivity, 16f)))
					editor.layoutParams = ep
					positionEditor(); layoutInline()
				}
				popupBox?.let { v ->
					val lp = v.layoutParams as FrameLayout.LayoutParams
					lp.width = minOf(lp.width, root.width); lp.height = minOf(lp.height, root.height)
					lp.leftMargin = lp.leftMargin.coerceIn(0, maxOf(0, root.width - lp.width))
					lp.topMargin = lp.topMargin.coerceIn(0, maxOf(0, root.height - lp.height)); v.layoutParams = lp
				}
				updateSelBar()
				root.post { if (!isDestroyed) { applyBarGeometry(); placeNotebookPane() } }
			}
		})
	}

	override fun onTrimMemory(level: Int) {
		super.onTrimMemory(level)
		if (level >= TRIM_MEMORY_RUNNING_LOW) {
			mainPages.trim(); notePages.trim()
			for (d in docs) { d.pageThumbs.evictAll(); if (d !== cur) { d.parked?.let { recycle(it) }; d.parked = null } }
		}
	}

	override fun onSaveInstanceState(outState: Bundle) {
		pendingNotebookExport?.let { outState.putString("notebookExport",it.absolutePath) }
		super.onSaveInstanceState(outState)
	}

	override fun onDestroy() {
		if (::editor.isInitialized && notesActive && editor.visibility == View.VISIBLE) closeEditor(true)
		destroying = true
		closePopup()
		main.removeCallbacksAndMessages(null)
		noteDoc?.let { d ->
			d.engine?.let { e ->
				// The engine's own Handler/worker outlives this Activity. Drain even if a save
				// had already been waiting on a removed Activity runnable.
				if (d.opened) {
					d.saving = false; d.saveWaiters.clear()
					e.saveAndClose(d.notebookId) { err ->
						if (err != null) {
							e.log("Final notebook save failed: $err")
							Toast.makeText(applicationContext,"Notebook save failed: $err",Toast.LENGTH_LONG).show()
							e.close()
						}
					}
				} else e.close()
			}
		}
		notePages.release()
		mainPages.release()
		for (d in docs) {
			d.token?.stopped = true
			d.notesToken?.stopped = true
			d.engine?.let { e ->
				if (d.opened && (d.unsaved || e.pendingEdits)) e.saveAndClose { err -> if (err != null) { e.log("Final PDF save failed: $err"); e.close() } }
				else e.close()
			}
			d.engine = null
			d.parked?.let { recycle(it) }
		}
		super.onDestroy()
	}

	private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
