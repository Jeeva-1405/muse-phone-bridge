# Muse Phone Bridge — the APK

The phone-side companion for the Muse-inside-Mickey bridge: an Android
app that lets Muse see this phone's screen and tap, swipe and type on
it, the same way Mickey exposes the laptop.

**Read this first — what it is and is not:**
- It is NOT Mickey on the phone. Mickey runs on Windows and Linux
  only and cannot be installed on a phone. This app is a small,
  purpose-built companion: an Accessibility Service (the eyes and
  hands) plus a tiny token-protected HTTP server (the control API).
- Nothing is installed on the phone except this one app. No root, no
  ADB needed for the app itself.
- It only works while the user has tapped **Start server** in the app
  and enabled the Accessibility service. Stop the server (or turn the
  service off) and Muse cannot reach the phone at all.

## What it does

- `observe` — the screen as a numbered list of UI elements (text,
  same shape as the laptop leg's observe), plus screen size and the
  foreground app.
- `tap` / `swipe` / `type` / `key` (Back, Home, Enter, …) / `back` /
  `home` / `open_app` / `screenshot` — the same actions as the laptop.
- A safety gate: tapping a button labelled send / pay / buy / delete /
  submit (and similar) is refused unless the human confirmed that exact
  step first. A refusal means "ask the human in chat".
- Bearer-token auth on every request, and the server binds to the
  Tailscale address when one exists, else the Wi-Fi address — never
  the public internet. The token is stored encrypted on the phone.

## How Muse drives it

The laptop runs a translator (see `../android_mcp_server.py`, HTTP
backend) that turns the app's REST API into the same MCP tools as the
ADB leg, so Muse's client (`../mobile_client.py`) works unchanged:

```
Muse (VM) --HTTP/Tailscale--> mcp-proxy (laptop, port 8766)
    --stdio--> phone translator --HTTP/Wi-Fi--> Muse Bridge app (phone, port 8767)
```

## Build

Local Gradle builds do not work on the build VM (no JDK/Android SDK),
so the APK is built on GitHub Actions (`.github/workflows/build-apk.yml`).
Every push to `main` builds a debug APK and uploads it as an artifact
named `muse-phone-bridge-apk` (kept 30 days).

Download it:
- From the Actions tab of this repo, open the latest run, download
  `muse-phone-bridge-apk`, unzip it — inside is `app-debug.apk`.
- Or with the GitHub CLI: `gh run download -n muse-phone-bridge-apk`

## Install (sideload)

1. Copy `app-debug.apk` to the phone (USB, Drive, WhatsApp to
   yourself — any way that gets the file on the phone).
2. On the phone, tap the APK file. Android will ask to allow installs
   from that source ("Allow from this source" / "Install unknown apps")
   — allow it for the app you used to open the file (Files, Chrome,
   etc.), then tap **Install**.
3. Open **Muse Bridge**.

## Permissions, in order

1. **Token** — in the app, type a long random token and tap **Save
   token**. This is the password Muse must send with every request.
   Keep it private; give it to Muse only through the Secure Vault.
2. **Accessibility service** — tap **1. Enable Accessibility
   service**. Android opens Settings > Accessibility: find **Muse
   Bridge** in the list, turn it on, and accept the warning. This is
   what lets the app see the screen and tap on it. Without it, the
   server answers "accessibility service is not enabled".
3. **Background running** — tap **2. Allow running in background** and
   allow it. This stops Android killing the server while the phone
   sleeps.
4. **Notifications** (Android 13+) — allow the notification permission
   when asked. It shows the "Muse Bridge running" notice.
5. **Start server** — tap **Start server**. The app shows the address,
   e.g. `http://192.168.1.42:8767` (or a `100.x` Tailscale address if
   the phone runs Tailscale). Give that address to Muse, with the
   token via the Secure Vault.

To stop: tap **Stop server** in the app, or turn the Accessibility
service off. Either one cuts Muse off immediately.

## Notes and honest limits

- Screenshots need Android 11+ (the platform screenshot API). On
  older phones the screenshot tool answers with an error; everything
  else still works.
- ENTER / DELETE / TAB keys are best-effort: they work by tapping an
  on-screen key with that label (including the keyboard's own keys).
  BACK and HOME always work (they are system global actions).
- Typing uses the proper text-setting action, so it handles Unicode
  better than `adb input text` does.
- This is a debug build (not a Play release): it is signed with a
  debug key, it is not on the Play Store, and it has not been tested
  on a real phone yet — only built on GitHub Actions. The first
  install on the real phone is the real test.
