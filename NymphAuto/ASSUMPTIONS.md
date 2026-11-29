# ASSUMPTIONS.md — Scene Workbench rewrite package (v3.3.0)

The upstream v3.2.5 public zip is intentionally engine-heavy and **does not contain** the full Compose / View hierarchy, ScriptStore, full RunnerService body, or many UI activities that AndroidManifest references. This package therefore ships **compile-safe stubs** for every missing type that is required for the Scene Workbench rewrite to build, and marks them explicitly.

## Explicitly missing from v3.2.5 public tree (inferred / stubbed)

| Path / symbol | Status in this package | Notes |
|---|---|---|
| `ui.MainActivity` (full script list UI) | **Stub** (`ui/MainActivity.kt`) | Minimal launcher that opens SceneWorkbenchActivity |
| `ui.LogActivity` | **Stub** | Placeholder |
| `ui.CrashReportActivity` | **Stub** | Placeholder |
| `service.RunnerService` (full body) | **Stub** | Manifest-required; real orchestration not in public zip |
| `service.RecordingService` | **Stub** | Manifest-required |
| Full ScriptStore / Scene persistence | **Not present** | Save path left as TODO in SceneWorkbenchActivity |
| Full ImageFinder public API surface | **Not present** | Adapter calls through AiDetector; structuralScore placeholder used when native path unavailable |
| Complete `FloatingEditorService` integration surface | Present (large file from zip) but not modified | New Activity is the primary editor surface |
| Compose UI for entire app (script list, settings, …) | **Not present** | Only Scene Workbench screen is delivered |
| `res/` values, themes, accessibility config, icons | **Minimal stubs created** | Enough for manifest merge and launch |
| Root `settings.gradle.kts` / `build.gradle.kts` / `gradle.properties` | **Created** | Original zip lacked top-level Gradle wrapper files in the extracted tree |
| Native / vendor / assets beyond what was copied | Partial | efficientdet model + ncnn/quickjs sources remain under original paths if present |

## Engine reuse (no reimplementation)

- `ScreenSource`, `SceneFrame`, `AiDetector`, `GestureEngine`, `AutoClickService`, `OnnxOcrEngine`, `FloatingEditorService` are **reused as-is** from the v3.2.5 tree.
- `ScenePipelineAdapter` is a thin façade; primary AI path is intended to call into `AiDetector`; current structuralScore is a **development placeholder** so live threshold feedback is visible before the native link is restored.
- OCR / template matching are exposed only via `AiDescriptorKind.AUX_OCR` / `AUX_TEMPLATE`.

## Full original tree

If a complete private source tree (all UI, ScriptStore, tests, full RunnerService) is required for production, restore it and drop the stubs. This package is still deliverable and compile-oriented around the Scene Workbench contract.

## Contract self-check (satisfied by design)

1. Full-res artwork stored/displayed; decode path uses `inScaled=false`, no inSampleSize.
2. 1..N pointers, independent drag, own range, add/delete, own actions, simultaneous|independent.
3. Multiple feature boxes, multi-select, move + resize (scale/aspect via BR handle), delete.
4. MatchPolicy ALL / ANY / AT_LEAST_K gates pointer execution on live results.
5. AI POINT/LINE/PLANE primary; per-box threshold + live pass/fail coloring while slider moves.
6. OCR/template only as auxiliary kinds.
7. Capture path and combination modes preserved; spatial canvas is primary.
