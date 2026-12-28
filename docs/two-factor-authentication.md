# Two-factor sign-in

Mesh Agent can approve a MeshCentral login. The server sends a push notification, the app shows a code, and the user accepts or rejects it.

The app doesn't create one-time passwords. The code is there to compare with the one on the MeshCentral login page.

## What you need

- The device is paired with the server.
- The server is set up to send push notifications to the app.
- Google Play services is available on the device, because the messages arrive through Firebase Cloud Messaging.
- Notifications are allowed. If they are off, the app menu shows **Enable Push Authentication**.

## How it works

1. Someone logs in to MeshCentral and chooses push approval.
2. The server sends a push message with a `2fa://` address.
3. The app checks that the message belongs to its paired server, and connects if it isn't connected.
4. The app shows the code with **Accept** and **Reject**. The user has 60 seconds.
5. The answer goes back over the signed-in control channel, not through Firebase.

Accept only if the code matches the one on the login page. Reject any login you don't recognize.

## Registering the device

The app gets a token from Firebase and sends it to the server after signing in:

```json
{
  "action": "coreinfo",
  "value": "Android Agent v<version>",
  "caps": 13,
  "pmt": "<Firebase token>"
}
```

If Firebase changes the token, the app sends the new one straight away, or when it next connects.

## Checking a message

| Field | Purpose |
| --- | --- |
| `shash` | The start of the server's certificate hash, at least 12 characters |
| `url` | The request, starting with `2fa://` |

A message is ignored if the app isn't paired, or if `shash` is too short or doesn't match the start of the hash in the pairing link.

The code comes from the `code` part of the address, which is Base64 text. If it's missing, the app shows `000000`. The app returns the full address unchanged with its answer:

```json
{
  "action": "2faauth",
  "url": "<the original 2fa:// address>",
  "approved": true
}
```

`approved` is `false` for Reject.

## Where the request appears

- **App open on its home screen:** the approval screen opens once the app is connected.
- **App open on another screen:** the request waits until the user returns to the home screen.
- **App not open:** a notification appears. Tapping it opens the request.

## Timeouts and dropped connections

- After 60 seconds the screen closes without an answer, and the request is dropped. Going back does the same.
- If the connection drops while the screen is open, the screen closes and comes back after reconnecting.
- Only one request is kept. A newer one replaces it, but the buttons always answer the request on screen.
- Requests are kept in memory only, so they are lost if Android ends the app.

The 60 seconds is only a limit for the screen. The server decides how long a request stays valid.

## Security notes

- The app doesn't ask for a fingerprint or PIN before Accept. Use a screen lock on any device that approves logins.
- The push message isn't signed by the app or server code. The app relies on Firebase and the hash check, and sends the answer only to the server it has verified.

## Source files

`MeshFirebaseMessagingService.kt`, `MainActivity.kt`, `MainFragment.kt`, `AuthFragment.kt` and `MeshAgent.kt`.
