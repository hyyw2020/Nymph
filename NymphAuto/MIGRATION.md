# Migration: Scene Workbench rewrite (v3.2.5 → v3.3.0)

## Schema

- `SceneDocument.schemaVersion` = 2
- New top-level fields: `pointers[]`, `features[]`, `matchPolicy`, `canvasWidthPx`, `canvasHeightPx`, `artworkPath`
- Pointers carry `index` (1-based display ①…), `range`, `actions[]`, `fireMode`
- Features carry `rect` (absolute full-res px), `aiDescriptor` (POINT/LINE/PLANE primary), `threshold`, runtime `livePassFail`
- Match policy: ALL | ANY | AT_LEAST_K

## Persistence

- Full-res artwork is stored as a separate PNG/JPEG under app files; document only holds the path.
- Never store a downsampled bitmap for editing.
- JSON serialization via kotlinx.serialization (RectFSerializable wrapper).

## Integration points

1. **Capture**: call existing ScreenSource / AutoClickService.takeScreenshot path; pass Bitmap + path into `SceneWorkbenchViewModel.setArtwork`.
2. **Floating editor**: FloatingEditorService can launch `SceneWorkbenchActivity` with `EXTRA_ARTWORK_PATH`.
3. **Runtime gating**: before dispatching pointer actions, call `ScenePipelineAdapter.policyAllows` + `buildAllowedPointers`.
4. **Live feedback**: ViewModel schedules `evaluateLive` off main thread (Default dispatcher); results mirrored into feature `livePassFail` for canvas paint.

## Removed / deferred

- Old sequential “pick coordinate then pick feature” wizard is superseded by the unified canvas.
- OCR / classical template remain available as `AiDescriptorKind.AUX_*` only.

## Backward compatibility

- Old scenes that only had single template/OCR conditions can be imported by creating one FeatureBox with AUX_TEMPLATE / AUX_OCR and mapping threshold.
- Pointer lists that were simple ordered taps become ScenePointer entries with FireMode.INDEPENDENT and sequential index.
