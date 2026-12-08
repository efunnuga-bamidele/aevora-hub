# Setting up the Hub on your tablet or phone

This guide puts Aevora Hub on an Android device, in Termux, and connects it to Claude.

- **A. Galaxy Tab S9 FE** is the usual home for the Hub. Keep it at home, on charge.
- **B. POCO X7** works the same way. Where the steps differ, they are marked **(A)** or **(B)**.

Only one Hub runs at a time. The section *Moving the Hub* explains how to switch.

Take your time with it. Each step is short, and you can stop between steps. The steps marked
"check" are things nobody has been able to try on a real device yet. If one of them does not
match what you see, that is expected, and it helps to note what the screen showed.

Throughout, `<tailnet>` means your tailnet name, which you will find in step 3. For example
`tail1234.ts.net`. The Hub's machine name is `aevora-hub`. If you chose a different name in
`public_base_url`, use that name instead.

---

## 1. Install the apps (F-Droid)

1. Install **F-Droid** from <https://f-droid.org>.
2. In F-Droid, install:
   - **Termux**
   - **Termux:Boot**
   - **Termux:API** (optional; the Hub does not need it today)
   - **TailSocks**
3. Open **Termux:Boot** once by tapping its icon. That one tap lets it start at boot.
4. Open **Termux** once and wait until you see the `$` prompt.

All the Termux apps must come from F-Droid. A Termux app from the Play Store has a different
signature, and the add-ons will not work with it.

As the design notes, TailSocks is a community build. Before you install it, compare the
version and signature F-Droid shows with what you expected.

## 2. Keep Android from stopping the Hub

**(A) Galaxy Tab S9 FE (One UI):**

1. Settings → Battery → Background usage limits → **Never sleeping apps** → **+**. Add
   Termux, Termux:Boot and TailSocks.
2. On the same screen, turn **Put unused apps to sleep** off.
3. For Termux, Termux:Boot and TailSocks: long-press the icon → App info → Battery →
   **Unrestricted**.
4. Optional, because the tablet is always on charge: Settings → Battery → More battery
   settings → **Protect battery**. It stops charging at 85% to look after the battery.

**(B) POCO X7 (HyperOS):**

1. Settings → Apps → Manage apps → **Termux** → turn **Autostart** on.
2. Still in the Termux app screen: Battery saver → **No restrictions**.
3. Do the same two steps for Termux:Boot and TailSocks.
4. Open Recents, press and hold the Termux card, and tap the **lock**. Recents then leaves
   Termux running.

**Both (check):** On Android 14 or newer, look in Developer options for **Disable child process
restrictions** and turn it on. Without it, Android can stop Termux programs, and you would see
`[Process completed (signal 9)]` in Termux. To turn Developer options on: Settings → About →
Software information → tap **Build number** seven times.

## 3. Tailscale through TailSocks

1. Open **TailSocks** and sign in to your tailnet, with the same account your other devices use.
2. Set this device's **machine name** to `aevora-hub`, in TailSocks' settings or in the
   Tailscale admin console (Machines → ⋯ → Edit machine name). If another machine already has
   that name, rename the other one first.
3. Find your tailnet name: Tailscale admin console → **DNS** → *Tailnet name*.
4. In the same DNS page, check that **MagicDNS** is on, and turn **HTTPS Certificates** on.

Your Hub addresses will be:

- `https://aevora-hub.<tailnet>/mcp`: Claude's connector (public, through Funnel)
- `wss://aevora-hub.<tailnet>:8711`: devices link here (your tailnet only)
- `https://aevora-hub.<tailnet>:8712`: admin page, read-only status (your tailnet only)

## 4. Create the GitHub sign-in app

On any device, in a browser signed in to GitHub:

1. Open <https://github.com/settings/developers>, choose **OAuth Apps**, then **New OAuth App**.
   (The direct address is <https://github.com/settings/applications/new>.)
2. Fill in:
   - Application name: `Aevora Hub`
   - Homepage URL: `https://aevora-hub.<tailnet>`
   - Authorization callback URL: `https://aevora-hub.<tailnet>/auth/callback`
3. Press **Register application**.
4. Leave this page open. In step 6 you copy the **Client ID**, and press **Generate a new client
   secret** to get the secret. GitHub shows the secret only once.

Keep the client ID and secret out of every chat, including chats with Claude. They only ever
go into a file on the Hub device (step 6).

## 5. Install the Hub in Termux

In Termux, type:

```sh
pkg install -y git
git clone https://github.com/efunnuga-bamidele/aevora-hub.git ~/aevora-hub
bash ~/aevora-hub/hub/termux/install-hub-termux.sh
```

- The repository is public, so `git clone` asks for nothing.
- The first run compiles some parts with Rust, which takes **20 to 60 minutes**. Keep the
  screen on and the charger in. If it stops part-way, run the last line again; it picks up
  where it left off.
- The first time, it ends with **"Installed, but NOT started"**. That is expected, because the
  config comes next.

## 6. Fill in the config and the secret

1. Open the config:

   ```sh
   nano ~/.config/aevora-hub/config.toml
   ```

   Change `example-tailnet.ts.net` to your tailnet name in the three addresses,
   `your-github-login` to your GitHub login, and `0` in `allowed_github_ids` to your GitHub
   user **id**. The id is the number GitHub shows at
   `https://api.github.com/users/<your-login>` (the `"id"` line). Sign-in is checked against
   the id only, because a login can be renamed and then taken by someone else; the login is
   just a label in the log. Save with Ctrl+O, Enter, then Ctrl+X. (The Ctrl
   key is on Termux's extra-keys row.)

2. Open the secrets file:

   ```sh
   nano ~/.config/aevora-hub/github-oauth.toml
   ```

   Add these two lines, using the values from the GitHub page in step 4:

   ```toml
   client_id = "paste the Client ID here"
   client_secret = "paste the client secret here"
   ```

   Save and close. The file can only be read by you (mode 600). Leave it that way.

3. Start the Hub by running the installer again. It is quick this time:

   ```sh
   bash ~/aevora-hub/hub/termux/install-hub-termux.sh
   ```

   Check that it is running:

   ```sh
   sv status aevora-hub
   tail ~/.local/state/aevora-hub/sv/current
   ```

   The log should show `Aevora Hub: MCP 127.0.0.1:8710/mcp, devices 127.0.0.1:8711, admin 127.0.0.1:8712`.
   If `sv` says runit is not running, type `exit` in every Termux session and open Termux
   again.

## 7. Publish the Hub with Tailscale

The Hub listens only on the device itself (127.0.0.1). These commands tell Tailscale what to
publish. Funnel makes the Claude connector reachable from the internet, while serve keeps the
device link and the admin page inside your tailnet:

```sh
tailscale funnel --bg 8710
tailscale serve --bg --https=8711 http://127.0.0.1:8711
tailscale serve --bg --https=8712 http://127.0.0.1:8712
```

**Please check this one in TailSocks first.** These lines use the standard `tailscale` command
syntax. TailSocks may expect them in a slightly different form, or set them up in its app
screens. Its README or settings will say which. What matters is the result:

- port 443 (public, **Funnel**) → `http://127.0.0.1:8710`
- port 8711 (tailnet only, **serve**) → `http://127.0.0.1:8711`
- port 8712 (tailnet only, **serve**) → `http://127.0.0.1:8712`

The first time you turn on Funnel, Tailscale may give you a link to allow Funnel in your
tailnet policy. Open it and approve.

Never publish 8711 or 8712 with Funnel.

## 8. Add the connector in Claude

1. In Claude: **Settings → Connectors → Add custom connector**.
2. Name: `Aevora Hub`. URL: `https://aevora-hub.<tailnet>/mcp`
3. Press **Connect**. GitHub asks you to sign in and approve **Aevora Hub**. Only the GitHub
   account whose id is in `allowed_github_ids` is let in. The Hub accepts only Claude's
   connector callback (`allowed_client_redirect_uris`, default
   `https://claude.ai/api/mcp/auth_callback`), so other apps cannot register with it.
4. In a chat, ask Claude to "list my Aevora devices". The list is empty until step 9.

## 9. Pair your devices

Pairing codes come only from the Hub device's own Termux. No web page or port gives one out,
because on Android any app can reach the Hub's ports on 127.0.0.1. Each code works once, within
10 minutes, and only for the name you give it.

In Termux on the Hub device:

```sh
aevora-hub pair phone              # a device in your tailnet (the phone, or another tablet)
aevora-hub pair laptop --kind laptop
aevora-hub pair tablet --local     # the Aevora Agent on this same Hub device
```

Each prints a QR code and, under it, one line of text (the same thing).

**Phone or tablet:** in the Aevora Agent app on that device, scan the QR code from the Termux
screen. If it does not scan, long-press the line of text in Termux, copy it, and paste it into the
Agent. The device needs the official Tailscale app connected, so it can reach
`wss://aevora-hub.<tailnet>:8711`.

**Laptop:** Follow [`laptop/README.md`](../laptop/README.md). When `install-laptop.sh` asks for
the pairing line, copy the line from Termux and get it to the laptop privately, for example with
Taildrop (Termux: `termux-clipboard-set`, or long-press → Copy, then Share → Tailscale). It works
once and only for 10 minutes. The laptop needs Tailscale connected.

**The Hub device's own Aevora Agent:** TailSocks does not use Android's VPN slot, so apps on the
Hub device cannot reach the tailnet address. `--local` gives a code that dials
`ws://127.0.0.1:8711` instead. Copy the line in Termux and paste it into the Agent on the same
device.

**Pairing again under a name that is already used** (a new phone, say) is refused unless you add
`--replace`:

```sh
aevora-hub pair phone --replace
```

The old phone keeps working until the new one finishes pairing; then the old key is dropped.

The admin page (`https://aevora-hub.<tailnet>:8712`, or `http://127.0.0.1:8712` on the Hub
device) is read-only: it shows the paired devices, whether each is online, whether the Hub is
switched off, and any Full control grant. It cannot pair or change anything.

## Setup checklist (in the Aevora Agent)

The Aevora Agent app has a **Setup checklist** (button on its main screen; it also opens by itself
the first time). Each row has a light, a short reason and one button:

- **green**: done; **amber**: optional, or worth a look; **red**: needs fixing.
- App rows open the app's F-Droid or Play Store page. Android then asks you to tap **Install**; the
  Agent never installs anything itself.
- The rows for this app open the right Settings page (notification access, accessibility, screen
  lock, battery optimisation) or the banking apps list.

On the Hub device, turn on **This device hosts the Hub**. The checklist then reads the Hub's
`http://127.0.0.1:8712/health` (uptime, version, how many devices are online) and shows four
buttons: **Install / update Hub**, **Start Hub**, **Stop Hub** and **Hub status**. They run fixed
scripts from `~/aevora-hub/hub/termux/` in Termux, and only when you tap them; the Hub and Claude
cannot press them. To let them work, once:

1. In Termux:

   ```sh
   mkdir -p ~/.termux && echo 'allow-external-apps=true' >> ~/.termux/termux.properties && termux-reload-settings
   ```

2. In the checklist, tap **Allow** on the *Termux commands* row and accept **Run commands in Termux
   environment**.

The very first install still needs the `git clone` line from step 5, typed in Termux; the
checklist shows it with a Copy button while the Hub is not answering.

## Moving the Hub

The Hub is one folder of state, so it can move between the tablet, the phone and the laptop.

**On the old host:**

```sh
aevora-hub export ~/hub-bundle.aevora     # asks for a passphrase twice; the Hub switches off
sv-disable aevora-hub                     # Termux: stop it, and keep it stopped at boot
```

Copy `hub-bundle.aevora` to the new host. It is encrypted with your passphrase. In Termux, run
`termux-setup-storage` once, and then `cp ~/hub-bundle.aevora ~/storage/downloads/` puts it
somewhere you can share from.

**On the new host:**

1. Android: follow steps 1 to 6 above. Copy the same `config.toml` and `github-oauth.toml`; the
   bundle only opens with the same client secret. Laptop: install the Hub with
   `pip install -e '.[hub]'` in a venv, and put the same two files in `~/.config/aevora-hub/`.
2. Load the state:

   ```sh
   aevora-hub import ~/hub-bundle.aevora
   ```

   It prints the next steps for this host.
3. In the Tailscale admin console, rename (or remove) the **old** machine first. Then give the
   new host the name `aevora-hub`. On the laptop: `tailscale set --hostname=aevora-hub`.
4. Publish the ports as in step 7 on the new host. On the laptop, the official Tailscale
   supports Funnel directly.
5. Switch the Hub on and start it:

   ```sh
   aevora-hub on
   sv-enable aevora-hub      # Termux; on the laptop run: aevora-hub serve
   ```

Claude's connector URL and the paired devices stay the same, because the name stays
`aevora-hub`.

## Things to check the first time

None of this has been tried on a device yet. These are the assumptions behind the steps:

1. Termux's package names are as on 8 Dec 2026: `python` (3.14), `python-cryptography`,
   `python-rpds-py`, `rust`, `clang`, `termux-services`. There is no Termux package for
   `pydantic-core` or `watchfiles`, so pip builds them with Rust.
2. The Rust build finishes on the device, with `ANDROID_API_LEVEL` set by the installer. If it
   stops with an error about the Android API level, or runs out of memory, please keep the
   last 30 lines of the output.
3. TailSocks can run `serve` and `funnel` (step 7), and can set the machine name.
4. Termux:Boot starts the Hub after a restart. Restart the device, wait two minutes, and check
   `sv status aevora-hub`.
5. **(A)** One UI keeps Termux running when it is set to Never sleeping and Unrestricted.
   **(B)** HyperOS keeps it running with Autostart, No restrictions and the lock in Recents.
6. On Android 14 or newer, *Disable child process restrictions* is where step 2 says.
