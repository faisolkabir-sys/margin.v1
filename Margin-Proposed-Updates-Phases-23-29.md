# Margin PDF Reader — Consolidated Proposed Updates
**Date:** 5 December 2026  
**Project:** Pdf Reader Software development  
**Status:** Approved design direction / development handoff; not a completed or tested APK. Extend the existing Kotlin/Android Views/MuPDF implementation rather than rebuilding working features. The attached source ZIP remains the base. Several corrections exist in the previous working copy; confirm each against the actual base before integrating. No Git push or release publication is implied.

## Phase 23 — Bug fixes and code consolidation
- [ ] Fix Notebook live text visibility and clipping.
- [ ] Preserve cursor position during scrolling, zooming and resizing.
- [ ] Improve bullet lists, indentation and text wrapping.
- [ ] Fix Notebook identification for PDFs with identical filenames.
- [ ] Correct the Notebook folder structure to `Margin/Notebook/Subject/Filename.pdf` (subject optional); use collision suffixes only where needed.
- [ ] Improve Notebook save and synchronization safety; preserve private working copies and existing notes.
- [ ] Remove unused Notebook picture and text export code, without losing other export features.
- [ ] Fix stale annotation preview content.
- [ ] Remove redundant UI controls and obsolete code.
- [ ] Consolidate overlapping settings.
- [ ] Improve native PDF hyperlink margin markers.

## Phase 24 — Smooth UI transitions
| Interaction | Proposed motion |
|---|---|
| Notebook opening | Slide and fade, approximately 220 ms |
| Notebook hiding | Gentle fade/slide out, approximately 160 ms |
| Docking/undocking | Animated viewport adjustment, approximately 250 ms |
| Annotation popup | Subtle scale and fade, approximately 180 ms |
| Fullscreen | Smooth toolbar, slider and margin removal/restoration |
| Contextual toolbar | Subtle fade-in, approximately 120 ms |
| Navigation panel | Horizontal slide, approximately 220 ms |
| PDF tab switching | Short crossfade, approximately 120 ms |
| Formatting panel | Smooth vertical reveal |
| Dragging/resizing, handwriting and selection | Immediate finger tracking; no artificial delay |

- [ ] Centralized animation controller and cancellation/reversal of competing animations.
- [ ] Prevent white flashes during layout changes using existing page previews.
- [ ] Preserve PDF reading position, zoom and selection.
- [ ] Avoid unnecessary bitmap regeneration and repeated expensive relayout.
- [ ] Optimize for Fire HD 10 and lower-performance phones.
- [ ] Add one Interface motion preference: Smooth (default), Fast, Off; respect system reduced motion.

## Phase 25 — Redesigned Note reader and editor
### Reading popup
- [ ] Open Note in reading mode by default on selection, including notes without images or links.
- [ ] Full long paragraphs independently scrollable without opening the editor; selectable and copyable text.
- [ ] Adaptive height: small for short notes, bounded to roughly 70% of available screen height for long notes.
- [ ] Movable, resizable, compact rounded popup with a header (Note, Edit, More, Close).
- [ ] Attached images support paging, pinch-to-zoom, pan and double tap.
- [ ] Clickable web/PDF links and file attachments; never automatically navigate externally.
- [ ] Read replies and preserve attachment and existing action functionality.
- [ ] Dismiss on outside tap; explicit Edit opens editor.
- [ ] Reuse shared annotation preview rather than creating competing popup implementations.

### Minimalistic editor
| Group | Functions |
|---|---|
| Aa | Existing font, size, colour, bold, italic, bullets, indentation and supported formatting |
| Attach | Images, camera, clipboard, capture, files, PDF links and web links |
| More | Note icon, icon size, category and advanced properties |
| Done / Cancel | Commit or cancel via the existing editor/save logic |

- [ ] Default view: text and compact action groups only.
- [ ] Collapse advanced options by default; reveal one group at a time.
- [ ] Maximize usable writing area, maintain scrolling and visible caret.
- [ ] Keep Done and Cancel reachable above keyboard on small screens.
- [ ] Preserve existing editor functionality, annotation and attachment metadata.
- [ ] Smooth transition between read/edit; show attachment thumbnails only when present.

## Phase 26 — Unified rounded window design
Apply the same visual language to floating Notebook, Note reader, Note editor, image/link preview, Smart Callout popup and contextual dialogs. Reuse common geometry and window styling; do not introduce a second generic PDF viewer.

| Element | Specification |
|---|---|
| Floating window corners | 16 dp radius |
| Inner cards | 10–12 dp radius |
| Screen-edge clearance | 12–16 dp |
| Border | Subtle 1 dp |
| Header | Compact 44 dp |
| Shadow | Soft lightweight elevation |
| Resize handle | Minimal corner control |
| Colour | Margin's existing warm paper/teal design, adaptive dark colours where supported |
| Animation | Lightweight, consistent motion |

Keep PDF visible behind the window, avoid expensive blur and intrusive visual effects. Dragging/resizing directly follows the finger. Shared floating-window component and transition controller should prevent duplicated logic.

## Phase 27 — Phone and portrait layout optimization
- [ ] Automatic toolbar button reflow based on actual available measured width.
- [ ] Move overflow actions into More without losing configured functions or order.
- [ ] Adapt menu columns and avoid button compression, overlap or clipping.
- [ ] Maintain accessible touch targets and keep essential controls visible.
- [ ] Keep Close, Done and Cancel accessible, outside scrollable tool strips.
- [ ] Constrain floating windows to usable screen boundaries including keyboard/insets.
- [ ] Avoid excessively narrow docked Notebook and main PDF panes.
- [ ] Use floating Notebook fallback on narrow phones; retain preferred docking choice for wider layouts.
- [ ] Recalculate widths and positions after rotation, multi-window and display scaling.
- [ ] Improve keyboard-aware editor sizing and focus handling.
- [ ] Coordinate margins, slider, Notebook and fullscreen geometry.
- [ ] Test at phone widths 280/320/360/393 dp, portrait tablet 600/620/800 dp, and landscape tablet up to 1280 dp.

## Phase 28 — Smart Callout completion
- [ ] Classic Callout card and visible leader.
- [ ] Margin Callout marker using shared margin markers.
- [ ] Popup Callout using shared annotation preview.
- [ ] Multi-anchor Callout with independent anchor movement and individual deletion.
- [ ] Improved locking, resizing, fit-text and placement.
- [ ] Background, border, opacity, leader and endpoint customization.
- [ ] Notebook source linking.
- [ ] PDF save/reopen and compatibility with external readers; retain legacy metadata and appearances.
- [ ] Enable new callout creation only after successful validation (`CALLOUT_UI_ENABLED` remains disabled until acceptance). Do not claim universal external editability.

## Phase 29 — Final validation
- [ ] Review all code for duplication, conflicting logic/settings and outdated roadmap requirements.
- [ ] Verify backward compatibility and migration safety.
- [ ] Test PDF and Notebook saving, undo, reopen, multiple notebooks with identical book names, subject folders and interrupted shared-storage sync.
- [ ] Test phone and Fire HD 10 portrait/landscape layouts, rotation, keyboard and split screen.
- [ ] Verify cropping (independent manual odd/even templates, non-destructive), annotation, magnifier and gesture interactions.
- [ ] Verify animation performance and rapid toggle/reversal behavior.
- [ ] Prepare final source archive and complete handoff with changed files, status and outstanding limitations.
- [ ] Distinguish source checks from actual Kotlin compilation and device testing. Do not claim build success without an actual successful build.

## Existing behavior to preserve
Phases 1–22 remain the baseline: contextual toolbar, live Notebook typing, source-linked excerpt cards, gesture selection/capture, editable masking pen (not secure redaction), progressive rendering, larger magnifier, floating/docked Notebook with auto-hide setting, annotation-specific margin icons, 40-point default Note icons, manual odd/even crop, reading fullscreen and compatible Smart Callout metadata. The removed secondary floating PDF viewer and obsolete crop menu options should not be restored. Keep original PDF data, existing annotations, preferences and Notebook content intact.

**Implementation strategy:** Stabilize and extend existing shared code paths, not rebuild from scratch. Complete the source integration, handoff and validation before treating the revision as release-ready.
