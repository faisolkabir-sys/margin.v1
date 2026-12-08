# Margin — Development Plan, Phases 12–22

**Date:** 5 December 2026  
**Status:** Design and implementation plan; no new feature code or device validation in this revision.  
**Baseline:** The integrated native Kotlin / Android Views / MuPDF source, with phases 1–11 and consolidation fixes.  
**Execution constraints:** Preserve existing PDF and notebook data, undo, annotation compatibility and the user's preferences. No Gradle build, APK production or Git push unless separately authorized. The prior source remains uncompiled and requires device validation.

## Superseding decisions

- Phase 5 (secondary floating PDF viewer) is superseded: remove its user-facing entry and lifecycle once shared floating-window code is extracted. Floating Notebook and annotation preview remain distinct.
- Phase 7 (even-margin symmetry and selected-page crop) is superseded by Phase 20: document-wide independent odd/even manual crop templates.
- Phase 8 (Callout removal/redesign) is expanded by Phase 22. Existing Clean card style (ID 11) and legacy callout data stay compatible; creation remains gated until the new implementation passes testing.
- Existing phase 2, 9 and 10 features are extended by phases 12, 14 and 17. Do not build competing editors, magnifiers or marker systems.

## Phase 12 — Notebook live editing
Fix the probable Z-order/coordinate issue between the floating notebook and transparent live EditText. Use a shared pane-aware editor layer, maintain cursor and selection while resizing/scrolling/zooming, auto-grow text bounds, and safely commit on Done or pane dismissal. Test existing text edits and keyboard changes. Avoid saving every keystroke.

## Phase 13 — Text box and bullets
Extend the existing rich-text toolbar and renderer with bullet lists, automatic continuation on Enter, blank-item Enter to exit the list, indentation/outdent, and text wrapping. Retain styling, editable text and accurate PDF appearances after save/reopen. Reuse this formatting model for Smart Callout text.

## Phase 14 — Enlarged selection/highlighter magnifier
Target a roughly 1.5–2× larger lens with an active-character upper-text source and appropriate fallback for Android versions. Use one magnifier implementation for selection handles, selection gesture and highlighter, clamped to the visible screen. Test both tablet orientation and phone screens.

## Phase 15 — Resizable floating Notebook
Drag the header, resize from a corner, remember bounded position and dimensions, keep the current floating/docked setting and main-PDF-touch auto-hide behavior. Reuse floating frame geometry from the former secondary PDF viewer. Remove the second-PDF viewer entry; keep the Notebook independent of annotation preview. Preserve cursor, page, focus and saves during resizing.

## Phase 16 — Annotation image/link preview
Selecting a Note or Text Box with an image or link automatically opens a compact, movable, resizable preview, not a fullscreen viewer. Display associated images (including multiple images) and clickable links; use the existing ZoomImage for pinch, pan and double-tap zoom. Never automatically navigate external links. Show one annotation preview at a time and close it when the underlying selection changes. Share the preview component with Smart Callout Popup mode; do not create a second competing popup system.

## Phase 17 — Type-aware margin markers
Use annotation-specific icons plus their saved colour: highlight, underline, sticky note, text box, picture, ink, link, shape and callout. Group overlapping markers with a count, and open precisely the selected annotation on tap. Use the same marker system for the Margin callout mode. Keep markers distinct from page slider and source-excerpt markers.

## Phase 18 — Notebook storage and menu simplification
Use a device-visible designated Margin/Notebook folder, with original PDF filename and optional subject subfolder, e.g. Margin/Notebook/ENT/Scott-Brown.pdf. Preserve shared-subject notebooks, stable notebook IDs, source links, and existing data. Safely migrate old internal files and handle duplicate filenames/collisions; obtain storage access when required. Remove Notebook menu's Save to tablet pictures, Save to tablet text, and Share text. Retain Save as PDF, Share PDF, Rename, Delete Page and Dock/Float. Preserve existing exports where unrelated to the Notebook menu.

## Phase 19 — Larger Note icons
New sticky notes default to 40 PDF points instead of 20; keep manual sizing and existing annotations' saved sizes. Verify PDF appearance generation, hit testing, dragging, and save/reopen.

## Phase 20 — Non-destructive manual odd/even crop
Keep Crop Margins On/Off and introduce independent draggable manual crop rectangles for odd and even pages. Apply odd template to 1,3,5... and even template to 2,4,6... across the entire document using normalized original page coordinates. Provide preview and Reset. Remove old Even Crop Margins and Select Pages to Crop controls. Handle older crop settings without silently changing source content; never physically crop or delete PDF pages. Coordinate transformation must preserve text selections, anchors and annotations.

## Phase 21 — True fullscreen reading
Blank-PDF tap hides upper/lower controls, vertical slider and annotation markers, releases reserved slider and marker gutter space, and expands the usable page width. Restore the previous controls and exact reading position on next tap. Respect selected annotation and active editor touch behavior; do not accidentally hide an editing field. Reuse one geometry coordinator across fullscreen, notebook, panels, crop and zoom.

## Phase 22 — Margin Smart Callout

**Source:** The same project's 5 December 2026 “Plan PDF Callouts” conversation, in which the final concept was a single Smart Callout supporting four presentation modes. The design below carries that concept forward; implementation is pending.

### 22.1 Single annotation, four presentation modes

| Mode | Presentation and behavior |
|---|---|
| Classic | Compact Clean Card anchored to a page point or selected text by a visible leader. Move and resize the card without moving its anchor. |
| Margin | Position the card in a suitable margin or show an identifiable callout marker; selecting the marker reveals the annotation. Reuse Phase 17 rather than adding another gutter. |
| Popup | Collapse to an anchor indicator. Tap to show the note, text, attached images and links in the compact Phase 16 popup. Never open another PDF viewer. |
| Multi-anchor | One card connected to multiple original PDF-coordinate targets. Move each endpoint independently; maintain the same text, annotation identity and undo history. |

Mode switching changes the presentation, not the note's identity, contents, attachments, links or style. A multi-anchor callout can use a suitable base presentation without creating duplicate text annotations. Clean card ID 11 remains the default; keep older design IDs readable and editable.

### 22.2 Creation, selection and editing
- Create by direct placement, attach to selected text, or use the existing capture gesture.
- Automatically place the card in nearby whitespace with minimal overlap with PDF text or other annotations. Permit manual placement when ideal whitespace is unavailable.
- Tap selects, double-tap edits using the Phase 12 live editor, long-press opens contextual actions.
- Drag card, endpoint or elbow independently; resize via handles; provide fit-text and add-anchor controls.
- Outside tap commits safely and collapses the active popup/selection as appropriate. The main PDF's fullscreen gesture must not discard a pending edit.
- Contextual actions: Edit, Style, Anchor, Mode, Add Anchor, Duplicate, Fit Text, Link to Notebook, Lock, Delete.
- Make locked annotations selectable/readable, but protect them against accidental move/resize. Deletion retains existing undo behavior.
- Include bullets from Phase 13; keep linked Notebook excerpts connected to their original PDF coordinates and source annotation.

### 22.3 Style editor
- Live style preview, text colour, background colour, opacity 0–100%, font size 9–18 pt as the proposed compact default range; preserve existing broader sizes for legacy annotations.
- Optional border, border colour/thickness, solid/dashed lines, straight/elbow/curved leaders, arrowhead/dot/none endpoint.
- Text auto-wrapping, fit to content, padding and user-resizable bounds.
- Saved favorites/presets use existing preference/style infrastructure, not duplicate settings.
- Use Margin's visually distinct Clean Card design rather than reproducing any other app UI.

### 22.4 Data, PDF interoperability and architecture
- Extend the existing Obj/TextStyle and MuPDF annotation model rather than create a separate annotation database.
- Store original PDF-coordinate anchors and card geometry independent of display crop, zoom, screen orientation or notebook placement.
- Classic callouts should remain editable PDF FreeText annotations with a callout leader (CL) where supported by the PDF writer.
- Advanced presentation and multi-anchor metadata must preserve original note text and exact geometry; maintain PDF appearance streams and provide a flattened export path for recipients requiring a faithful visible representation. Do not claim universal advanced-mode editability in another PDF reader.
- Preserve old callout annotations, IDs, stored styles, editing and conversion paths. Validate round-trip save/load and read older PDFs without migration data loss.
- Keep creation behind Store.CALLOUT_UI_ENABLED until the redesigned UI, saves and interoperability pass acceptance testing.

### 22.5 Work sequence and acceptance tests
1. Foundation: define stable anchor/card metadata, legacy compatibility, selection identity, geometry and undo; inspect existing Obj, Art, PdfEngine and ReaderActivity paths.
2. Classic: real-time text, anchor placement, cardinal/elbow leader, dragging, style editor and bounds.
3. Margin + Popup: reuse Phases 16,17,21; test marker navigation, zoom, crop, resize and outside tap.
4. Multi-anchor: add/remove individual targets, edit endpoints, lock/duplicate, save/reopen.
5. Compatibility: reopen old and new PDFs; test text and appearance in an external PDF reader, flattened export, source links, rotation, permission failures, and note save/close.
6. Only after acceptance, re-enable the creation option. Test on Fire HD 10 and phones when devices are available.

## Consolidated development order
1. Critical: Phases 12 and 21 (live typing and fullscreen geometry).
2. Shared UI/data infrastructure: Phases 13–17 and 20 (editor, magnifier, movable windows, preview/markers, crop templates).
3. Persistence and cleanup: Phases 18–19 (storage, menus and note icon size).
4. Smart Callout foundation can be planned alongside the above; implementation integrates shared editor, popup, markers, and crop/zoom coordinates rather than duplicating them.
5. Regression checks: existing highlights, notes, excerpts, notebooks, crop, selection, masking, undo, saving, and legacy callouts. Compilation/device testing remains outstanding; do not publish a release as verified before it is tested.

