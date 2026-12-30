# TV Drop

An Android TV app that receives files from an iPhone over Wi-Fi. Press **Start receiving** on the TV,
scan the QR code with the iPhone camera, and send files from the page that opens. Nothing to install on the phone.

- Files are saved on the TV in `Download/TV Drop`.
- The PIN keeps other people on the same network out. The QR code contains it.
- The TV keeps receiving while you use other apps, until you press **Stop receiving**.
- The connection is plain HTTP, so use it on a network you trust.

## Install

The latest version is always at this address, which also works in the Downloader app on the TV:

    https://github.com/isochromic/tv-drop/releases/latest/download/TV-Drop.apk

Needs Android 6 or later. New versions install over old ones and keep your files.

## Build

Needs JDK 17+ and the Android SDK (platform 35).

    ./gradlew :app:testDebugUnitTest     # also saves pictures of the TV screen to app/build/screens
    ./gradlew :app:assembleRelease       # app/build/outputs/apk/release/app-release.apk

To sign with your own key, add `keystore.properties` next to this file (`storeFile`, `storePassword`,
`keyAlias`, `keyPassword`). Updates only install over a version signed with the same key.

## Code

- `WebServer.kt`: the HTTP server, PIN check and API
- `FileStore.kt`: the folder of received files
- `ReceiverService.kt`: keeps the server running in the background
- `MainActivity.kt`: the TV screen
- `assets/index.html`: the phone page
