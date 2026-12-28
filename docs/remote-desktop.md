# Remote desktop

Mesh Agent can share the device's screen with a MeshCentral operator. With remote touch set up, the operator can also tap, swipe, type and press Android's navigation buttons.

The app doesn't need root. It uses features Android gives to ordinary apps, so some [limits](#androids-limits) apply.

## Two ways to share the screen

| | Android screen capture | Accessibility service |
| --- | --- | --- |
| Used when | The accessibility service is off, or someone approves on the device | The service is on and nobody needs to approve on an open screen |
| Android version | 7.0 or later | 11 or later |
| Android's own prompt | Every time sharing starts | None |
| Speed | Follows the viewer's frame rate setting | About 1 picture a second on Android 11, about 3 after that |

If neither is possible, for example an unattended Android 9 device, the operator sees a message and the device shows a notification asking someone to open Mesh Agent.

## Approval

Without unattended access, every session has to be approved on the device.

1. The operator opens the desktop in MeshCentral.
2. The device shows the request in Mesh Agent, or as a notification if the app isn't open.
3. Android asks what may be captured.
4. If remote touch is available, the app asks **Allow remote touch?** The user can choose **View only**.

If sharing is already running, or the accessibility service can start it from the notification, there is one prompt that says whether it includes control.

A request that isn't answered expires after 30 seconds, unless the server sets another time. The server can choose to accept instead when time runs out, but only on a device already set to allow sessions by itself.

The user can stop at any time with **Stop Screen Sharing** in Mesh Agent, from the notification, or with Android's own controls.

## Remote touch and typing

To allow control:

1. Turn on **Allow remote touch** in Settings.
2. Turn on the Mesh Agent accessibility service in Android's settings. The app takes you there.
3. The operator's MeshCentral account must have full remote control rights. View-only and limited-input rights stay view only.

If something is missing, the viewer says why the session is view only.

| Operator does | Device does |
| --- | --- |
| Left click or drag | Tap, long press or swipe |
| Right click | Back |
| Middle click | Home |
| Scroll wheel | Scrolls the page or list under the pointer |
| Types | Types into the selected text field |
| Enter, Tab, arrows, Backspace, Delete | The same keys |
| Ctrl+A, C, V, X | Select all, copy, paste, cut |

MeshCentral viewers that offer Android buttons can also open recent apps, all apps, notifications, quick settings and the power menu, and lock the screen (Android 9 or later).

Remote input pauses while the device is showing a request, so an operator can't approve their own request.

### Clipboard

An operator with control can read or replace the clipboard. If the session was approved by a person, the app asks for each clipboard request, and Mesh Agent must be open. In unattended sessions it doesn't ask. Since Android 10, an app can read the clipboard only while it is open, so reading usually works only with Mesh Agent on screen.

## Unattended access

Unattended access lets operators view and control the device, and manage its files, with nobody there. It is off by default, and the app explains it before turning it on.

Turning it on also turns on **Automatic Connection** and **Allow remote touch**. **Unattended access setup** in Settings then lists what is left:

- the Mesh Agent accessibility service
- battery optimization turned off for Mesh Agent
- notifications allowed

Some Samsung phones have their own list of sleeping apps. If the setting **Samsung sleeping apps** appears, use it to add Mesh Agent to the apps that never sleep.

Good to know:

- If the server requires approval, the device still asks.
- After a restart, a device with a screen lock must be unlocked once before the app can start.
- Android turns the accessibility service off if the app is force stopped or reinstalled. The app shows a notification asking to turn it back on.
- Turning unattended access off ends the sessions that relied on it.

### The lock screen

With unattended access on, an operator can unlock the device if they know the PIN or password. Android leaves the PIN pad out of the picture, so:

1. Swipe up.
2. Type the PIN or password on the keyboard.
3. Press Enter.

The app can't remove a lock, read the PIN or unlock with a fingerprint. Without unattended access, remote typing and the navigation buttons don't work on the lock screen.

## How the picture is sent

1. The app takes the newest picture and skips any it couldn't send in time.
2. It scales the picture to the size the viewer asked for.
3. It splits the picture into 64 by 64 pixel tiles and compares each with the last one sent.
4. It sends only the areas that changed. If 85% or more changed, it sends the whole picture.

Pictures are sent as JPEG, or as PNG if the viewer asks for it. A viewer asking for WebP gets JPEG, because WebP takes about ten times longer to compress.

When the connection is slow, large changes are sent at lower quality, then sharpened when the screen settles. This keeps the picture close to live.

When the device rotates, the viewer gets the new size. Several operators can watch at once, and they all get the same picture.

During a session the app wakes the screen and keeps it on for a minute after each remote action. A sleeping screen would be black and ignore touches.

## Android's limits

- **Protected screens are black.** Banking apps, password managers, video services and some system screens block capture. The app can't change that.
- **No sound.** The device's audio and microphone aren't shared.
- **One finger only.** Pinch and other multi-finger gestures aren't supported.
- **Some apps ignore remote touch.** An app can refuse input that comes from an accessibility service.
- **No remote shell.** MeshCentral's Terminal isn't supported.
- **It isn't video.** The app sends pictures, which suits support work but not watching video.
- **It uses power.** Capturing, comparing and sending pictures costs battery and data while a session is open.

## Summary

| Feature | Supported |
| --- | --- |
| View the screen | Yes, after approval or with unattended access |
| Tap, swipe, scroll and type | Yes, with remote touch and the accessibility service |
| Several viewers | Yes |
| Rotation, quality and scaling | Yes |
| View with nobody at the device | Android 11 or later, with unattended access |
| Reconnect after a restart | Yes, once the device has been unlocked |
| Type on the lock screen | With unattended access |
| Protected screens | No |
| Sound | No |

## Source files

`MeshTunnel.kt`, `AgentController.kt`, `ScreenCaptureService.kt`, `ScreenshotCapture.kt`, `DesktopFrameEncoder.kt`, `RemoteTouchService.kt`, `RemoteKeyboard.kt` and `DesktopNavigation.kt`.
