# Tunnel authentication

This page explains how Mesh Agent and the MeshCentral server check each other, and how remote sessions are protected.

## Two kinds of connection

| Connection | Address | Purpose |
| --- | --- | --- |
| Control channel | `wss://<server>/agent.ashx` | Stays open. Both sides prove who they are. |
| Relay tunnel | `wss://<server>/meshrelay.ashx?...` | Opened for one screen, files or download session. |

A tunnel is only ever requested over the control channel after sign-in, so it relies on the trust set up there.

The code is in `MeshAgent.kt` (control channel) and `MeshTunnel.kt` (tunnels).

## Pairing identity

A device is paired with a link from MeshCentral:

```text
mc://<server>,<server certificate hash>,<device group id>
```

- **Server** is the address the app connects to.
- **Server certificate hash** identifies the server's agent certificate. The app uses it to make sure it reached the right server.
- **Device group id** is the group the device joins.

The app also needs an identity of its own: a 2048-bit RSA key and a self-signed certificate, created in Android Keystore as `meshcentral-agent-identity`. Android lets the app sign with that key but not copy it.

Two cases differ:

- **Older installations** kept the key in the app's private settings. It is moved into Android Keystore and the old copy is removed once the moved key has been tested.
- **Devices with a broken Keystore** keep the key in the app's private settings instead. If a key was already in Android Keystore and can't be read, the app doesn't connect, rather than appearing as a new device.

This identity has nothing to do with the key used to sign the app itself.

## Control channel sign-in

MeshCentral servers often use self-signed certificates, so the app doesn't rely on public certificate authorities or host names. It records the certificate it sees, then checks it during sign-in.

1. **Connect.** The app records the SHA-384 hash of the server's TLS certificate.
2. **App to server (command 1).** The app sends that hash with 48 random bytes, called a nonce.
3. **Server to app (command 1).** The server sends the TLS hash it expects and its own nonce. If the hashes differ, the app stops.
4. **Server to app (command 2).** The server sends its agent certificate and a signature. The app checks that:
   - the certificate matches the hash in the pairing link
   - the signature covers this TLS connection and both nonces
5. **App to server (command 2).** Only now does the app send its own certificate, with a signature over the same values.
6. **App to server (command 3).** The app sends the device name, device group and what it supports.
7. **Server to app (command 4).** The server accepts the device. Normal messages can start.

If a check fails, the app closes the connection and shows "Couldn’t verify the MeshCentral server." It then waits for someone to tap Connect. An unattended device, or one where Disconnect is not allowed, keeps trying at a slow pace.

## How a session starts

The server asks for a tunnel over the control channel:

```json
{
  "action": "msg",
  "type": "tunnel",
  "value": "*/meshrelay.ashx?...",
  "usage": 5,
  "servertlshash": "97eaf674...",
  "userid": "user//admin",
  "username": "admin",
  "rights": 4294967295,
  "consent": 0
}
```

| Field | Meaning |
| --- | --- |
| `value` | Relay address. It includes a cookie made by the server for this session. |
| `usage` | `2` is screen sharing, `5` is files, `10` is a file download. |
| `servertlshash` | The TLS certificate hash the relay must have. |
| `rights` | What the operator may do. Limited rights can make a session view only. |
| `consent` | Whether the server requires a prompt or a notice on the device. |

## Checking the relay

The app hashes the relay's TLS certificate and accepts it only if it matches `servertlshash` or the certificate from the control channel. Anything else is refused.

After connecting:

1. The relay sends `c` or `cr` once both ends are present.
2. The relay sends the session type, with options if there are any. The app refuses types it doesn't know, types outside the limits the server set for the session, and types blocked by [managed settings](overview.md#managed-configuration).
3. The app asks for approval on the device if it is needed. Until then, no screen, input or file data is handled. A few early file requests are held and run only if the user allows them.
4. The session runs until either side closes it.

## Approval

A session needs approval on the device unless one of these allows it:

- **Unattended access** allows screen and file sessions.
- **Automatic file access** allows file sessions only.

The server or the operator can still ask for a prompt in those cases. An operator's choice can add a prompt, but never remove one the server requires. See [Remote desktop](remote-desktop.md#approval) for what the user sees.

## Security notes

- Don't replace the custom certificate checks with standard ones without understanding this design. The protection comes from the hash in the pairing link, the signatures and the certificate check on every tunnel.
- Treat a pairing link as private. It lets a device join your device group.
- A tunnel has no password of its own. It relies on the signed-in control channel, the cookie in the relay address and the certificate check.
