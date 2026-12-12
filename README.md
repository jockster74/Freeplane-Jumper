# ![logo](images/jumper-logo.png) Freeplane-Jumper (High-Performance Fork)

A high-performance fork of [lilive/Freeplane-Jumper](https://github.com/lilive/Freeplane-Jumper) — the on-the-fly jumping search box for [Freeplane](https://www.freeplane.org/) mind maps — redesigned to stay instant on large maps with **thousands to tens of thousands of nodes**.

> **Upstream attribution:** All original features, UI design, and concept are by **lilive** ([lilive/Freeplane-Jumper](https://github.com/lilive/Freeplane-Jumper)). This fork keeps 100% feature and settings compatibility (`lilive_jumper.json`) while replacing the indexing and search engine to solve severe scalability bottlenecks on large mind maps.

> **Note**: The code analysis and all updates were made by Gemini 4 Neon; this project was
completed purely by prompting Gemini 4 Neon.
---

## What Was Slow in the Original Repository?

On maps with 5,000–50,000+ nodes, the original implementation became sluggish or unusable because several architectural bottlenecks compounded on every launch and every keystroke:

1. **Full map rebuild on every invocation (`Jumper.init` / `SMap` / `SNode.init`)**
   - Closing Jumper discarded the entire `SMap` and all cached plain text.
   - Reopening Jumper synchronously walked the whole map through Freeplane's **Scripting Proxy API** (`org.freeplane.api.Node`), creating proxy wrappers, evaluating formulas, calling `isVisibleOnViewsWithRoot` on every node, and running Freeplane's heavy `HtmlUtils.htmlToPlain()` + regex `.replaceAll("\n", " ")` on every node, detail, note, and attribute.
   - On a 10,000-node HTML-heavy map (`test/Big test map.mm`), Freeplane's `HtmlUtils.htmlToPlain()` alone accounted for **>90% of startup text-extraction time**.
2. **Regex engine & ~10+ object allocations per node per keystroke**
   - Even for plain-text searches (`Use regular expressions` unchecked), every query word was wrapped in `(?i)\Q...\E` and executed via `java.util.regex.Matcher` against every field of every node.
   - Every candidate node allocated `CoreMatch`, `FullMatch`, `HashSet`s, `ArrayList`s, and `Matcher` objects just to hold highlight ranges only ever needed for the ≤200 displayed results (**100,000+ short-lived allocations per keystroke** on 10k nodes).
   - Non-transversal searches did not short-circuit on the first missing term, and every keystroke first iterated the entire map to reset match fields (`clearPreviousSearch()`).
3. **Dynamic Groovy in hot loops**
   - All search loops ran as dynamic Groovy (without `@CompileStatic`), adding dynamic call-site dispatch and closure overhead on every node.
4. **No keystroke debouncing & Swing HTML `JList` layout thrashing**
   - Every single character immediately queued a new `SearchWorker` + `CacheWorker`.
   - Publishing matches one-by-one caused Swing's `JList` (with multi-label HTML cells and no fixed row height) to repeatedly re-parse HTML and recalculate heights across the list.
5. **Resource & concurrency bugs**
   - **Permanent thread leak:** `SearchEngine` created `Executors.newSingleThreadExecutor()` on every launch but never called `executor.shutdown()` on close, leaking a live worker thread every time Jumper was opened and closed.
   - **Stale results & races:** Cancelled `SwingWorker`s did not guard `process()`/`done()` with `isCancelled()`, and background threads mutated `SNode` state while the Swing EDT rendered cells.
   - **Minor bugs:** Off-by-one in `ResultsListModel.clear()` (`prevSize` instead of `prevSize - 1`), missing `UITools` import in `SearchEngine`, potential NPE in `SNode.stackSearch()` on uninitialized ancestors, and a `patters` typo in `Filter.toString()`.

---

## How This Fork Fixes It

### 1. Pure Java Flat Columnar Index (`src/main/java/lilive/jumper/index/MapIndex.java`)
- **Direct `NodeModel` reading:** Reads Freeplane's internal `NodeModel`, `DetailModel`, `NoteModel`, and `NodeAttributeTableModel` directly instead of creating Scripting Proxy wrappers per node. Non-formula text skips `TextController` completely; formulas (starting with `=`) still evaluate cleanly via `TextController`.
- **Single-pass HTML stripper (`FastHtml.java`):** Strips HTML tags, decodes common entities, and normalizes newlines in one linear character pass (~15–20x faster than `HtmlUtils.htmlToPlain()`).
- **Cache-friendly flat arrays in DFS pre-order:** Stores `core`, `coreLower`, `details`, `note`, `attrNames`, `attrValues`, `parentIdx`, `subtreeEnd`, and `levels` in parallel arrays.
- **Allocation-free plain-text matching & O(1) DFS bitmask transversal search:**
  - Uses pre-lowercased strings and JIT-intrinsified `String.indexOf` / `startsWith` (zero per-node allocations).
  - Transversal (branch) search propagates a 64-bit `long` bitmask of matched query terms top-down in DFS order (with lazy ancestor memoization for subset scopes like *Siblings* and *Descendants*), eliminating `HashSet` allocations and ancestor pointer chasing.
  - Regex mode reuses a single `Matcher` per pattern via `matcher.reset(text)`.
- **Fast candidate filtering:** Scope selection (`DESCENDANTS`, `SIBLINGS_AND_DESCENDANTS`) uses O(1) DFS `subtreeEnd` ranges, clone deduplication reads `NodeModel.allClones()` directly, and visibility checks use `subtreeEnd` + `NodeModel.hasVisibleContent(filter)`.

### 2. Persistent Per-Map Cache (`MapIndexCache.java`)
- Caches each open map's `MapIndex` in a `WeakHashMap<MapModel, Entry>` hooked into Freeplane's `IMapChangeListener`, `INodeChangeListener`, and `IMapLifeCycleListener`:
  - **Reopening Jumper on an unchanged map:** ~0 ms.
  - **After editing individual nodes:** Only modified nodes are refreshed in-place (`flushDirtyNodes()`).
  - **After structural edits (insert/delete/move):** Fast rebuild (~150–220 ms for 10k–50k nodes).
  - **When a map is closed:** Automatically evicted and listeners detached.

### 3. Lazy Highlighting, Debouncing & Bug Fixes
- **Stateless lazy highlighting (`SNode.groovy`):** Only the ≤200 matching rows create lightweight `SNode` view objects, and highlight spans + HTML are computed lazily on the EDT only for visible cells—eliminating background-thread/EDT data races. `NodeProxy` wrappers are created lazily via `ProxyFactory.createNode()` only when selecting or jumping to a node.
- **50 ms keystroke debounce (`Gui.groovy`)** & **single-batch result updates (`SearchEngine.groovy`)** to eliminate Swing HTML relayout thrashing and UI flicker.
- **Fixed all leaks and bugs:** Daemon executor shut down cleanly in `turnOff()`, generation-counter + `AtomicBoolean` cancellation guards, fixed `ResultsListModel.clear()` off-by-one, fixed missing `UITools` import, and null-safe `followSelected`.
- **Java 8 bytecode target:** Both Java and Groovy sources compile to Java 8 bytecode (major version 52), ensuring compatibility across Freeplane running Java 8, 11, 17, or 21.

---

## Benchmark Results

Measured using Freeplane's bundled runtime (**OpenJDK 21.0.11 + Groovy 4.0.27**) against the repository's 10,000-node HTML-heavy test map (`test/Big test map.mm`) and a 5x-replicated 50,000-node stress test, with 100% result parity verified:

### Index Build / Startup Time
*(Original Jumper paid this on **every open**; this fork builds **once per map load**.)*

| Engine | 10,000 nodes | 50,000 nodes | Speedup (50k) |
| :--- | ---: | ---: | ---: |
| Original Jumper (`SMap` + `SNode.init` via Proxy & `HtmlUtils`) | 2,100 ms | 4,411 ms | 1.0x |
| **This fork** (direct `NodeModel` + `FastHtml` single-pass stripper) | **159 ms** | **220 ms** | **20.0x** |
| **This fork** (subsequent opens via `MapIndexCache`) | **~0 ms** | **~0 ms** | — |

### Warm Search Latency (Median ms per Keystroke, `maxResults = 200`)

| Query Scenario | Original (10k) | **This Fork (10k)** | Speedup (10k) | Original (50k) | **This Fork (50k)** | Speedup (50k) |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| No-match 1 term (full scan, all fields) | 104.51 ms | **3.01 ms** | **~35x** | 437.71 ms | **14.13 ms** | **~31x** |
| 3-term transversal (branch search) | 199.66 ms | **2.98 ms** | **~67x** | 860.98 ms | **16.46 ms** | **~52x** |
| 3-term non-transversal (all fields) | 233.88 ms | **2.37 ms** | **~99x** | 855.35 ms | **14.23 ms** | **~60x** |
| 2-term transversal (core text only) | 128.83 ms | **0.52 ms** | **~248x** | 139.75 ms | **1.91 ms** | **~73x** |
| Regex search (all fields) | 69.20 ms | **23.36 ms** | **~3.0x** | 73.44 ms | **28.64 ms** | **~2.6x** |

---

## Installation

### 1. Enable Scripting Permissions in Freeplane
Jumper saves its preferences in `lilive_jumper.json` inside your Freeplane user directory.
1. Open Freeplane and go to **Tools → Preferences → Plugins → Scripting**.
2. Set **Script execution enabled** to **Yes**.
3. Check **Permit file read operations**.
4. Check **Permit file write operations**.
5. Click **OK**.

### 2. Install the Single-File Add-on
1. Download [`versions/jumper-v1.0.5.addon.mm`](versions/jumper-v1.0.5.addon.mm) from this repository.
2. Open `jumper-v1.0.5.addon.mm` in Freeplane (**File → Open map...** or double-click).
3. Follow the installation prompts (the default keyboard shortcut is `Ctrl+Shift+J`, or choose your own).
4. **Restart Freeplane.**

*(If you already have an older version of Jumper installed, installing `jumper-v1.0.5.addon.mm` upgrades it cleanly and preserves your existing `lilive_jumper.json` settings.)*

---

## Usage

- Press **`Ctrl+Shift+J`** (or **Edit → Find → Jumper**) to open Jumper.
- Type one or more search terms (order-independent by default; supports transversal branch search, regex, case sensitivity, prefix matching, and searching details/notes/attributes).
- Use **Up / Down** (or **Page Up / Page Down**) to pick a result, **Enter** to jump to it, **Esc** to cancel, **Tab** to toggle the options panel, and **Alt+Up / Alt+Down** for search history.
- Click the **?** icon inside Jumper for the complete keyboard shortcut reference.

---

## Building & Verifying from Source

No separate JDK or Gradle installation is required on Windows — the included PowerShell scripts use Freeplane's bundled JDK and Groovy runtime (`C:\Program Files\Freeplane` by default; pass `-FreeplaneDir` if installed elsewhere):

```powershell
# Compile Java + Groovy (Java 8 bytecode) and package lib/jumper.jar
.\build_jar.ps1

# Build lib/jumper.jar AND package the standalone versions/jumper-v1.0.5.addon.mm
.\package_addon.ps1

# Run full verification & parity test suite against lib/jumper.jar
.\benchmark\run_verify.ps1
```

Gradle (`build.gradle`) is also updated to compile both `src/main/java` and `src/main/groovy` into `lib/jumper.jar`.

---

## Credits

- Original add-on and design by **lilive** ([lilive/Freeplane-Jumper](https://github.com/lilive/Freeplane-Jumper)).
- Built for [Freeplane](https://www.freeplane.org/) — thank you to the Freeplane developers and community.
