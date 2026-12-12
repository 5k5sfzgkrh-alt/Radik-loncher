# Radik 1.0 Spatial

Port of the iOS 20 Spatial TV visual system onto the Radik 0.6.9 codebase.

- Spatial deep-blue gradient wallpaper, glass surfaces, rounded panels and bright focus rings.
- Existing Radik functions are retained: app index and favourites, weather, native file manager, settings, Assistent, terminal, screen mirroring and the persistent remote service.
- The Chrome web remote receives the same glass/Spatial design without changing its command handlers or endpoints.
- The QR pairing screen opens Chrome on iPhone using googlechrome:// (HTTP) or googlechromes:// (HTTPS).

Compatibility:
- Package: com.radik.ios.tv
- Version code: 45
- Version name: Radik 1.0 Spatial
- Existing Radik release signing certificate is still verified by CI.
- Debug build remains isolated with the .assisdev applicationId suffix.
- CI does not replace physical-TV testing.
