# Development

Changes to this tool have to be permitted by the current Light SDK. The portal compiles `tool/` against a clean [lightphone/light-sdk](https://github.com/lightphone/light-sdk) at `upstream/main`. `sdkVersion` in [`gradle.properties`](gradle.properties) is that SDK. Edits under `sdk/` in this checkout are not part of a portal build, so they cannot be what makes a feature work.

`scripts/sideload.sh` compiles against this checkout and will hide that mistake. `scripts/store-build-check.sh` copies the tool onto `upstream/main` and is the check that matches the portal.

## Checks before a change

1. The call already exists on `upstream/main`. Read the SDK the portal will use, not a local edit under `sdk/`.
2. A new permission is on `LightToolPolicy.ALLOWED_PERMISSIONS` in [`plugin/src/main/kotlin/com/thelightphone/plugin/LightToolMetadata.kt`](plugin/src/main/kotlin/com/thelightphone/plugin/LightToolMetadata.kt). The build rejects anything else. Declare it in [`tool/lighttool.toml`](tool/lighttool.toml) and request it at runtime with `checkPermission` / `rememberPermissionRequestLauncher`.
3. The permission has an SDK API the tool is allowed to call. Listing a permission does not open the Android API behind it. The tool plugin blocks `android.content.Context`, `LocalContext`, `LocalLifecycleOwner`, `contentResolver`, `startActivity`, and dependencies that are not on its allowlist. CameraX is one of those.
4. `scripts/store-build-check.sh` succeeds. Fix the tool until it does. Do not satisfy the check by changing the SDK in this checkout.

When the SDK later allows something this tool needs, merge that SDK onto `main` first, then implement the tool against the merged API and run the store check again.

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
