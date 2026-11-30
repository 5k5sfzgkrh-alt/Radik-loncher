# Third-party notices

## Wishi Files

- Project: https://github.com/wishissue/WishiFiles
- Copyright: Wishi Files contributors
- License: GNU General Public License v3.0 (GPL-3.0)
- Source snapshot: upstream source files stored in `third_party/WishiFiles/src/org/wishy/files/`
- Full license text: `third_party/WishiFiles/LICENSE`
- Upstream README: `third_party/WishiFiles/README.md`

The Wishi Files source is retained as the starting point/reference for the integrated Radik file browser. The Radik TV implementation is being adapted for low-memory Android TV and will not compile the unmodified upstream Android application as a separate app.

Changes planned for the integrated browser:
- no automatic thumbnails or recursive folder-size calculation;
- one bounded background directory-read task;
- capped directory entries and bounded output buffers;
- read-only system/partition view by default;
- explicit ROOT access to mounted paths and block-device name directories;
- no automatic remount, write, delete, rename, or partition operations.

Personal-use builds are not distributed. If a binary or modified source is later shared, GPL-3.0 obligations must be followed.


## ADB Remote Android helper

- Project: https://github.com/joonshakya/adb-remote
- Source commit: `7e8e7130a01599795d5de73c7d3e7e6948dc7978`
- License: GPL-3.0; full text is in the repository root `LICENSE`.
- Adapted files: `light-tv-launcher/app/src/main/java/local/adbremote/helper/Main.java` and `InputServer.java`.
- Changes are marked in each source file header. The service uses this helper for low-latency key, text and touch injection. Additional ADB Remote modules are not included automatically.

## myRemote protocol reference

- Project: https://github.com/IlyasKhallouki/myRemote
- Reviewed commit: `3a6f89878d2389a91cb9c5b334d4e3fac4d6e4a2`
- The user reports explicit author permission for use. The iOS app itself is not copied or built. The Android TV Remote Protocol compatibility probe is documented in `docs/REMOTE-INTEGRATION.md`.
- The reviewed upstream commit had no LICENSE file; preserve any specific author-provided conditions and attribution separately.
