# Creating a release

Each version has its own branch, a tag for every build uploaded to Google Play, and a GitHub release once it is live.

## 1. Set the version

Create a branch named after the version, such as `1.0.8`, from the latest one. Then update `app/build.gradle`:

```groovy
versionCode 44
versionName "1.0.8"
```

- `versionCode` must go up with every build you upload to Google Play. A number can't be used twice.
- `versionName` is what users see. It can stay the same if you upload another build of the same version.

## 2. Write the release notes

Add `release-notes/<version>.md`, for example `release-notes/1.0.8.md`. GitHub uses it for the release. If the file is missing, the notes are made from the commits.

## 3. Test

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

Release builds are shrunk and obfuscated, which can break things a debug build doesn't show. Install a signed release build and check at least:

- pairing, and reconnecting after a restart and an app update
- screen sharing, touch and typing, with and without unattended access
- rotating the screen during a session
- files: list, upload, download and delete
- chat and two-factor notifications, with the app open and closed
- refusing each request and permission

Test on the oldest and newest Android versions you can.

## 4. Upload to Google Play

1. In Android Studio, choose **Build > Generate Signed App Bundle or APK** and create an Android App Bundle.
2. Upload it to a testing track in Play Console, then to production.
3. Tag the commit you uploaded as `v<version>-<build>`:

```bash
git tag v1.0.8-44
git push origin v1.0.8-44
```

Don't move a tag after you push it. If you change something, raise `versionCode` and tag the new build.

## 5. Publish on GitHub

When the version is live on Google Play, merge its branch into `main` and push. The **Release** workflow then:

1. Reads the version from `app/build.gradle`.
2. Stops there if that version and build already has a release.
3. Builds a signed APK, if the signing secrets are set.
4. Creates the release, using the tag from step 4. If the tag doesn't exist, it is created.

You can also start the workflow by hand from the **Actions** tab, on `main`.

## Adding an APK to the release

This is optional. The workflow attaches `MeshAgent-<version>.apk` only if these secrets are set under **Settings > Secrets and variables > Actions**:

| Secret | Value |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | The keystore file as Base64 text |
| `ANDROID_KEYSTORE_PASSWORD` | The keystore password |
| `ANDROID_KEY_ALIAS` | The key's alias |
| `ANDROID_KEY_PASSWORD` | The key's password |

Without `ANDROID_KEYSTORE_BASE64`, the release has no APK. If it is set but another one is missing, the workflow fails.

On macOS, this copies the keystore as Base64:

```bash
base64 -i release.keystore | pbcopy
```

Never commit a keystore, and keep a backup somewhere safe.

With Play App Signing, Google signs the version people get from the Play Store. If that key differs from yours, Android won't install your APK over the Play version, or the other way round. To offer an APK that matches the Play Store, download the signed, universal APK from **App bundle explorer** in Play Console and add it to the release by hand.

## Pull requests

The **Pull request** workflow runs the unit tests and builds the debug and release versions. It never uses the signing key.

## This website

These pages are in the `docs` folder. To publish them, open **Settings > Pages** on GitHub, choose **Deploy from a branch**, then select `main` and `/docs`. GitHub updates the site after each push to `main`.
