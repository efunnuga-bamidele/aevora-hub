# Releasing the Aevora Agent (Android)

A release is a signed APK on the repository's **Releases** page, built by
`.github/workflows/release.yml`. You set it up once (steps 1 to 3), then each release is one
branch push (step 4). No real password, alias value or keystore ever goes in the repository.

## 1. Make the release keystore (once, on your laptop)

`keytool` comes with any Java JDK (17 or newer). In a terminal on the laptop:

```sh
keytool -genkeypair -v \
  -keystore aevora-release.jks -storetype PKCS12 \
  -alias aevora -keyalg RSA -keysize 4096 -validity 10000 \
  -dname "CN=Aevora Agent"
```

It asks for a keystore password; choose a long one and keep it in your password manager. The
alias here is `aevora`; you may pick another. A PKCS12 keystore uses the same password for the
key, so the key password is the keystore password.

Keep `aevora-release.jks` safe and back it up somewhere offline. Every release must be signed with
this same key: if it is lost, a new release can no longer install over the old one. It never goes
in the repository (`.gitignore` already ignores `*.jks` and `*.keystore`).

## 2. Turn the keystore into one line of base64

```sh
base64 -w 0 aevora-release.jks > aevora-release.jks.b64
```

Open `aevora-release.jks.b64` in a text editor and copy its whole content (one long line). Delete
the `.b64` file once the secret is saved in step 3.

## 3. Add the four secrets on GitHub

In the browser: open the repository on GitHub, then **Settings > Secrets and variables > Actions**
(the address is `https://github.com/efunnuga-bamidele/aevora-hub/settings/secrets/actions`).
For each row, press **New repository secret**, type the name exactly, paste the value, and press
**Add secret**:

| Name | Value |
|---|---|
| `AEVORA_KEYSTORE_B64` | the one line from step 2 |
| `AEVORA_KEYSTORE_PASSWORD` | the keystore password from step 1 |
| `AEVORA_KEY_ALIAS` | the alias from step 1 (`aevora` if you kept it) |
| `AEVORA_KEY_PASSWORD` | the same keystore password (PKCS12) |

GitHub never shows a secret again after it is saved; to change one, use **Update** on its row.
If one is missing, the release run stops at its first step with one line naming the missing ones.

## 4. Start a release

Releases are built from a branch named `release/vX.Y.Z`. Once the work you want is on `main`:

```sh
git checkout main && git pull
git checkout -b release/v0.1.0
git push -u origin release/v0.1.0
```

(Or on GitHub: the branch menu on the repository's front page, type `release/v0.1.0`, then
**Create branch: release/v0.1.0 from main**.)

The **Actions** tab shows the `release` run (a few minutes). It runs the unit tests, builds and
signs the APK, and publishes release `v0.1.0` with two files: `aevora-agent-0.1.0.apk` and
`SHA256SUMS.txt`. Versions below 1.0.0 are marked as pre-releases.

- The version shown in the app (versionName) is the branch's `X.Y.Z`.
- The internal version number (versionCode) is the release run's number, so it always goes up.
- Each version is released once. For a fix, push a new branch with a higher version, such as
  `release/v0.1.1`.

## Installing

Compare the APK's SHA-256 with `SHA256SUMS.txt` before installing. A release installs over the
previous release. It cannot install over a debug or `test-*` build, which are signed with other
keys: uninstall that build first (pairing and settings start again).
