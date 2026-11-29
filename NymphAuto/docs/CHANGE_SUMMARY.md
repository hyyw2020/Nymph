# Change / Diff Summary — Scene Workbench rewrite (v3.3.0)

## Intent

Replace the fragmented Scene Workbench UI with a single unified canvas editor that satisfies the four user requirements (full-res scenes, multi-pointer with ranges & actions, multi-feature boxes with gating, AI-primary feature reasoning + live threshold feedback).

## Added

- Complete data model (`SceneDocument`, `ScenePointer`, `FeatureBox`, `MatchPolicy`, `AiDescriptor`, live snapshot types).
- `ScenePipelineAdapter` — thin reuse layer over ScreenSource / AiDetector / GestureEngine; OCR/template marked auxiliary.
- Compose `SceneWorkbenchScreen` + `SceneCanvas` + contextual `InspectorPanel`.
- `SceneWorkbenchViewModel` with off-main-thread live evaluation and selection state.
- `SceneWorkbenchActivity` entry (full-res decode, no downsampling).
- Manifest registration, minimal resources, root Gradle files, MIGRATION.md, ASSUMPTIONS.md.

## Modified

- `AndroidManifest.xml`: registered `SceneWorkbenchActivity`.
- `app/build.gradle.kts`: ensured Compose + lifecycle + serialization dependencies.

## Unchanged (reused)

- Engine package (AiDetector, ScreenSource, SceneFrame, GestureEngine, AutoClickService, Ocr*, NodeFinder, …).
- FloatingEditorService (large existing file).
- Runner / recorder / QuickJS / native sources.

## Known limitations (documented in ASSUMPTIONS.md)

- Public v3.2.5 zip lacks full UI tree → stubs for MainActivity, RunnerService, RecordingService, Log/Crash activities.
- `structuralScore` is a development stand-in until AiDetector feature-match API is wired; live slider feedback still functions.
- Persistence / ScriptStore integration left as TODO at the Activity save boundary.
