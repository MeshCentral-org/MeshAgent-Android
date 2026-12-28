# Mesh Agent for Android

Mesh Agent connects an Android phone or tablet to your own [MeshCentral](https://github.com/MeshCentral-org/MeshCentral) server, so you can support it remotely. You can view and control the screen, transfer files, chat, check device details and approve MeshCentral sign-ins.

It is a native Android app, separate from the agent used on Windows, Linux, macOS and FreeBSD.

## Get Mesh Agent

- [Install it from Google Play](https://play.google.com/store/apps/details?id=com.thedevryan.meshagent)
- [View the source code](https://github.com/MeshCentral-org/MeshAgent-AndroidSource)

You need Android 7.0 or later and a MeshCentral server the device can reach. Unattended screen access needs Android 11 or later.

To pair a device, scan the QR code from MeshCentral, open an `mc://` pairing link, or enter the link by hand. The [README](https://github.com/MeshCentral-org/MeshAgent-AndroidSource#getting-started) has the steps.

## What it can do

- Share the screen, with remote touch, typing and navigation buttons.
- Browse, upload, download and delete files that Android lets the app reach.
- Open chat requests from MeshCentral.
- Approve or reject MeshCentral two-factor sign-ins.
- Report device, network, storage and battery details, and list installed apps.
- Work with nobody at the device, if unattended access is turned on.
- Take its settings from an MDM.

The device asks before an operator can see the screen or open files, unless unattended access is on. File requests can also be allowed on their own with **Automatic file access**. While someone is connected, a notification can show who it is.

## Documentation

- [Overview](overview.md): how the app is built, its settings, permissions and managed configuration.
- [Remote desktop](remote-desktop.md): screen sharing, remote control, approval, unattended access and Android's limits.
- [Tunnel authentication](tunnel-authentication.md): how the app and server check each other, and how sessions are protected.
- [Two-factor sign-in](two-factor-authentication.md): how push approval works.
- [Creating a release](releasing.md): versions, tags, Google Play and GitHub Actions.

## Links

- [Mesh Agent for Android on GitHub](https://github.com/MeshCentral-org/MeshAgent-AndroidSource)
- [MeshCentral website](https://meshcentral.com)
- [MeshCentral on GitHub](https://github.com/MeshCentral-org/MeshCentral)
- [MeshCentral on Reddit](https://www.reddit.com/r/MeshCentral/)
