# Margin — Development Roadmap

**Status:** Combined first-pass implementation in source; compilation, device tests and release approval remain outstanding.  
**Baseline:** Native Android / Kotlin / classic Views / MuPDF fitz Java 1.28.5.  
**Rule:** Preserve the current PDF/Notebook architecture and minimal Margin visual identity. Inspect the existing implementation before changing it. The user has requested starting all eleven workstreams together. Keep each workstream separately testable and perform compile and regression checks before release. Do not claim Fire HD 10 device verification unless it has actually been performed.


> **Latest planning update (5 December 2026):** Phases 12–22 supersede conflicting historical requirements below. Secondary floating PDF viewer (Phase 5) is to be removed; selected-page/symmetric crop (Phase 7) is replaced by manual odd/even templates applied across the document. Phase 8 is expanded by the Smart Callout design (Phase 22). See [Phases 12–22 development plan](Margin-Development-Plan-Phases-12-22.md). These are planned changes, not implemented source.

## Approved implementation order

The consolidated backlog contains eleven phases, confirmed on 5 December 2026. All eleven workstreams have first-pass source changes in this revision; no feature is considered release-ready before compile and runtime regression checks.

### Phase 1–6 — Main feature development

#### 1. Contextual Toolbar
- Audit and extend the existing selection toolbar; do not create a competing toolbar.
- Show applicable actions near the selected text/annotation: highlight (using configured colours), underline, strike-through, copy, search, bookmark, send to Notebook, and capture excerpt/image.
- Keep it compact, prevent clipping at screen edges, and avoid obscuring the selection.
- Hide actions that do not apply in the current pane/context (for example, do not offer “Send to Notebook” while already in the Notebook).

#### 2. Notebook Direct Typing with Live Cursor
- Allow tapping a blank Notebook page to place a blinking insertion cursor and open the keyboard.
- Display typed text live at the insertion point; support multiline input, Enter, Backspace, cursor movement and text selection.
- Use a temporary transparent Android `EditText` overlay aligned with the PDF page. Account for PDF-to-screen transforms, zoom, scrolling, docked/floating pane offsets and keyboard resizing.
- Keep the overlay temporary; do not write every keystroke to the PDF. Commit the text to a persistent MuPDF text annotation on Done/exit, and remove the overlay.
- Handle cancel, focus changes, page changes, Notebook close and save without lost or duplicated text.
- Retain the existing movable/resizable Text Box workflow as a separate tool.
- Default opening mode: floating Notebook popup. Touch outside it on the main PDF to hide it (without discarding notes or losing position). Settings allow docked mode, an independent auto-hide switch and direct-typing mode.

#### 3. Improved Excerpt Card
- Refine the existing Notebook excerpt card rather than replacing the Notebook architecture.
- Visually distinguish captured text, captured image/region and handwriting where applicable.
- Improve typography, spacing, source title/page metadata and readability at different zoom levels.
- Preserve and verify the “Back to Book · p.N” return action and source-page corner marker; return to the correct source page/position.
- Verify drag-and-drop placement, sizing and overlap behaviour.
- Preserve Margin's existing design language (excerpt tint, left bar, source chip, corner mark and green drag outline); do not copy Flexcil's exact visuals.

#### 4. Gesture-based Selection and Capture
- Add an underline-like gesture beneath a line/sentence to select the intended text range, if it can be recognized reliably.
- Expose relevant contextual actions after selection.
- Support long-press capture of a document region and transfer the captured excerpt/image to Notebook.
- Do not break the existing margin-line highlight gesture.
- Test for conflicts with scrolling, pen, highlighter, eraser and other touch gestures. If recognition is ambiguous, use an explicit selection/capture mode instead of forcing the gesture.

#### 5. Popup PDF Viewer
- Open a second PDF in a floating popup over the main reader.
- Support moving, resizing, dismissing and transferring the popup document back to the main viewer.
- Design document ownership, tab behaviour, back navigation, page-position retention, annotation support and save lifecycle before implementation.
- Reuse floating Notebook concepts only where appropriate; the Notebook pane is not itself a generic second-PDF viewer.
- Ensure dismissing or transferring the popup does not lose edits or document position.

### Phase 7–11 — Additional improvements

#### 7. Crop Function Enhancement
- Allow even/consistent crop-margin selection.
- Support adding a page as part of the crop workflow and ensure the added page is handled throughout the crop operation.
- Preserve existing page order/content and validate the resulting page dimensions and crop boxes.
- User clarified: add/select existing pages through the page layout crop selection. Implement per-document crop page ranges and add-current-page selection; do not insert physical PDF pages or delete source content.

#### 8. Callout Removal and Redesign
- Current maintenance release: temporarily hide Callout creation and layout controls; retain all implementation code and the ability to view and edit existing Callouts. This is not the redesign.
- A new Clean card design (ID 11) is available for existing Callout editing and future creation. Legacy design IDs remain compatible. Callout creation stays hidden until regression and interoperability checks approve reactivation.
- Audit existing callout creation, selection, editing, pointer/leader geometry, save/load and PDF interoperability before changing it.
- Preserve callout text and annotation data during migration; test existing PDFs containing older callouts.

#### 9. Selection Magnifier Correction
- Correct selection magnifier positioning/content so it displays the upper portion of the text being selected clearly.
- Verify both selection handles, multi-line selection, page edges, zoom levels and screen edges.
- Avoid clipping or placing the magnifier over the active selection in a way that obstructs handle movement.

#### 10. Annotation Markers in the Right Lateral Margin
- Show a visual marker in the right lateral page margin for each applicable annotation, enabling quick visual scanning.
- Link each marker to the actual underlying annotation (not a decorative mark) and navigate/scroll to that exact annotation when tapped.
- Keep markers aligned during zoom, scroll, page resize and rotation/configuration changes.
- Prevent marker overlap on dense pages; use grouping/stacking or another compact strategy.
- Ensure markers are not mistaken for PDF content and do not alter the source PDF unless explicitly intended.

#### 11. PDF Initial Rendering Optimization
- Prioritize rendering the first visible pages immediately when a PDF opens rather than waiting for the entire document to be cached/rendered.
- Evaluate an initial priority batch of 30 pages, with an option/configuration to use up to 100 pages where device memory and document size permit.
- Render pages near the current viewport first; render remaining pages progressively in the background. Evaluate a page-priority scheduler and background rendering architecture, not just cache size changes.
- Keep scrolling responsive and avoid excessive memory use on the target Fire HD 10 (2019).
- Handle cancellation and tab switching so background work for an inactive document does not block the active reader.
- Measure cold-open time, first-page display time, memory use and scrolling performance on large PDFs.

## Implementation and release discipline
- Work in the order above unless the user explicitly reprioritizes it.
- Before each feature, inspect the actual Kotlin implementation and identify the existing functions/classes to extend.
- Make a concise plan and identify coordinate, gesture, persistence and backward-compatibility risks before editing.
- The current combined revision starts work on all eleven features, per user instruction. Carry out each phase’s regression checks independently.
- Run a compile check after a coherent batch and regression-test related existing features.
- Device-test on the Amazon Fire HD 10 (2019) when available; clearly distinguish compile checks from device verification.
- Preserve Kotlin + classic Android Views, MuPDF architecture, ordinary-PDF Notebook storage and existing annotation compatibility unless a deliberate migration is designed and approved.
