# Dr VPN — diagnostic log receiver

When a user's connection fails, the app sends a **scrubbed** diagnostic report (no tokens, passes,
UUIDs, config, share links or full IPs — see `DiagnosticsReporter.kt`) to the URL set as `log_url`
in [notice.json](../notice.json). This folder is a ready-to-host PHP endpoint for that.

## Setup (HestiaCP / any PHP host)

1. Upload `report.php` and `viewer.php` to your panel, e.g. `panel.drvpn.net/`.
2. Open both files and set `$TOKEN` to the **same** long random string.
3. In `notice.json` set:
   ```json
   "log_url": "https://panel.drvpn.net/report.php"
   ```
   Nothing is sent until this key is present and starts with `https://`.
4. Reports land in `logs/YYYY-MM-DD.jsonl` (one JSON object per line). The script tries to block web
   access to `logs/` with a `.htaccess`; on nginx, also deny it in the vhost.
5. View them: `https://panel.drvpn.net/viewer.php?token=YOUR_TOKEN`.

## What a report contains

`id` (random install id, tied to nothing), `v`/`code` (app version), `reason` (e.g. `start_failure`,
`firefox_pass`), `region`, `hop`, `server` (kind only), `brand`/`model`/`android`, and `log` (the
app's own recent logcat, scrubbed). The receiver also records a Cloudflare country hint if present.

## Turning it off

Remove `log_url` from notice.json, or users can turn off diagnostics (and the daily stats ping) in
the app's settings. The app only reports when both the stats toggle and the diagnostics toggle are on.
