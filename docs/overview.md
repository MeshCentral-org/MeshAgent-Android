# Overview

This page describes how Mesh Agent for Android works and how its code is organized.

## Project

| Item | Value |
| --- | --- |
| Application ID | `com.thedevryan.meshagent` |
| Kotlin namespace | `com.meshcentral.agent` |
| Android versions | 7.0 (API 24) or later, built for Android 16 (API 36) |
| Language | Kotlin, with XML layouts |
| Languages in the app | English and German |
| Android Gradle Plugin | 8.9.1 |
| Gradle | 8.11.1 |
| Kotlin | 1.9.10 |

The current version is in [`app/build.gradle`](https://github.com/MeshCentral-org/MeshAgent-AndroidSource/blob/main/app/build.gradle). The application ID and the namespace are different on purpose. Firebase and Google Play use the application ID.

## Main parts

| Part | File | What it does |
| --- | --- | --- |
| Controller | `AgentController.kt` | Settings, connecting, reconnecting, approvals and screen sharing. Works without an open screen. |
| Control channel | `MeshAgent.kt` | The signed-in connection to the server |
| Sessions | `MeshTunnel.kt` | One connection for each screen, files or download session |
| Background connection | `AgentConnectionService.kt`, `StartupReceiver.kt`, `WakeAlarm.kt` | Keeps the app connected, and starts it after a restart or update |
| Screen sharing | `ScreenCaptureService.kt`, `ScreenshotCapture.kt`, `DesktopFrameEncoder.kt` | Captures the screen and sends what changed |
| Remote input | `RemoteTouchService.kt`, `RemoteKeyboard.kt`, `DesktopNavigation.kt` | Taps, typing and buttons, through Android's accessibility service |
| Files | `MeshTunnel.kt`, `UploadStorage.kt` | Listing, uploads, downloads and deletion |
| Push messages | `MeshFirebaseMessagingService.kt` | Sign-in requests, messages and a few commands |
| Notifications | `AgentNotifications.kt` | Requests, active sessions, chat and setup reminders |
| Identity | `AgentIdentity.kt` | The device's key and certificate |
| Managed settings | `ManagedConfiguration.kt` | Settings from an MDM |
| Screens | `MainActivity.kt` and the `Fragment` files | Home, QR scanner, settings, sign-in approval, web page and about |

## Connecting

1. The user supplies a pairing link by QR code, `mc://` link or by hand, or an MDM sets it.
2. The app loads its identity from Android Keystore, or creates one.
3. The app and server check each other. See [Tunnel authentication](tunnel-authentication.md).
4. The app reports its version, device details, network and battery, then waits for requests.

While connected, the app sends a small message every minute so the connection isn't closed as idle.

If the connection is lost and **Automatic Connection** is on, the app tries again after 10 seconds. The wait doubles after each failure, up to 5 minutes. It tries straight away when a network comes back. Android can delay this on a sleeping device, so battery optimization should be off for devices that must stay reachable.

With **Launch on startup** or unattended access, the app also reconnects after a restart or app update. A manual **Disconnect** stays in effect until someone connects again.

## Sessions

| Session | What it does |
| --- | --- |
| Screen | See [Remote desktop](remote-desktop.md) |
| Files | Lists, uploads and deletes files, and opens them in MeshCentral's editor |
| Download | Sends one file to the operator |

### Files

MeshCentral shows four folders: `Sdcard`, `Images`, `Audio` and `Videos`.

- Android decides which files the app can see. On newer versions, files made by other apps may be missing from `Sdcard`.
- On Android 10 and later, uploads go into standard folders such as Download, Documents, Pictures, Movies or Music.
- `Images`, `Audio` and `Videos` accept only their own kind of file.
- Deleting a file that belongs to another app may need approval on the device.
- A build made with `-PmeshAllFilesAccess=true` can ask for access to all shared files. Google Play restricts that permission, so the normal build doesn't include it.

### Chat and links

When an operator starts a chat, the server sends a link and the app opens it in the browser. Custom chat buttons work the same way. If Mesh Agent is in the background, it usually shows a notification to tap instead. With the accessibility service on and the device in use, the link opens straight away. Only `http` and `https` links are accepted.

### Push messages

Messages arrive through Firebase Cloud Messaging and must match the paired server. They can carry a [sign-in request](two-factor-authentication.md), a notification, one of the commands `flash`, `netinfo`, `sysinfo` and `vibrate`, or a request to connect again.

An operator can use **Wake-up** in MeshCentral when the device is offline:

- With Automatic Connection on, Mesh Agent connects again by itself.
- If the user disconnected, or Automatic Connection is off, it shows a notification. Tapping it connects.
- Some servers can only send messages with a notification. If the app is in the background, Android shows it and the user has to tap it.
- It can't reach a device that is switched off, has no internet, or where the app was force stopped.

### Console commands

Available from the device's **Console** tab in MeshCentral:

- **On screen:** `alert`, `toast`, `openurl`, `openbrowser`, `uiclose`, `uistate`
- **Device:** `dial`, `flash`, `vibrate`
- **Information:** `battery`, `netinfo`, `storageinfo`, `sysinfo`
- **Agent:** `kvmstart`, `kvmstop`, `serverlog`, `help`

Some of them need Mesh Agent to be open on the device.

## Settings

| Setting | Default | What it does |
| --- | --- | --- |
| Automatic Connection | Off | Connects and reconnects by itself |
| Automatic file access | Off | Allows file requests without asking |
| Launch on startup | Off | Connects after a restart |
| Allow remote touch | Off | Lets operators tap, swipe and type |
| Unattended access | Off | Allows sessions with nobody at the device |
| Show active sessions | On | Shows a notification while someone is connected |

A server that requires approval still gets it, even with automatic file or unattended access.

## Managed configuration

An MDM can set these. A setting that is managed is locked in the app.

| Key | Type | What it does |
| --- | --- | --- |
| `ConnectionString` | Text | Pairing link. The user can't change the server. |
| `DeviceName` | Text | Name shown in MeshCentral, up to 64 characters |
| `AutoConnect` | True or false | Automatic Connection |
| `LaunchOnStartup` | True or false | Launch on startup |
| `AllowDisconnect` | True or false | False removes the Disconnect option |
| `AllowScreenSessions` | True or false | False blocks screen sharing |
| `AllowFileSessions` | True or false | False blocks file sessions |
| `AllowRemoteControl` | True or false | Allow remote touch |
| `AllowUnattendedAccess` | True or false | Unattended access |
| `AutoAcceptSessions` | True or false | Automatic file access |
| `ShowActiveSessions` | True or false | Show active sessions |
| `ShowScreenSharingGuideOnLaunch` | True or false | Shows the screen sharing guide when the app opens |

For unattended devices, set `ConnectionString`, `AutoConnect`, `AllowRemoteControl` and `AllowUnattendedAccess` together. The accessibility service usually still has to be turned on at the device.

See the [example configuration](managed-configuration-example.xml).

A build made with `-PmeshEnterpriseEnforced=true` locks automatic connection, remote touch and unattended access on, and removes Disconnect.

## Permissions

| Permission | Why |
| --- | --- |
| Internet and network state | Connect to the server and notice when a network returns |
| Camera | Scan the pairing QR code, and the `flash` command |
| Notifications | Requests, active sessions and sign-in approval |
| Photos, videos, audio and storage | File sessions |
| Foreground services | Stay connected and share the screen in the background |
| Start after restart | Launch on startup and unattended access |
| Wake lock and turn screen on | Stay connected, and wake the screen for a session |
| Ignore battery optimization | Ask to stay reachable while the device sleeps |
| Vibrate | The `vibrate` command |

The accessibility service is separate. The user turns it on in Android's settings. It is used for remote touch and typing, and to capture the screen without a prompt on Android 11 or later. During a session it can read on-screen controls and the selected text field.

The advertising ID permission is removed from the app.

## What is stored on the device

- The device's key and certificate, in Android Keystore. A device with a broken Keystore keeps them in the app's private storage.
- The pairing link, the device name and the settings, in the app's private storage.

There is no database. Requests and sessions are kept in memory only.

## Building and testing

You need JDK 17 or later and the Android SDK (API 36).

```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

Unit tests are in the `tests` folder. They cover pairing links, session rights and approval, input, uploads, picture updates and chat links. Connecting, screen sharing and files also need testing on a real device with a MeshCentral server.

See [Creating a release](releasing.md) for signing and publishing.

## Before changing the code

- **Certificate checks** look unusual because servers often use self-signed certificates. Read [Tunnel authentication](tunnel-authentication.md) first.
- **Approval** is decided in one place for each session. New session types must go through it too.
- **Shared state**, such as the current agent and server link, is held in global variables. Consider what happens when Android ends or restarts the app.
- **Release builds** are shrunk. Code found by name at run time may need a rule in `proguard-rules.pro`.
- **Background limits and file access** differ between Android versions and phone makers, so test more than one.
