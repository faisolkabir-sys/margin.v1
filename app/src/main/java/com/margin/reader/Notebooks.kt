package com.margin.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFPage
import com.artifex.mupdf.fitz.Rect
import com.artifex.mupdf.fitz.RectI
import com.artifex.mupdf.fitz.android.AndroidDrawDevice
import java.io.File
import java.io.OutputStream
import java.util.Locale

/**
 * Notebooks are ordinary PDFs kept in Margin's own folder, so every tool works in them and they
 * open in any PDF app. The paper (lines, dots, squares) is drawn into each page.
 */
object Notebooks {
	const val W = 595f
	const val H = 842f
	val PAPERS = listOf("Plain", "Lined", "Dotted", "Squared")

	/** Private working copies are authoritative; syncPublic mirrors them into shared storage. */
	fun dir(ctx: Context) = File(ctx.filesDir, "notebook-pdfs").apply { mkdirs() }
	private fun oldDir(ctx: Context) = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "Margin/Notebook")
	private fun safe(s: String) = s.replace(Regex("[^\\p{L}\\p{N} ._()-]"), "_").trim().trim('.').take(100).ifBlank { "Notebook" }
	private fun numberedName(folder: File, title: String, exclude: File? = null): String {
		val clean = safe(title.removeSuffix(".pdf"))
		val used = folder.listFiles().orEmpty().filter { it.isFile && it != exclude }.map { it.name }.toSet()
		var n = 1
		while ("notebook$n ($clean).pdf" in used) n++
		return "notebook$n ($clean).pdf"
	}
	@Synchronized fun file(ctx: Context, id: String): File {
		val legacy = File(File(ctx.filesDir, "notebooks"), "$id.pdf")
		val nb = Store.notebooks(ctx).firstOrNull { it.id == id } ?: return legacy
		val base = dir(ctx)
		val folderName = nb.folder.ifBlank { if (nb.subject) nb.name else "" }
		val folder = if (folderName.isNotBlank()) File(base, safe(folderName)) else base
		folder.mkdirs()
		val recorded = nb.path.takeIf { it.isNotBlank() }?.let { File(base, it) }
		if (recorded != null && recorded.isFile && recorded.length() > 0L) return recorded
		val oldRecorded = nb.path.takeIf { it.isNotBlank() }?.let { File(oldDir(ctx), it) }
		val candidates = listOfNotNull(oldRecorded, legacy, File(oldDir(ctx), "$id.pdf")).distinct()
		val source = candidates.firstOrNull { it.isFile && it.length() > 0L }
		val dest = File(folder, numberedName(folder, nb.name))
		if (source != null) {
			val tmp = File(folder, ".$id.migrate")
			try {
				source.copyTo(tmp, true)
				if (tmp.length() != source.length()) throw java.io.IOException("Notebook copy verification failed")
				if (dest.exists() || !tmp.renameTo(dest)) throw java.io.IOException("Could not finish notebook migration")
				nb.path = dest.relativeTo(base).path
				Store.putNotebook(ctx, nb)
				return dest
			} catch (t: Throwable) { tmp.delete(); throw t }
		}
		// Recover the working copy from the last shared-storage mirror if app data was cleared
		// or an old path disappeared. Never manufacture a blank file over the existing mirror.
		val publicUri = ctx.getSharedPreferences("notebook_public", Context.MODE_PRIVATE).getString("file:$id", null)?.let { Uri.parse(it) }
		if (publicUri != null) {
			val tmp = File(folder, ".$id.restore")
			try {
				ctx.contentResolver.openInputStream(publicUri)?.use { input -> tmp.outputStream().use { input.copyTo(it) } }
				if (tmp.isFile && tmp.length() > 0L && !dest.exists() && tmp.renameTo(dest)) {
					nb.path = dest.relativeTo(base).path
					Store.putNotebook(ctx, nb)
					return dest
				}
			} catch (t: Throwable) { tmp.delete(); throw java.io.IOException("Could not restore notebook from shared storage: ${t.message}") }
			tmp.delete()
		}
		// Preserve the recorded destination if it exists but is temporarily unreadable; do not
		// silently replace a missing/corrupt notebook with a blank PDF.
		if (recorded != null) return recorded
		val name = numberedName(folder, nb.name)
		val target = File(folder, name)
		nb.path = target.relativeTo(base).path
		Store.putNotebook(ctx, nb)
		return target
	}

	/** Rename the actual working PDF without changing its stable notebook ID. */
	@Synchronized fun rename(ctx: Context, id: String, newName: String) {
		val nb = Store.notebooks(ctx).firstOrNull { it.id == id } ?: throw java.io.IOException("Notebook record missing")
		val src = file(ctx, id)
		if (!src.isFile || src.length() <= 0L) throw java.io.IOException("Notebook file is missing or empty")
		val clean = safe(newName)
		val dest = File(src.parentFile, numberedName(src.parentFile, clean, src))
		if (dest.exists()) throw java.io.IOException("A notebook with that name already exists")
		val tmp = File(src.parentFile, ".$id.rename")
		src.copyTo(tmp, true)
		if (tmp.length() != src.length() || !tmp.renameTo(dest)) { tmp.delete(); throw java.io.IOException("Could not safely rename notebook") }
		if (!src.delete()) { dest.delete(); throw java.io.IOException("Could not replace the old notebook filename") }
		nb.name = clean
		nb.path = dest.relativeTo(dir(ctx)).path
		Store.putNotebook(ctx, nb)
	}

	/** A user-selected shared-storage root. The working PDFs remain local for safe MuPDF edits. */
	fun setPublicFolder(ctx: Context, tree: Uri) {
		ctx.contentResolver.takePersistableUriPermission(tree, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
		ctx.getSharedPreferences("notebook_public",Context.MODE_PRIVATE).edit().putString("tree",tree.toString()).apply()
	}
	fun hasPublicFolder(ctx: Context) = ctx.getSharedPreferences("notebook_public",Context.MODE_PRIVATE).contains("tree")
	private val publicExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
	
	fun verifyPdf(f: File) {
		if (!f.isFile || f.length() <= 0L) throw java.io.IOException("Notebook PDF is empty")
		val doc = Document.openDocument(f.absolutePath)
		try { if (doc.countPages() <= 0) throw java.io.IOException("Notebook PDF has no pages") }
		finally { doc.destroy() }
	}

	fun snapshot(ctx: Context, source: File): File {
		val f = File.createTempFile("notebook-snapshot-", ".pdf", ctx.cacheDir)
		try {
			val bytes = source.inputStream().use { input -> java.io.FileOutputStream(f).use { out -> val n = input.copyTo(out); out.fd.sync(); n } }
			if (bytes != source.length() || bytes != f.length()) throw java.io.IOException("Notebook snapshot incomplete")
			verifyPdf(f)
			return f
		} catch (t: Throwable) { f.delete(); throw t }
	}

	fun enqueueSync(ctx: Context, id: String, snapshot: File, done: (String?) -> Unit = {}) {
		publicExecutor.execute {
			var err: String? = null
			try { syncPublic(ctx,id,snapshot) } catch (t: Throwable) { err = t.message ?: t.toString() }
			finally { snapshot.delete() }
			done(err)
		}
	}

	/** Closed files are mirrored on the same process-wide queue as snapshots. */
	fun syncClosed(ctx: Context, ids: List<String>, done: (String?) -> Unit = {}) {
		if (!hasPublicFolder(ctx)) { done(null); return }
		publicExecutor.execute {
			var error: String? = null
			for (id in ids) try {
				val snapshot = PdfEngine.snapshotClosed(ctx,file(ctx,id))
				if (snapshot != null) try { syncPublic(ctx,id,snapshot) } finally { snapshot.delete() }
				else error = "A notebook is open; it will sync after its next save"
			} catch (t: Throwable) { error = t.message ?: t.toString() }
			done(error)
		}
	}

	/** Caller has completed a closed-file edit (page change or rename). */
	fun queueClosedSnapshot(ctx: Context,id: String) {
		if (!hasPublicFolder(ctx)) return
		try {
			val snapshot = PdfEngine.snapshotClosed(ctx,file(ctx,id)) ?: return
			enqueueSync(ctx,id,snapshot) { error -> if (error != null) android.util.Log.e("Margin","Notebook mirror failed: $error") }
		} catch (t: Throwable) { android.util.Log.e("Margin","Notebook snapshot failed",t) }
	}

	fun writeVerified(ctx: Context, snapshot: File, uri: Uri) {
		verifyPdf(snapshot)
		val cr = ctx.contentResolver
		val length = cr.openOutputStream(uri,"wt")?.use { out -> snapshot.inputStream().use { val n = it.copyTo(out); out.flush(); n } }
			?: throw java.io.IOException("Could not write destination")
		if (length != snapshot.length()) throw java.io.IOException("Export incomplete")
		fun digest(input: java.io.InputStream): ByteArray = input.use {
			val md = java.security.MessageDigest.getInstance("SHA-256")
			val buf = ByteArray(65536)
			while (true) { val n = it.read(buf); if (n < 0) break; if (n > 0) md.update(buf,0,n) }
			md.digest()
		}
		val back = cr.openInputStream(uri) ?: throw java.io.IOException("Could not verify destination")
		if (!digest(snapshot.inputStream()).contentEquals(digest(back))) throw java.io.IOException("Export verification failed")
	}

	@Synchronized fun syncPublic(ctx: Context, id: String, snapshot: File? = null) {
		val prefs = ctx.getSharedPreferences("notebook_public",Context.MODE_PRIVATE)
		val tree = prefs.getString("tree",null)?.let { Uri.parse(it) } ?: return
		val cr = ctx.contentResolver
		val working = file(ctx,id)
		val src = snapshot ?: working
		if (!src.isFile || src.length() <= 0L) throw java.io.IOException("Notebook file missing or empty")
		fun childDir(parent: Uri, name: String): Uri {
			val parentId=android.provider.DocumentsContract.getDocumentId(parent)
			val children=android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree,parentId)
			val cols=arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE)
			cr.query(children,cols,null,null,null)?.use { cursor ->
				while (cursor.moveToNext()) if (cursor.getString(1)==name && cursor.getString(2)==android.provider.DocumentsContract.Document.MIME_TYPE_DIR)
					return android.provider.DocumentsContract.buildDocumentUriUsingTree(tree,cursor.getString(0))
			}
			return android.provider.DocumentsContract.createDocument(cr,parent,android.provider.DocumentsContract.Document.MIME_TYPE_DIR,name) ?: throw java.io.IOException("Cannot create folder $name")
		}
		var folder=android.provider.DocumentsContract.buildDocumentUriUsingTree(tree,android.provider.DocumentsContract.getTreeDocumentId(tree))
		folder=childDir(folder,"Margin Notebooks")
		val nb=Store.notebooks(ctx).firstOrNull { it.id==id }
		val subject=nb?.folder.orEmpty().ifBlank { if (nb != null && nb.subject) nb.name else "" }
		if(subject.isNotBlank()) folder=childDir(folder,safe(subject))
		var target=prefs.getString("file:$id",null)?.let { Uri.parse(it) }
		var obsolete: Uri? = null
		if (target != null) {
			val insideTree = try { android.provider.DocumentsContract.isChildDocument(cr,tree,target) } catch (_: Throwable) { false }
			if (!insideTree) { obsolete = target; target = null }
		}
		if (target != null) {
			try {
				val folderId = android.provider.DocumentsContract.getDocumentId(folder)
				val targetId = android.provider.DocumentsContract.getDocumentId(target)
				// External-storage document IDs encode their parent path. Migrate old
				// Margin/Notebook copies into the new Margin Notebooks directory.
				if (folderId.contains(":") && targetId.contains(":") && targetId.substringBefore(':') == folderId.substringBefore(':') && !targetId.startsWith(folderId + "/")) {
					obsolete = target; target = null
				}
			} catch (_: Throwable) { }
		}
		if (target != null) {
			var currentName: String? = null
			try { cr.query(target, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) currentName = it.getString(0) } } catch (_: Throwable) { }
			if (currentName != null && currentName != working.name) {
				try {
					val renamed = android.provider.DocumentsContract.renameDocument(cr,target,working.name)
					if (renamed != null) target = renamed else { obsolete = target; target = null }
				} catch (_: Throwable) { obsolete = target; target = null }
			}
		}
		if (target==null) {
			target=android.provider.DocumentsContract.createDocument(cr,folder,"application/pdf",working.name) ?: throw java.io.IOException("Cannot create notebook PDF")
		}
		val dest=target ?: throw java.io.IOException("No destination")
		writeVerified(ctx,src,dest)
		prefs.edit().putString("file:$id",dest.toString()).apply()
		if (obsolete != null && obsolete != dest) try { android.provider.DocumentsContract.deleteDocument(cr,obsolete) } catch (_: Throwable) { }
	}

	private fun f(x: Float) = String.format(Locale.US, "%.2f", x)

	/** The page's drawing: soft paper lines (PDF points, origin at the bottom left). */
	private fun paper(kind: Int): String {
		val sb = StringBuilder()
		when (kind) {
			1 -> { // lined: soft blue-grey lines, a wider top band for a title
				sb.append("q 0.80 0.85 0.89 RG 0.45 w\n")
				var y = H - 84f
				while (y > 40f) { sb.append("36 ").append(f(y)).append(" m ").append(f(W - 36f)).append(' ').append(f(y)).append(" l S\n"); y -= 24f }
				sb.append("Q\n")
			}
			2 -> { // dotted
				sb.append("q 0.70 0.74 0.78 rg\n")
				var y = H - 36f
				while (y > 30f) {
					var x = 36f
					while (x < W - 30f) { sb.append(f(x - 0.55f)).append(' ').append(f(y - 0.55f)).append(" 1.1 1.1 re\n"); x += 18f }
					y -= 18f
				}
				sb.append("f Q\n")
			}
			3 -> { // squared
				sb.append("q 0.86 0.89 0.92 RG 0.35 w\n")
				var x = 36f
				while (x <= W - 36f + 0.1f) { sb.append(f(x)).append(" 36 m ").append(f(x)).append(' ').append(f(H - 36f)).append(" l\n"); x += 18f }
				var y = 36f
				while (y <= H - 36f + 0.1f) { sb.append("36 ").append(f(y)).append(" m ").append(f(W - 36f)).append(' ').append(f(y)).append(" l\n"); y += 18f }
				sb.append("S Q\n")
			}
		}
		return sb.toString()
	}

	private fun asPdf(d: Document): PDFDocument? = (d as? PDFDocument) ?: (Reflect.callOrNull(d, "asPDF") as? PDFDocument)

	private fun newPage(doc: PDFDocument, kind: Int) = doc.addPage(Rect(0f, 0f, W, H), 0, doc.newDictionary(), paper(kind))

	/** Makes a new notebook file with one page. */
	fun create(ctx: Context, id: String, kind: Int) {
		val out = file(ctx, id)
		if (out.exists() && out.length() > 0L) throw java.io.IOException("Notebook already exists; refusing to overwrite it")
		out.parentFile?.mkdirs()
		val tmp = File(out.parentFile, ".$id.create")
		val doc = PDFDocument()
		try {
			doc.insertPage(-1, newPage(doc, kind))
			doc.save(tmp.absolutePath, "compress")
		} finally { doc.destroy() }
		if (!tmp.isFile || tmp.length() <= 0L || !tmp.renameTo(out)) { tmp.delete(); throw java.io.IOException("Could not create notebook PDF") }
	}

	/** Adds a page after page [after] (-1: at the end), or deletes page [delete]. The notebook must be closed. */
	fun changePages(ctx: Context, id: String, kind: Int, after: Int = -1, delete: Int = -1) {
		val src = file(ctx, id)
		val tmp = File(src.parentFile, "$id.tmp")
		val d = Document.openDocument(src.absolutePath)
		try {
			val doc = asPdf(d) ?: throw IllegalStateException("not a PDF")
			if (delete >= 0) { if (doc.countPages() > 1) doc.deletePage(delete) }
			else doc.insertPage(if (after < 0 || after >= doc.countPages() - 1) -1 else after + 1, newPage(doc, kind))
			doc.save(tmp.absolutePath, "compress")
		} finally { d.destroy() }
		verifyPdf(tmp); java.io.RandomAccessFile(tmp,"rw").use { it.fd.sync() }; android.system.Os.rename(tmp.absolutePath,src.absolutePath)
	}

	fun pageCount(ctx: Context, id: String): Int = try {
		val d = Document.openDocument(file(ctx, id).absolutePath)
		try { d.countPages() } finally { d.destroy() }
	} catch (_: Throwable) { 0 }

	/** Each page as a picture, [width] pixels wide. */
	fun renderPages(ctx: Context, id: String, width: Int, each: (Int, Bitmap) -> Unit) {
		val d = Document.openDocument(file(ctx, id).absolutePath)
		try {
			for (i in 0 until d.countPages()) {
				val page = d.loadPage(i)
				try {
					val r = page.bounds
					val scale = width / (r.x1 - r.x0)
					val bm = Bitmap.createBitmap(width, Math.round((r.y1 - r.y0) * scale), Bitmap.Config.ARGB_8888)
					bm.eraseColor(Color.WHITE)
					val ctm = Matrix(scale, scale)
					val ib = RectI(Rect(r).transform(ctm))
					val dev = AndroidDrawDevice(bm, ib.x0, ib.y0, false)
					try { page.run(dev, ctm, null); dev.close() } finally { dev.destroy() }
					each(i, bm)
					bm.recycle()
				} finally { page.destroy() }
			}
		} finally { d.destroy() }
	}

	/** The words written and taken into the notebook, page by page, with where each piece came from. */
	fun text(ctx: Context, id: String, title: String): String {
		val sb = StringBuilder("# ").append(title).append("\n")
		val d = Document.openDocument(file(ctx, id).absolutePath)
		try {
			for (i in 0 until d.countPages()) {
				val page = d.loadPage(i) as? PDFPage ?: continue
				try {
					val items = ArrayList<Pair<Float, String>>()
					for (a in page.annotations ?: emptyArray()) {
						val t = try { a.contents ?: "" } catch (_: Throwable) { "" }
						val link = try { NoteLink.parse(a.getObject().get(NoteLink.KEY)?.asString()) } catch (_: Throwable) { null }
						if (t.isBlank() && link == null) continue
						val y = try { a.rect.y0 } catch (_: Throwable) { 0f }
						var line = t.trim().replace("\n", "\n  ")
						if (link != null && !link.isWeb) line += (if (line.isEmpty()) "" else "  ") + "_(" + Files.prettyName(link.name) + ", p." + (link.page + 1) + ")_"
						items.add(Pair(y, "- " + line.ifEmpty { "(picture)" }))
					}
					if (items.isEmpty()) continue
					sb.append("\n## Page ").append(i + 1).append("\n\n")
					for ((_, s) in items.sortedBy { it.first }) sb.append(s).append("\n")
				} finally { page.destroy() }
			}
		} finally { d.destroy() }
		return sb.toString()
	}

	fun copyTo(ctx: Context, id: String, out: OutputStream) = file(ctx, id).inputStream().use { it.copyTo(out) }

	/** A short, unused id. */
	fun newId(): String = "nb" + System.currentTimeMillis().toString(36)
}
