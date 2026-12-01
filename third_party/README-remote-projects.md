# Upstream remote projects

- myRemote (IlyasKhallouki/myRemote): SwiftUI iPhone client implementing Android TV Remote Protocol. It is not a Safari web client and is not built into the Android APK. Kept as a protocol/reference project only; Radik's user interface remains the local Safari web page. The current Android app only probes TV ports 6466/6467; TLS pairing and protocol command transport are not implemented yet.
- adb-remote (joonshakya/adb-remote): Android ADB Remote source, GPL-3.0. The input helper sources adapted into the Radik APK are under light-tv-launcher/app/src/main/java/local/adbremote/. Preserve GPL-3.0, upstream attribution, and corresponding source when distributing.

No native iOS app is part of Radik. Safari is the only iPhone client.
