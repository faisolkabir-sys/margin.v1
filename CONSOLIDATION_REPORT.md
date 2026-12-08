# Margin — Integrated development revision
Date: 5 December 2026
Base: previous margin-native-all-phases source, Git base ddfffd8 (phase 9 with notebook)

## Changes in this consolidation pass
- Settings own the default notebook opening mode and direct-typing state. In-reader controls change the current activity session, not persisted defaults. Returning from Settings refreshes changed defaults, the Type indicator, highlight gesture and screen-on behavior.
- The floating Notebook still opens by default and hides when the main PDF is touched by default. Docked mode is retained. Opening the secondary reference viewer hides the Notebook; opening the Notebook closes the floating reference viewer. Docked Notebook and right-side navigation panel are mutually exclusive.
- Shared segmented controls in Sheets; ordered, validated, deduplicated toolbar/menu preferences.
- Masking Pen was removed from the active toolbar and annotation tool set; regular Pen, Highlighter pen, Shapes and Eraser remain.
- Top navigation owns Search, Contents and Go to page, with optional configured dock shortcuts retained. New-tab open is available from tab +; floating PDF viewer stays under More. Notebook add-page uses the header +. Selection action bar has one styled container.
- Separate page-edge marker gutter and vertical slider touch strip. Vertical slider is hidden while a narrow overlay navigation panel is open. Marker tap selects the linked annotation, including clustered markers; when zoomed, pan to the page edge to see its gutter.
- Notebook hide, save, close, export and pause use the shared save coordinator. Forced saves are normal-priority worker barriers following already queued edits. Pending requests share the next save pass; the separate final destruction save remains as lifecycle fallback.
- Page preview warming skips equivalent queued work, cancels superseded jobs, and can resume after trim/reopen. Pages thumbnails may reuse scaled copies of adequate cached previews, with separate bitmap ownership and cache invalidation on edits.
- Callout creation/layout UI remains gated off. Existing rendering, editing and conversion code is retained. New-callout code shares one saved design policy, with Clean card as the fresh default.
- The existing Android/MuPDF architecture has been retained in the source; the Masking Pen feature is excluded from the active tool set. No Gradle project, dependency, SDK, or signing configuration changed.

## Validation boundary
This is a source-level integration pass. No Gradle invocation, APK generation, Android installation, Git commit or Git push was performed. Static checks are not Kotlin compilation or device verification.

## Device verification checklist
1. Open a PDF, open Notebook, type on a blank page, touch the PDF to hide, reopen and confirm edits persist.
2. Test default docked and floating settings, session overrides, Settings resume, rotation, keyboard and popup dragging.
3. Open / close the side panel in docked mode; switch horizontal and vertical slider; test tapping individual and grouped markers in all layouts, including zoom and crop.
4. Test long-press/gesture selection, magnifier, excerpt capture and clipboard.
5. Add/delete notebook pages, export and share, switch notebooks and close the app immediately after typing; verify saved PDF content.
6. Open a PDF with legacy Callouts and confirm they are visible/editable while creation stays hidden.
7. Test large PDFs, 30/60/100 preview settings, memory trim and repeated tab switches. Warming is bounded low-resolution preview rendering; it is not full-resolution prerendering of every page.
8. Verify default and customized toolbar menus, action icons and crop selection including even margins/page ranges.

## Static verification results
- PASS: all 81 Android XML files parse.
- PASS: drawable resource references resolve across all 15 Kotlin source files.
- PASS: lexical delimiter checks and Git whitespace checks.
- PASS: consolidated source anchors and hidden Callout flag.
- PASS: prior Gradle configuration, manifest, and MuPDF engine match byte for byte.
- PASS: source ZIP has a valid archive structure and includes the Gradle wrapper.

### Session update — scrolling and preview layout
- Gesture detectors now receive the complete touch sequence while annotation gestures are active, enabling two-finger pan/zoom after cancelling an in-progress stroke/highlight. One-finger drawing remains active; Pen is not auto-deselected after each stroke.
- Annotation preview text is content-sized with a bounded, internally scrollable viewport. Text-only preview frames wrap to their content.
- Source regression checks: 9/9 pass. Kotlin build/device validation remains outstanding.
