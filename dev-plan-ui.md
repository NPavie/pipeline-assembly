# Embedded Swing UI — Layout Optimization & Development Plan

This document specifies the embedded Swing graphical interface of DAISY Pipeline 2 and serves as a
self-contained development plan for an AI coding agent.

**Current status:** Features F1 (XML caching), F2 (Settings dialog & `user-settings.xml`),
F3 (Conversion window), and F4 (no-arg full GUI & `convert` command) have been implemented in a
first pass, **but the layout and state transitions of `ui/ConversionWindow.java` are broken**
(especially when a conversion is running and in one-shot progress mode). The primary objective of
this plan is to **refactor and optimize `ConversionWindow`'s layout, sizing, and state machine**
while preserving all existing functionality and accessibility support.

---

# Context & Codebase Map

This repository is the `pipeline-assembly` Java/Maven project packaging DAISY Pipeline 2 along
with an embedded CLI (`CommandLineInterface`) and embedded Swing UI (`GraphicalInterface`),
compiled with **Java 8 source/target** into `target/simple-api` on a plain classpath (no JPMS).

All source files live in `src/main/java`:

- `GraphicalInterface.java` (default package) — Entry point launched by `pipeline2 ui`
  (`src/main/resources/bin/pipeline2` and `pipeline2.bat`). Dispatches:
  - no args → `new ui.ConversionWindow()` (full GUI, starts in input selection);
  - `settings` → `new ui.UserSettingsWindow(...)`;
  - `convert <filepath> [--with-script <id> [--<opt> <val> ...] [--run]]` →
    `new ui.ConversionWindow(file, scriptId, options, run)`;
  - `<cli-command>` → delegated to `CommandLineInterface.Command`;
  - `<script> [--<opt> <val> ...]` → `new ui.ConversionWindow(script, options)` (one-shot progress).
- `CommandLineInterface.java` (default package) — CLI with `descriptors`, `scripts`, `script`,
  `datatypes`, `datatype`, `settable-properties`, `help`.
- `api/SimpleAPI.java` — Embedded Pipeline facade (`getInstanceForScript`, `getUnfilteredInstance`,
  `startJob`, `getScripts`, `getDatatypes`, `getSettableProperties`, `setProperty`).
- `api/CommandLineJob.java`, `api/CommandLineJobParser.java`, `api/MessageQueueItem.java` — Job
  execution and progress/message monitoring model.
- `api/UserSettings.java` — Singleton reading/writing `user-settings.xml` in the user data folder.
- `ui/ConversionWindow.java` — **Primary file to refactor.** Single-window Swing UI handling input
  selection, script configuration, running conversion progress, details log, and one-shot mode.
- `ui/UserSettingsWindow.java` — Settings dialog (General, External services, Scripts options tabs).
- `ui/UserDataStore.java` — User data folder resolution, cached `scripts.xml`/`datatypes.xml`
  management, XML parsers, input file format detection, and script filtering.
- `ui/FormFields.java` — Typed Swing editors (`JCheckBox`, `JComboBox`, `JTextField`) deduced from
  option/property types and datatypes.
- `ui/LiveJLabel.java` — `JLabel` with `AccessibleRole.ALERT` for screen-reader live announcements
  (Java Access Bridge is enabled via `jabswitch /enable` in `pipeline2.bat`).
- `xml/*XmlWriter.java`, `xml/XmlUtils.java` — XML exporters for scripts, datatypes, properties.

Read-only reference XML exports committed at the repository root (never edit by hand):
- `scripts.xml` — All scripts with details (`id`, `input-filesets`, `output-filesets`, `<nicename>`,
  `<description>`, `<input>`, `<output>`, `<option>`).
- `datatypes.xml` — All datatypes (`<choice>` or `<data type=...>` with optional regex `<param>`).
- `properties.xml` — Settable Pipeline properties (`name`, `desc`, `value`).

User data folder ("appdata") resolution (already implemented in `ui/UserDataStore.java`):
1. System property `org.daisy.pipeline.data`
2. Environment variable `PIPELINE2_DATA`
3. OS default: `%APPDATA%/DAISY Pipeline 2` (Windows), `$XDG_DATA_HOME/DAISY Pipeline 2` or
   `~/.local/share/DAISY Pipeline 2` (Linux), `~/Library/Application Support/DAISY Pipeline 2` (macOS).

---

# Diagnosis: What Is Broken in the Current `ConversionWindow`

The previous implementation in `src/main/java/ui/ConversionWindow.java` suffers from the following
concrete layout and state-management defects that must be eliminated:

1. **Triple-column cramming in a fixed `900×600` window:**
   `mainSplit` (`JSplitPane` for `centerPanel` | `logScrollPane`) wraps `workSplit` (`JSplitPane`
   for a 250px `scriptList` | `formScroll`). When Details is open during a conversion, the disabled
   250px script list stays visible and the conversion form is squeezed into ~380px.
2. **Broken `JSplitPane` toggle (`setDetailsVisible`):**
   Calling `logScrollPane.setVisible(false)` on a child of `JSplitPane` leaves a dangling divider
   bar and never expands or shrinks the `JFrame`. Toggling Details on shrinks the form instead of
   expanding the window to make room for the log.
3. **Nested `JScrollPane`s in the conversion form:**
   `formPanel` is wrapped in `formScroll` (`new JScrollPane(formPanel)`), AND every tab of
   `optionsTabs` (`JTabbedPane`) is also wrapped in its own `JScrollPane`. Nested scroll panes fight
   over preferred sizes and mouse-wheel events, producing double scrollbars and clipped layouts.
4. **Broken one-shot mode (`showProgressOnly`):**
   `pipeline2 ui <script> ...` shows the `"work"` card—displaying an empty 250px
   `"Available conversions:"` list and a `"The conversion is running..."` placeholder next to the
   log pane—instead of a clean full-window progress dialog.
5. **Inconsistent state chrome and controls:**
   - `topPanel` (with a 0% progress bar) is shown during script selection before any conversion runs.
   - `Details` is visible even in input selection and before a conversion starts.
   - Clicking `Convert` leaves `Convert` visible (just disabled) instead of swapping it with
     `Details`, leaves `Settings` clickable mid-conversion, and fails to disable the port
     `Browse...` buttons in `setFormEditable(false)` (allowing edits to read-only fields).
   - `cancelButton` is still labeled `"Annuler"` (French) while all other controls are English.
   - `inputPanel` sits centered inside a giant `900×600` mostly empty window.

---

# Target UI Design: Single-Window State Machine & Layout Specification

`ui/ConversionWindow.java` must operate as a clean **4-state single window**. Each state owns a
well-defined panel hierarchy, window size, and bottom button bar.

## State Overview

| State | Entry point | Top (`NORTH`) | Center (`CENTER`) | Right (`EAST`) | Bottom bar (`SOUTH`) |
| --- | --- | --- | --- | --- | --- |
| **1. `INPUT_SELECTION`** | `pipeline2 ui` (no args) | Hidden | Compact input file + output folder form (with drag-and-drop) | None | `Settings`, `Next` (default), `Cancel` |
| **2. `CONFIGURE`** | After `Next`, or `pipeline2 ui convert <file> ...` | Hidden | Script selector bar (`NORTH`) + Conversion form (`CENTER`) | None | `Settings`, `Convert` (default), `Cancel` |
| **3. `RUNNING` / `FINISHED`** | Clicking `Convert`, or `--run` | Visible (`LiveJLabel` + `JProgressBar`) | Same script bar (disabled) + Read-only conversion form | Toggleable log drawer (collapsed by default; expands window width on right) | **Running:** `Details`, `Settings` (disabled), `Cancel`<br>**Finished:** `Details`, `Settings`, `Convert`, `Cancel` |
| **4. `ONESHOT_PROGRESS`** | `pipeline2 ui <script> ...` | Visible (`LiveJLabel` + `JProgressBar`) | Full-size `logScrollPane` directly (no form, no split pane) | None | `Cancel` |

---

## Detailed Layout Specifications per State

### State 1 — `INPUT_SELECTION` (Step 0)

Compact, top-aligned layout so the user isn't faced with a giant empty window:

```text
+-------------------------------------------------------------------+
| DAISY Pipeline 2                                            [_][X]|
+-------------------------------------------------------------------+
|  Drop a file here or browse to select a document to convert:      |
|                                                                   |
|  Input file:    [___________________________________] [Browse...] |
|  Output folder: [___________________________________] [Browse...] |
|                                                                   |
|  (optional subtle status label if definitions are still loading)  |
+-------------------------------------------------------------------+
|                                     [Settings]  [Next]  [Cancel]  |
+-------------------------------------------------------------------+
```

- Default window size: compact (e.g. `640×240`, minimum `520×220`), centered on screen.
- Uses `GridBagLayout` inside a top-anchored container (add a vertical glue filler at the bottom
  row with `weighty = 1.0`, or place the form in `BorderLayout.NORTH` of the card) with generous
  outer padding (`14–16px`).
- Drag-and-drop (`DropTarget`) stays active on the panel and frame; include a brief instructional
  hint or dashed/titled drop border so drag-and-drop is discoverable.
- Authorized input files: `.zip` (inspect entries for `.opf` → `daisy3`, `ncc.html` → `daisy202`),
  `.html` / `.xhtml` (excluding `ncc.html`), `ncc.html`, `.opf`, `.epub`, `.docx`, `.xml`
  (inspect root element `<dtbook>` → `dtbook`, `<document>` → `zedai`), `.pdf`.
- `Next` is the frame's default button (`frame.getRootPane().setDefaultButton(nextButton)`).
- While `scripts.xml` / `datatypes.xml` are being loaded/cached in the background (F1), show a
  non-blocking subtle status hint at the bottom of the input panel rather than showing a 0%
  conversion progress bar.

---

### State 2 — `CONFIGURE` (Steps 2–3: Script Selection + Conversion Form)

Replace the bulky 250px left-hand `JList` `JSplitPane` with a **compact script selector bar above
the conversion form**, giving 100% of the window width to the form:

```text
+-----------------------------------------------------------------------------+
| DAISY Pipeline 2                                                      [_][X]|
+-----------------------------------------------------------------------------+
| Conversion: [ Word to DTBook (word-to-dtbook)           v ] [Change file..] |
|             Transforms a Microsoft Office Word (.docx) document...          |
+-----------------------------------------------------------------------------+
| +- Inputs and outputs ----------------------------------------------------+ |
| | Input Docx file *: [ C:\...\sample.docx                   ] [Browse...] | |
| | DTBook output:     [ C:\...\DAISY Pipeline results        ] [Browse...] | |
| +-------------------------------------------------------------------------+ |
| +-[General options]-+-[Footnotes]-+---------------------------------------+ |
| | Document title:       [___________________________]                     | |
| | Document author:      [___________________________]                     | |
| | Tidy:                 [x]                                               | |
| | Repair:               [x]                                               | |
| |                                                                  [scroll] |
| +-------------------------------------------------------------------------+ |
+-----------------------------------------------------------------------------+
|                                           [Settings]  [Convert]  [Cancel]   |
+-----------------------------------------------------------------------------+
```

- Window size when entering `CONFIGURE` from `INPUT_SELECTION`: resize smoothly to a comfortable
  form size (e.g. `760×620`, minimum `620×480`), clamped to screen bounds and re-centered if
  expanding from the compact input window.
- **`workPanel` layout (`BorderLayout(0, 8)`, padding `10–12px`) — NO `JSplitPane`:**
  - **`NORTH` — Script selector header:**
    - Row 1: `"Conversion:"` `JLabel` (associated via `setLabelFor`) + `JComboBox<ScriptDef>`
      displaying `nicename (id)` + `"Change file..."` button (returns to `INPUT_SELECTION`,
      preserving the current input/output paths).
    - Row 2 (optional, 1-line muted/smaller label or wrapped label with tooltip): selected script's
      `<description>` so the user immediately knows what the selected conversion does.
    - When `CONFIGURE` opens, auto-select `--with-script` if provided, otherwise auto-select the
      first matching script in the combo box so the conversion form is immediately displayed.
  - **`CENTER` — `formPanel` (`BorderLayout(0, 8)`) — NOT wrapped in an outer `JScrollPane`!**
    - **`NORTH` — `portsPanel` (`GridBagLayout`, titled `"Inputs and outputs"`):**
      - Always lists `source` input port first, then `result` output port, then any remaining
        `<input>` / `<output>` ports.
      - Only `result` output port (and `<input>` ports) are editable/configurable for now; non-result
        output ports remain disabled.
      - Store every port's `Browse...` button alongside its `JTextField` (e.g. `portBrowseButtons`)
        so `setFormEditable(false)` disables both the text field and its browse button!
    - **`CENTER` — `optionsTabs` (`JTabbedPane`):**
      - Options sharing a hyphen-delimited first word (count > 1) are grouped into a dedicated tab
        named with the capitalized prefix; all other options go into `"General options"` (always the
        first tab). For example, in `word-to-dtbook`, options `footnotes-position`,
        `footnotes-level`, `footnotes-numbering`, `footnotes-start-value`, and
        `footnotes-numbering-prefix` are grouped under a `"Footnotes"` tab.
      - Each tab's inner `GridBagLayout` panel is placed inside **a single `JScrollPane`**
        (`VERTICAL_SCROLLBAR_AS_NEEDED`, `HORIZONTAL_SCROLLBAR_NEVER`,
        `getVerticalScrollBar().setUnitIncrement(16)`), with a vertical glue row (`weighty = 1.0`)
        at the bottom so fields stay top-aligned.
      - **Never wrap `formPanel` or `optionsTabs` in a second `JScrollPane`.**
      - Option editor types (via `ui/FormFields.java`): `boolean` → `JCheckBox`, `integer` → numeric
        `JTextField`, `<choice>` datatype → `JComboBox`, otherwise `JTextField`. Prefill priority:
        1) script XML `default`, 2) saved per-script defaults from `UserSettings`, 3) CLI options.
      - Required ports and options are marked with ` *` and validated whenever any field changes to
        enable/disable `Convert`.
- `topPanel` (progress bar) is **hidden**.
- Bottom bar: `Settings`, `Convert` (visible, default button), `Cancel`. (`Details` is hidden.)

---

### State 3 — `RUNNING` and `FINISHED` (Full GUI Mode)

When the user clicks `Convert` (or launches with `--run`), the **same window** transitions in place:

#### Collapsed (default when conversion starts)

```text
+-----------------------------------------------------------------------------+
| Running Word to DTBook                                                [_][X]|
+-----------------------------------------------------------------------------+
|  Converting DOCX to DTBook...                                               |
|  [===========================>                                   ]  45%     |
+-----------------------------------------------------------------------------+
| Conversion: [ Word to DTBook (word-to-dtbook)           v ] (disabled)      |
+-----------------------------------------------------------------------------+
| +- Inputs and outputs (read-only) ----------------------------------------+ |
| | Input Docx file *: [ C:\...\sample.docx                   ] [Browse...] | |
| | DTBook output:     [ C:\...\DAISY Pipeline results        ] [Browse...] | |
| +-------------------------------------------------------------------------+ |
| +-[General options]-+-[Footnotes]-+---------------------------------------+ |
| | (All editors read-only/disabled; user can still switch tabs & scroll)   | |
| +-------------------------------------------------------------------------+ |
+-----------------------------------------------------------------------------+
|                                    [Details >>]  [Settings (off)]  [Cancel] |
+-----------------------------------------------------------------------------+
```

#### Expanded (when user clicks `Details >>`)

```text
+-----------------------------------------------------------------------------+--------------------------------------+
| Running Word to DTBook                                                                                       [_][X]|
+-----------------------------------------------------------------------------+--------------------------------------+
|  Converting DOCX to DTBook...                                                                                      |
|  [============================================>                                                          ]  45%    |
+-----------------------------------------------------------------------------+--------------------------------------+
| Conversion: [ Word to DTBook (word-to-dtbook)           v ] (disabled)      | Conversion log                       |
+-----------------------------------------------------------------------------+--------------------------------------+
| +- Inputs and outputs (read-only) ----------------------------------------+ | Starting job for script:             |
| | Input Docx file *: [ C:\...\sample.docx                   ] [Browse...] | | word-to-dtbook ...                   |
| | DTBook output:     [ C:\...\DAISY Pipeline results        ] [Browse...] | | > Converting DOCX to DTBook          |
| +-------------------------------------------------------------------------+ | > | Cleaning DTBook(s)               |
| +-[General options]-+-[Footnotes]-+---------------------------------------+ |                                      |
| | (Read-only form preserves its exact pre-expansion width!)               | |                              [scroll]|
| +-------------------------------------------------------------------------+ +--------------------------------------+
|                                                                             |
+-----------------------------------------------------------------------------+--------------------------------------+
|                                                                            [<< Hide details] [Settings] [Cancel]   |
+-----------------------------------------------------------------------------+--------------------------------------+
```

#### Exact Behavioral Rules for `RUNNING` / `FINISHED`

1. **Progress header (`topPanel` in `frame`'s `NORTH`):**
   - Made visible when conversion starts; spans the full width of the window.
   - Contains `LiveJLabel` (centered or left-aligned, focusable, fires
     `AccessibleContext.ACCESSIBLE_NAME_PROPERTY` on text change) above `JProgressBar(0, 100)`
     with `setStringPainted(true)`.
2. **Read-only form while running:**
   - Disable the script selector `JComboBox` and `"Change file..."` button.
   - Set all port `JTextField`s non-editable AND disable all port `Browse...` buttons.
   - Set all option editors read-only/disabled via `FormFields.setEditable(editor, false)`.
   - Keep `JTabbedPane` enabled so the user can still inspect option tabs and scroll while running.
3. **Expandable right-side `"Details"` log drawer (NO dangling `JSplitPane`!):**
   - Let `LOG_DRAWER_WIDTH = 420` (minimum `280`).
   - Wrap `logScrollPane` in a `logDrawerPanel` (`BorderLayout`, titled or header-labeled
     `"Conversion log"`, padding `10px` on right/top/bottom) with a readable monospaced font
     (e.g. `Font.MONOSPACED`, size 12).
   - **Container management:** Hold a dedicated `bodyPanel` (`BorderLayout`) in `frame`'s `CENTER`:
     - When **collapsed**: `bodyPanel` contains **only** `centerPanel` in `BorderLayout.CENTER`
       (no `JSplitPane` in the component tree at all → zero stray divider!).
     - When **expanded**: place a fresh (or re-attached)
       `JSplitPane(JSplitPane.HORIZONTAL_SPLIT, centerPanel, logDrawerPanel)` in `bodyPanel`'s
       `BorderLayout.CENTER` with `setContinuousLayout(true)` and `setResizeWeight(0.65)`.
   - **Window width expansion & restoration (screen-safe):**
     - Before expanding, record `collapsedWidth = frame.getWidth()`.
     - Query the current screen's usable bounds (`GraphicsConfiguration.getBounds()` minus
       `Toolkit.getDefaultToolkit().getScreenInsets(gc)`).
     - Compute `targetWidth = Math.min(collapsedWidth + LOG_DRAWER_WIDTH, usable.width)`.
     - Adjust `x` only if needed so the right edge stays on screen:
       `int x = Math.max(usable.x, Math.min(frame.getX(), usable.x + usable.width - targetWidth));`
     - Call `frame.setBounds(x, frame.getY(), targetWidth, frame.getHeight())`, revalidate/repaint,
       and via `SwingUtilities.invokeLater` set the split pane divider to
       `Math.max(400, targetWidth - LOG_DRAWER_WIDTH)` so the conversion form keeps its comfortable
       width without being squished!
     - When **collapsing**: detach the split pane, put `centerPanel` directly back in `bodyPanel`,
       restore `frame.setSize(collapsedWidth, frame.getHeight())` (preserving user height changes),
       and revalidate/repaint.
   - Button label & accessibility:
     - Collapsed: text `"Details >>"`, accessible name `"Show conversion log details"`.
     - Expanded: text `"<< Hide details"`, accessible name `"Hide conversion log details"`.
4. **Bottom button transitions:**
   - On `Convert` click (`RUNNING`):
     - Hide `convertButton`, show `detailsButton` (in collapsed state by default).
     - Disable `settingsButton` so settings cannot reload scripts mid-conversion.
     - Keep `cancelButton` enabled; clicking it cancels the job (`worker.cancel(true)`,
       `cancelled.set(true)`) and closes the window with exit code `2`.
   - On completion (`FINISHED`, non-oneshot):
     - Keep `topPanel` visible showing 100% and the final status message.
     - Keep `detailsButton` visible (and keep the log drawer open if the user opened it) so the
       user can inspect messages after completion.
     - Re-enable the form, port `Browse...` buttons, script selector, `"Change file..."` button,
       and `settingsButton`.
     - Show `convertButton` again (re-enabled) so the user can adjust options or pick another script
       and run again.
     - On `FAIL` / `ERROR`, keep the existing `JOptionPane` confirmation dialog offering to open the
       log file (copied to `.txt` via `Desktop` when supported).

---

### State 4 — `ONESHOT_PROGRESS` (`pipeline2 ui <script> ...`)

One-shot mode must match the clean, lightweight original progress dialog:

```text
+-------------------------------------------------------------------+
| Running word-to-dtbook                                      [_][X]|
+-------------------------------------------------------------------+
|  Converting DOCX to DTBook...                                     |
|  [=============================>                         ]  52%   |
+-------------------------------------------------------------------+
| Starting job for script : word-to-dtbook with options:            |
| --source = [C:\...\sample.docx]                                   |
| --result = [C:\...\output]                                        |
| > Converting DOCX to DTBook                                       |
|                                                          [scroll] |
+-------------------------------------------------------------------+
|                              [Cancel]                             |
+-------------------------------------------------------------------+
```

- Window size: `640×420` (minimum `480×300`), centered.
- Uses its own dedicated `"progress"` layout (never shows `"work"`, `scriptCombo`, `formPanel`, or
  `JSplitPane`).
- `NORTH`: `topPanel` (`LiveJLabel` + `JProgressBar`).
- `CENTER`: `logScrollPane` directly (padded `0, 10, 0, 10`).
- `SOUTH`: `cancelButton` only (`detailsButton`, `settingsButton`, `convertButton`, `nextButton`
  are all hidden).
- Existing one-shot completion behavior is preserved unchanged:
  - `FAIL`/`ERROR` shows the `JOptionPane` log-open dialog.
  - Auto-closes after 3 seconds via Swing `Timer`, exiting with `0` (success), `1` (error), or `2`
    (cancelled).

---

# Feature Reference (F1–F4 Summary)

All four features must continue working cleanly after the layout refactor:

- **F1 — Cached scripts & datatypes (`ui/UserDataStore.java`):**
  Load `scripts.xml` and `datatypes.xml` from the user data folder if present; otherwise compute via
  `SimpleAPI.getUnfilteredInstance()` (`getScripts(true)`, `getDatatypes()`) and save to disk.
  Recompute when missing or after saving Settings.
- **F2 — Settings dialog (`ui/UserSettingsWindow.java`, `api/UserSettings.java`):**
  Manage `user-settings.xml` in the user data folder with this single canonical schema:
  ```xml
  <user-settings version="1" modified="2026-12-11T17:00:00+01:00">
    <default-result>path/to/folder</default-result>
    <property name="org.daisy.pipeline.property.name" value="true"/>
    <script-default id="word-to-dtbook">
      <option name="tidy">true</option>
      <option name="repair">true</option>
    </script-default>
  </user-settings>
  ```
  Tabs: "General" (default output folder defaulting to `<Documents>/DAISY Pipeline results` +
  typed property editors), "External services" (Azure/Google/AWS TTS + hidden Mistral/Datalab OCR
  properties), and "Scripts options" (per-script default option values). Saving applies properties
  via `SimpleAPI.setProperty`, recomputes cached XMLs with a `"Reenabling..."` status label, and
  notifies `ConversionWindow` to refresh available scripts (warning & resetting to script selection
  or input selection if the current script/file is no longer supported).
- **F3 — Conversion form & single-window progress (`ui/ConversionWindow.java`):**
  Built dynamically from cached `scripts.xml` + `datatypes.xml` following the 4-state layout
  specification above.
- **F4 — Launch modes (`GraphicalInterface.java`):**
  - `pipeline2 ui`: starts in `INPUT_SELECTION` → `CONFIGURE` → `RUNNING`/`FINISHED`.
  - `pipeline2 ui convert <filepath> [--with-script <script-id> [--<opt> <val> ...] [--run]]`:
    analyzes `<filepath>`, validates `--with-script` compatibility (error dialog + exit 1 on
    mismatch), enters `CONFIGURE` pre-filled (or directly starts `RUNNING` when `--run` is passed).
    Example:
    `pipeline2 ui convert path/to/sample.docx --with-script word-to-dtbook --tidy true --repair true`
  - `pipeline2 ui settings`: opens `UserSettingsWindow`.
  - `pipeline2 ui <script> [--<opt> <val> ...]`: starts in `ONESHOT_PROGRESS`.

---

# Implementation Plan (Ordered Tasks for the Agent)

Execute these focused, reviewable changes in `src/main/java/ui/ConversionWindow.java` (and minor
supporting helpers in `FormFields.java` only if needed):

1. **T1 — Clean 4-state container structure & fix `ONESHOT_PROGRESS`.**
   - Introduce an explicit `enum State { INPUT_SELECTION, CONFIGURE, RUNNING, FINISHED, ONESHOT_PROGRESS }`
     and a central `applyState(State)` method that controls visibility/enabled state of `topPanel`,
     bottom bar buttons, default button, and window size.
   - Remove the permanent `mainSplit` wrapper from `initializeUI`. Use a `bodyPanel` (`BorderLayout`)
     in `frame`'s `CENTER`.
   - For `ONESHOT_PROGRESS`, place `logScrollPane` directly in `bodyPanel` with `topPanel` visible
     and only `Cancel` in the bottom bar (size `640×420`).

2. **T2 — Replace horizontal script `JList` split with compact top selector + fix nested scroll panes.**
   - Replace `workSplit` + `JList<ScriptDef>` with a top script-selector header (`JComboBox<ScriptDef>`
     + `"Change file..."` button + 1-line script description label) in `workPanel`'s `NORTH`.
   - Place `formPanel` directly in `workPanel`'s `CENTER` (**remove `formScroll`**).
   - Keep `portsPanel` in `formPanel`'s `NORTH` and `optionsTabs` (`JTabbedPane`) in `formPanel`'s
     `CENTER`, with a single `JScrollPane` inside each tab (`HORIZONTAL_SCROLLBAR_NEVER`, unit
     increment 16, vertical glue at the bottom).
   - Auto-select the first matching script (or `cliScriptId`) when entering `CONFIGURE`.
   - Track port `Browse...` buttons in a list/map so `setFormEditable(false)` disables them cleanly.

3. **T3 — Implement screen-safe right-side `"Details"` log drawer.**
   - Wrap `logScrollPane` in a styled `logDrawerPanel` (titled `"Conversion log"`, monospaced font).
   - Implement `setDetailsVisible(boolean visible)` by swapping `bodyPanel`'s content between
     `centerPanel` alone (collapsed) and a `JSplitPane(HORIZONTAL_SPLIT, centerPanel, logDrawerPanel)`
     (expanded).
   - Save `collapsedWidth` before expanding, grow frame width by `LOG_DRAWER_WIDTH` (420px) clamped
     to current monitor usable bounds (shifting `x` left if needed), set the split divider so
     `centerPanel` preserves its width, and restore `collapsedWidth` when collapsing.
   - Toggle button text and accessible name between `"Details >>"` and `"<< Hide details"`.

4. **T4 — Polish `INPUT_SELECTION` layout, running-state transitions & English labels.**
   - Size `INPUT_SELECTION` compactly (`640×240`), top-align the form rows, add a clear drag-and-drop
     hint, and move `Next` into the bottom bar (next to `Settings` and `Cancel`) as the default button.
   - Standardize `cancelButton` text to `"Cancel"` (English, consistent with all other labels).
   - Enforce button transitions: hide `Convert` and show `Details` when `RUNNING`; disable `Settings`
     while `RUNNING`; re-enable `Settings`, form, and `Convert` on `FINISHED` while keeping `Details`
     available.
   - Ensure keyboard navigation and screen-reader accessibility remain intact (`LiveJLabel` with
     `AccessibleRole.ALERT`, `setLabelFor`, accessible names on all controls, focusable progress label).

---

# Constraints & Conventions

- **Java 8** language level, Swing only, plain classpath (no JPMS, no external UI libraries).
- Keep existing runtime patterns: `SwingWorker` for jobs, `SwingUtilities.invokeLater` for Swing
  mutations, `SimpleAPI.getInstanceForScript(script, options)` for conversions, stdout/stderr
  redirection to `logTextArea`, failure dialog opening `.txt` copy via `Desktop`, exit codes
  `0` (success) / `1` (error) / `2` (cancelled).
- **Accessibility:** preserve `ui.LiveJLabel`, fire `AccessibleContext.ACCESSIBLE_NAME_PROPERTY` on
  progress changes, set `setLabelFor` and accessible names on all new/changed controls.
- **English UI labels** throughout (`Cancel`, `Convert`, `Details >>`, `<< Hide details`,
  `Settings`, `Next`, `Browse...`, `Change file...`).
- Do **not** hand-edit `scripts.xml`, `datatypes.xml`, or `properties.xml`.
- Do **not** modify webservice/CLI behavior; restrict changes to the embedded Swing UI in
  `src/main/java`.

---

# Build & Verification

- **Compile `simple-api`:**
  ```powershell
  mvn clean package -DskipTests -Pwith-simple-api
  ```
  (On Windows test setup, `tests/launch.ps1 -rebuildapi` copies `target/simple-api` into
  `tests/daisy-pipeline/system/simple-api`.)
- **Manual GUI verification checklist:**
  1. `pipeline2 ui` (no args):
     - Opens compact `INPUT_SELECTION` window (~`640×240`) with no progress bar and no `Details` button.
     - Drag-and-drop or browse a `.docx` file → click `Next` → window resizes cleanly to `CONFIGURE`
       with top script dropdown (`Word to DTBook`), description, ports, and tabbed options
       (`General options`, `Footnotes`, …) with single-level scrolling per tab.
     - Click `Change file...` → returns cleanly to `INPUT_SELECTION`.
     - Click `Convert` → progress bar + live label appear at top; form, script dropdown, port
       `Browse...` buttons, and `Settings` become read-only/disabled; `Convert` swaps to `Details >>`.
     - Click `Details >>` → window widens on the right (staying within screen bounds) to show the
       log panel without squishing the form; click `<< Hide details` → log disappears cleanly with
       no leftover divider and window restores its previous width.
     - After completion → progress shows 100%, `Details` remains usable, `Settings` and `Convert`
       re-enable cleanly.
  2. `pipeline2 ui convert <sample.docx> --with-script word-to-dtbook --tidy true --repair true`:
     - Opens directly in `CONFIGURE` with `Word to DTBook` selected and `tidy`/`repair` checked.
     - Adding `--run` enters `RUNNING` directly.
  3. `pipeline2 ui word-to-dtbook --source <sample.docx> --result <dir>` (one-shot mode):
     - Opens compact `640×420` progress-only window (progress on top, full-width log area in center,
       `Cancel` at bottom — no empty script list, no form, no split pane), and auto-closes 3s after
       completion.
  4. `Settings` dialog from `INPUT_SELECTION` and `CONFIGURE`:
     - Verify `user-settings.xml` persistence, cache refresh, and script-list refresh on close.
