# Development

Changes to this tool have to be permitted by the current Light SDK. The portal compiles `tool/` against a clean [lightphone/light-sdk](https://github.com/lightphone/light-sdk) at `upstream/main`. `sdkVersion` in [`gradle.properties`](gradle.properties) is that SDK. Edits under `sdk/` in this checkout are not part of a portal build, so they cannot be what makes a feature work.

`scripts/sideload.sh` compiles against this checkout and will hide that mistake. `scripts/store-build-check.sh` copies the tool onto `upstream/main` and is the check that matches the portal.

## Keep current with the published Light SDK

Before feature work that depends on SDK behaviour, and when Light publishes a newer SDK the tool should use:

1. Read the latest published release of [lightphone/light-sdk](https://github.com/lightphone/light-sdk) (tag and `main`).
2. Bump `sdkVersion` in [`gradle.properties`](gradle.properties) to that published version when this tool should build against it.
3. Adjust `tool/` for any breaking changes. Vendored `sdk/` is reference only for local sideloads; a portal build does not ship local SDK edits.
4. Confirm with `scripts/store-build-check.sh` against that SDK commit.

Do not leave `sdkVersion` behind a published SDK this tool needs, and do not treat a local `sdk/` patch as the feature.

## Reject work the Light SDK does not support

If the published SDK has no API for a behaviour, do not implement it with a phone-only workaround. Wait until the published SDK adds the API, merge that SDK, then implement in `tool/`.

Examples:

| Wanted behaviour | In scope? | Why |
| --- | --- | --- |
| Enlarged message photos in colour | **No** until Light SDK issue [190](https://github.com/lightphone/light-sdk/issues/190) ships a tool color API | LightOS greyscale is the accessibility daltonizer. Do not clear it with `WRITE_SECURE_SETTINGS` / `accessibility_display_daltonizer_*`, and do not invent a vendored-only color helper as the product path. |
| Periodic unread refresh while closed | **Yes** | `LightWork.enqueuePeriodic` (15-minute minimum) is a published SDK API. |
| Near-realtime push of new messages | **No** | Tools have no FCM. UnifiedPush only helps if something pushes to the tool’s endpoint; Zulip’s official mobile push is FCM/APNs, not that path. |

## Checks before a change

1. The call already exists on `upstream/main` (or the published tag `sdkVersion` names). Read the SDK the portal will use, not a local edit under `sdk/`.
2. A new permission is on `LightToolPolicy.ALLOWED_PERMISSIONS` in [`plugin/src/main/kotlin/com/thelightphone/plugin/LightToolMetadata.kt`](plugin/src/main/kotlin/com/thelightphone/plugin/LightToolMetadata.kt). The build rejects anything else. Declare it in [`tool/lighttool.toml`](tool/lighttool.toml) and request it at runtime with `checkPermission` / `rememberPermissionRequestLauncher`.
3. The permission has an SDK API the tool is allowed to call. Listing a permission does not open the Android API behind it. The tool plugin blocks `android.content.Context`, `LocalContext`, `LocalLifecycleOwner`, `contentResolver`, `startActivity`, and dependencies that are not on its allowlist. CameraX is one of those.
4. `scripts/store-build-check.sh` succeeds. Fix the tool until it does. Do not satisfy the check by changing the SDK in this checkout.
5. The change is not blocked by **Reject work the Light SDK does not support** above.

When the SDK later allows something this tool needs, merge that SDK onto `main` first, then implement the tool against the merged API and run the store check again.

## Phone-test draft APKs

Day-to-day phone installs use plain `./gradlew :tool:assembleRelease` with the SDK dev key. Do not pass `-DlightSdk.unsigned=true` for those APKs (that strips certificates). Do not jarsign, zipalign, or apksigner after the build. Do not upload the `.idsig` sidecar.

Before treating a GitHub draft as publishable, run [`scripts/verify-phone-test-apk.sh`](scripts/verify-phone-test-apk.sh) on the local APK, upload the draft, re-download the asset, and run the script again with `--against` the download. A passing check means the bytes are a complete signed APK that match what was uploaded. It does not prove the phone will stage that file: `INSTALL_PARSE_FAILED_NOT_APK` on v26 and v28 still happened when the hosted asset matched local.

## Future: take a photo while composing

Compose can attach a photo that is already in the album (`READ_MEDIA_IMAGES`, `lightContext.media.loadImages` / `readItem`). That is what the published SDK allows.

The phone tool also offers taking a photo from the circle-plus button. The picture should be saved to the album and attached to the message being composed. Do not build that until the published SDK provides both pieces:

- a capture UI the tool may call, after `android.permission.CAMERA` is granted
- a way to write the JPEG into the camera album and get back a `LightMedia` image

`CAMERA` is already on the permission allowlist. There is still no capture or album-save API on `upstream/main`. The QR scanner uses the camera inside the SDK and does not return a photo. Re-check the four items above when those APIs appear, then update the data-disclosure copy so it says a taken photo is saved on the phone and uploaded only when the message is sent.

## Future: further permissions

Treat every extra permission as SDK work until the checks above pass. Candidates, and what to look for on `upstream/main` before declaring them:

| Permission | Already allowlisted | Waiting on an SDK API for |
| --- | --- | --- |
| `android.permission.CAMERA` | yes | taking a photo, not only scanning a code |
| `android.permission.READ_MEDIA_VIDEO` | yes | attaching a video the way photos are attached |
| `android.permission.RECORD_AUDIO` | yes | a voice note on a message |
| `android.permission.READ_CONTACTS` | yes | picking a person from the phone's contacts |
| `android.permission.ACCESS_FINE_LOCATION` | yes | attaching a location |
| `android.permission.NFC` | yes | reading a tag |

A permission that is not in that allowlist is not available. It has to be added to the Light SDK before this tool can declare it.
