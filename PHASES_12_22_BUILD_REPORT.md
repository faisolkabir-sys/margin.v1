# Margin — integrated implementation, phases 12–22

**Status:** Source integration completed for the listed changes; Android compilation and device acceptance are pending. The archive includes the previous phases 1–11 and consolidation. No APK was generated or published and no Git push was made.

| Phase | Source changes |
|---|---|
| 12 | Raised the live editor above the Notebook pane; recalculates pane-relative coordinates on frames/keyboard/size changes, retains existing auto-grow and commits on pane/tab switches. |
| 13 | Shared editor bullet toggle, Enter continuation/empty-item exit, indent/outdent. Bullets and indentation are saved as Unicode text through the existing rich text format; no separate list schema. |
| 14 | Android 29+ magnifier builder uses an up-to-260 dp by 112 dp lens and 2.1× zoom; Android 28 uses platform default. Selection/highlighter and margin-highlighter drags invoke the magnifier. |
| 15 | Removed secondary floating PDF viewer entry, picker and rendering lifecycle. Notebook floats or docks, supports header dragging and corner resizing, remembers size and position. |
| 16 | Shared floating annotation preview, automatic per-selection opening for notes/text boxes with images or saved links, clickable links, image paging, pinch/pan/double-tap, drag and resize. Existing picture controls retained. |
| 17 | Typed, tinted margin icons and count for grouped markers; marker selection continues to navigate to the exact annotation. Smart Callout Margin mode uses the same marker system. Native PDF link records remain handled by the existing PDF links pipeline; note/text-box link metadata participates in markers. |
| 18 | Named Notebook paths in Margin/Notebook, optional subject subfolders, stable IDs, collision suffix, copy-first migration from legacy internal storage, book-key mapping with legacy fallback. User-selectable device folder via Android's Storage Access Framework: the working PDF is local and a device-visible copy is synced after save. Three unwanted Notebook menu options removed. |
| 19 | Fresh sticky-note default changed from 20 to 40 PDF points. Existing saved preferences and annotation sizes retained. |
| 20 | Odd/even manual crop editor uses preview bitmap and draggable normalized rectangle, document-wide parity application, reset, crop toggle. Old selected-page and symmetric-even controls removed; stored legacy settings remain readable until a new template is saved. PDF bytes/pages are not cropped. |
| 21 | Hiding reading bars also hides vertical page slider and releases slider/annotation gutter. Restoring bars restores geometry using existing relayout anchor; exact visual position requires device validation. |
| 22 | Versioned Smart Callout metadata, Classic/Margin/Popup/Multi-anchor modes, shared compact preview/marker system, independent extra-anchor handles, lock, duplicate, fit text, linked Notebook excerpt, Clean Card live style preview (background, opacity, border), existing leader/text tools. PDF appearance streams retain full callout content and multiple leaders while the reader can collapse the display. Creation stays gated by CALLOUT_UI_ENABLED as agreed. |

## Static checks performed

- `git diff --check`: passed.
- All 81 Android resource XML files parsed successfully.
- All Kotlin drawable references resolved to resource names.
- ZIP integrity checked with Python zipfile after creation.
- No Gradle, Kotlin compiler, Android emulator, device, PDF round-trip or external reader was run. Do not treat the archive as a tested release or installable APK.

## Important acceptance gaps

- Android APIs, Kotlin types, MuPDF rendering, annotations and lifecycle must be checked by a real build and on Fire HD 10 plus a phone. Android 28 uses the default-size magnifier.
- Device-visible Notebook folder requires the user to pick a writable parent from the Notebook menu; public copies are exported/synced from the local working file, not edited in place or imported back. Provider-specific permissions, collision naming, rename, migration, external removal and interrupted sync need device tests. Existing local notebook data is retained by copy-first migration.
- Bullet lists use literal bullet and whitespace text; sophisticated hanging indentation, nested-list semantics and rich-list interchange are not implemented.
- Smart Callout advanced creation is not enabled; same-page extra anchors are supported in the editor, with removal of the last extra anchor. Advanced cross-page anchors, individually selectable removal, separate border-color control and universal external PDF editability are not claimed. The linked notebook action creates a source-linked text excerpt, not a duplicate of the original callout.
- Exact reading position under bar/zoom/layout changes and all popup/keyboard/rotation interaction are acceptance tests, not verified behavior.
- Native PDF hyperlink markers beyond the existing link pipeline are not changed; the icon system recognizes annotation/link metadata it receives.

## Device acceptance checklist

1. Type in a floating and docked Notebook without pressing Done; scroll, resize, switch panes, rotate, dismiss and reopen. Verify text, caret, selection, formatting, auto-save and undo.
2. Test list toggle, continuation, empty item exit, indent, outdent and PDF text after save/reopen.
3. Test text selection handles, highlighter and margin highlighter at edges, with Android 28 and 29+.
4. Select notes and text boxes with multiple images and links; verify one compact popup, pinch/pan, link click only on user action, drag/resize and dismissal; check image share/copy/save.
5. Open groups of overlapping annotation markers and confirm precise selection and colour/type.
6. Migrate an older notebook, open two books with identical filenames, choose a subject folder and public destination; edit, save, reopen and check local/public copies. Test permission denial and storage loss without deleting original.
7. Confirm new note icons are 40 PDF points and old sizes unchanged.
8. Crop two differently sized odd/even pages, scroll, select text, annotate, zoom and reset. Confirm original PDF page sizes and content unchanged.
9. Hide and restore bars at normal and high zoom, with and without a docked notebook and vertical slider.
10. On existing Callouts test all modes, extra same-page anchors, duplication, locking, style, notebook link, undo, reopening and PDF appearance in a second reader before enabling creation.

