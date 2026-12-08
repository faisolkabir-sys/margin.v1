# Combined development revision — implementation plan
Historical baseline: all eleven workstreams were authorized together. The latest planned changes, including removal of secondary floating PDF viewer, manual odd/even crop, and Smart Callout, are in [Phases 12–22](Margin-Development-Plan-Phases-12-22.md). Existing Kotlin/Views/MuPDF architecture and document format remain; no Gradle build, APK or Git push in this session.

| Phase | Existing implementation audited | Planned change and risk |
|---|---|---|
| 1 | ReaderActivity.fillSelBar, updateSelBar; Store toolbar allowlists | Reuse selection bar; scrolling width bound, capture, page bookmarks, contextual filtering. |
| 2 | PageScrollView tap routing; ReaderActivity.startInline/closeEditor/focusPane | Optional direct typing on blank Notebook page, using transparent inline editor and existing FreeText commit; default floating popup, hide on main PDF touch, Settings opening mode/auto-hide, safe queued saves. |
| 3 | Art.EXCERPT, drawBackChip; ReaderActivity.putInNotebook/pieceCard | Improve card styling and source chip while retaining NoteLink and source corner markers. |
| 4 | PageScrollView own drag, text selection and margin highlight; capture() | Explicit Select gesture mode, capture entry in long-press menu; no conflict with free scrolling. |
| 5 | PageScrollView.show/release, PdfEngine.open/close, openTab | Floating secondary viewer with its own engine, movement/resize/transfer; first pass read-only to avoid competing PDF writers. |
| 7 | Book.crop, PageScrollView.crBox/findMargins, layoutSheet | View-only symmetric crop and selected existing pages; no PDF page insertion or source-content deletion. |
| 8 | Obj design IDs, Art.draw, callout flag and existing editing | New clean design with a new ID; retain old design compatibility and keep creation disabled until testing. |
| 9 | PageScrollView.dragTo/showMagnifier | Sample active character upper portion, position magnifier above finger separately when API supports it. |
| 10 | PageScrollView annots, selection and draw overlays | Right-edge annotation markers tied to page/id, stacked/grouped when dense; no PDF changes. |
| 11 | PdfEngine priority queue and PageScrollView preview/full render pipeline | Bounded low-resolution background previews, one warm job at a time, configurable first batch, viewport requests keep higher priority; cancel on detach/switch. |

Static review must cover touch-state, page coordinate transformations, lifecycle, stored preferences, legacy annotation models, and resource references. Runtime/compilation tests are required before release.
