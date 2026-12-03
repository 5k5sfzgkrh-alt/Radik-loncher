# Radik 0.4.1 — weather and Safari file upload

- Weather now uses Open-Meteo current conditions directly. The previous recursive ProjectEOL value search is no longer on the active path, avoiding accidental selection of a nested or unrelated temperature field.
- The Safari file manager can upload one or more files from the iPhone into the currently open folder in TV shared storage.
- Uploads use sequential bounded chunks, reject path traversal and unsafe names, refuse to overwrite existing files, and are limited to 100 MiB per file.
- The APK-transfer tab and its remote endpoints were removed from the Safari remote UI.
- File mutations/uploads remain restricted to /storage/emulated/0. System and vendor paths are not writable.
- This change is on a separate branch; stable main is untouched.

## Device verification still required

1. Confirm the weather city and compare the displayed current temperature with Open-Meteo.
2. Upload a small text file and a larger APK or video from iPhone Safari.
3. Confirm the file appears in the current folder and can be downloaded/opened from the TV.
4. Confirm existing files are not overwritten and uploads outside shared storage are rejected.
5. Confirm the remote has no APK tab.
