# Mesh Agent for Android

Mesh Agent connects an Android phone or tablet to your own [MeshCentral](https://github.com/MeshCentral-org/MeshCentral) server, so you can support it remotely. It is separate from the agent used on Windows, Linux, macOS and FreeBSD.

[Get it on Google Play](https://play.google.com/store/apps/details?id=com.thedevryan.meshagent) · [Documentation](docs/index.md)

## Features

- **Screen sharing**, with remote touch, typing and navigation buttons
- **Files:** browse, upload, download and delete photos, videos and audio
- **Chat:** requests open in the browser, or show a notification when the app is in the background
- **Unattended access** for devices with nobody there to approve
- **Sign-in approval** for MeshCentral two-factor login, if your server sends push notifications
- **Device details**, such as battery, storage and network
- **Managed configuration** for setting devices up with an MDM
- English and German

Nobody can view the screen or open files without approval on the device, unless you turn on unattended access. **Automatic file access** allows file requests only.

## Requirements

- Android 7.0 or later. Unattended screen access needs Android 11 or later.
- A MeshCentral server the device can reach.

## Getting started

1. Install Mesh Agent from the link above and open it. With MeshCentral 1.3.4 or later, you can also use the Google Play button shown when adding a device. On older versions, that button opens a different app.
2. In MeshCentral, open the device group, choose **Add Agent**, then set **Operating System** to **Mobile device** to show the QR code.
3. In the app, tap **Scan QR Code**. You can also use **Manual Setup** to enter the pairing link.
4. Tap **Connect**. The device appears in your device group.

To control the screen as well as see it, turn on **Allow remote touch** in Settings and enable the Mesh Agent accessibility service. The app uses it to read the screen, tap and type during a session, and that content is sent through your MeshCentral server.

To stay connected, turn on **Automatic Connection** and **Launch on startup**, and allow the app to ignore battery optimization.

## Unattended access

Lets an operator view and control the device, and manage its files, with nobody there to approve. It is off by default.

1. Pair the device with your server.
2. In Settings, turn on **Unattended access** and accept the explanation. This also turns on automatic connection and remote touch.
3. Open **Unattended access setup** and complete what is left: the Mesh Agent accessibility service, notifications, and battery optimization.

- Capturing the screen without the Android prompt needs Android 11 or later. Older versions still ask on the device.
- If the server's consent settings require a prompt, the device still asks.
- The agent reconnects by itself after a restart or an app update. If the device has a screen lock, it must be unlocked once after a restart before the agent can start. A manual **Disconnect** stays in effect until someone connects again.
- Android hides the PIN pad and other protected screens, so they appear black. On the lock screen, swipe up, type the PIN or password and press Enter.

Managed devices: see [the example configuration](docs/managed-configuration-example.xml) for every setting. For unattended access, push `ConnectionString`, `AutoConnect`, `AllowRemoteControl` and `AllowUnattendedAccess` together. Also available:

- `ShowActiveSessions` sets whether a notification shows while an operator is connected.
- `AllowDisconnect` set to false removes the user's Disconnect option. Push `ConnectionString` and `AutoConnect` with it, so the pairing and automatic connection are locked too.

## Building

You need JDK 17 or later and the Android SDK (API 36). Open the project in Android Studio, or run:

```bash
./gradlew :app:assembleDebug
```

Build options:

- `-PmeshAllFilesAccess=true` asks for All files access (restricted on Google Play).
- `-PmeshEnterpriseEnforced=true` locks unattended access on.

Release builds are shrunk and obfuscated, so test a release build before publishing.

## Tests

Unit tests are in `tests`. Run them with:

```bash
./gradlew :app:testDebugUnitTest
```

Every pull request is built and tested automatically.

## Contributing

Bug fixes, features and translations are welcome. For anything large, [open an issue](https://github.com/MeshCentral-org/MeshAgent-AndroidSource/issues) first so we can agree on it.

**Please don't open pull requests against `main`.** It only holds released versions. Work for the next release happens in a branch named after its version, such as `1.0.9`.

1. Fork this repository. Untick **Copy the `main` branch only**, so you get the version branches too.
2. Create your own branch from the [newest version branch](https://github.com/MeshCentral-org/MeshAgent-AndroidSource/branches).
3. Make your change. Keep each pull request to one fix or feature.
4. Run the [unit tests](#tests) and try the change on a real device if you can.
5. Open a pull request and set **base** to that same version branch. GitHub picks `main` by default, so check this before you submit.

In the pull request, say what changed, why, and which device and system version you tested on. Add screenshots if the screens look different.

Leave the version number and release notes as they are. They are updated when a release is prepared. Never include signing keys, passwords or pairing links.

If you picked `main` by mistake, use **Edit** next to the pull request title to change the base branch.

## Releases

Pushing a new version to `main` creates a GitHub release, tagged `v<version>-<build>`. Its notes come from `release-notes/<version>.md`.

The APK is attached only if these repository secrets are set: `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD`.

## License

[Apache License 2.0](LICENSE)
