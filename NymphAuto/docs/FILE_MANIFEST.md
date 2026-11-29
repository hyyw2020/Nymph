# File Manifest — NymphSceneWorkbench-v3.3.0-source

## New / rewritten (Scene Workbench core)

- `NymphAuto/app/src/main/java/dev/nymph/auto/model/SceneWorkbenchModels.kt`
- `NymphAuto/app/src/main/java/dev/nymph/auto/adapter/ScenePipelineAdapter.kt`
- `NymphAuto/app/src/main/java/dev/nymph/auto/ui/sceneworkbench/SceneWorkbenchViewModel.kt`
- `NymphAuto/app/src/main/java/dev/nymph/auto/ui/sceneworkbench/SceneWorkbenchScreen.kt`
- `NymphAuto/app/src/main/java/dev/nymph/auto/ui/sceneworkbench/SceneWorkbenchActivity.kt`

## Stubs (missing from v3.2.5 public zip)

- `NymphAuto/app/src/main/java/dev/nymph/auto/ui/MainActivity.kt`
- `NymphAuto/app/src/main/java/dev/nymph/auto/ui/LogActivity.kt`
- `NymphAuto/app/src/main/java/dev/nymph/auto/ui/CrashReportActivity.kt`
- `NymphAuto/app/src/main/java/dev/nymph/auto/service/RunnerService.kt`
- `NymphAuto/app/src/main/java/dev/nymph/auto/service/RecordingService.kt`

## Resources (minimal)

- `NymphAuto/app/src/main/res/values/strings.xml`
- `NymphAuto/app/src/main/res/values/themes.xml`
- `NymphAuto/app/src/main/res/xml/accessibility_service_config.xml`
- `NymphAuto/app/src/main/res/xml/method.xml`
- `NymphAuto/app/src/main/res/xml/file_paths.xml`
- `NymphAuto/app/src/main/res/drawable/ic_launcher.xml`

## Build / docs

- `NymphAuto/settings.gradle.kts`
- `NymphAuto/build.gradle.kts`
- `NymphAuto/gradle.properties`
- `NymphAuto/app/build.gradle.kts` (deps appended)
- `NymphAuto/app/src/main/AndroidManifest.xml` (SceneWorkbenchActivity registered)
- `NymphAuto/MIGRATION.md`
- `NymphAuto/ASSUMPTIONS.md`
- `FILE_MANIFEST.md` (this file)
- `CHANGE_SUMMARY.md`

## Carried from v3.2.5 (engine reuse)

- All files under `engine/`, `runner/`, `recorder/`, `service/FloatingEditorService.kt`, `NymphApp.kt`, cpp/, assets/models/, etc.
