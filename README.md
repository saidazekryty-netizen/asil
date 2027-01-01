# Automatic Daily Channel Discovery

This repository includes a fully automated daily pipeline that discovers **net-new Arabic religious YouTube channels** using the YouTube Data API v3, verifies them strictly, appends only unique new channels to `data/channels_delta.json`, and syncs them automatically into the Android app every 24 hours.

## 1. Add the `YT_API_KEY` GitHub Actions Secret

Never commit your API key to the repo or put it inside the Android app.

1. Push this repository to GitHub.
2. Open **Settings → Secrets and variables → Actions → New repository secret**.
3. Set **Name** to `YT_API_KEY`.
4. Paste your **YouTube Data API v3** key as the **Value**, then click **Add secret**.
5. Ensure **Settings → Actions → General → Workflow permissions** allows **Read and write permissions** (so the workflow can commit updated delta and state files).

## 2. Configure the Delta Raw URL in Android

Update `DEFAULT_DELTA_RAW_URL` in `app/src/main/java/com/example/data/repository/MonitorRepository.kt` to point to your repo's raw file:

```kotlin
const val DEFAULT_DELTA_RAW_URL =
    "https://raw.githubusercontent.com/<YOUR_GITHUB_USER>/<YOUR_REPO>/main/data/channels_delta.json"
```

The Android `DeltaSyncWorker` runs automatically every **24 hours** (when connected to the internet), uses HTTP `ETag` (`304 Not Modified`) to skip unchanged downloads, parses `channels_delta.json` via `ChannelFileParser`, and inserts strictly with `OnConflictStrategy.IGNORE` on `channelId`.

## 3. Trigger a Safe Test Run (Dry-Run Mode)

1. Go to the **Actions** tab on GitHub.
2. Select **Daily Arabic Religious Channel Discovery**.
3. Click **Run workflow**.
4. Set **`dry_run`** to **`true`** and click **Run workflow**.
   - Dry-run mode is hard-capped at **500 quota units** (max 4 searches + verification) and does **not** commit or modify `data/channels_delta.json` or `data/discovery_state.json`.
5. Once satisfied with the output, leave **`dry_run`** as **`false`** (or let the daily **03:00 UTC** cron run automatically).

## 4. Where to View Daily Logs

- **Live/historical run logs:** GitHub → **Actions** → **Daily Arabic Religious Channel Discovery** → click any run → expand **Run discovery script**.
- **Latest structured summary:** `data/last_run_log.json` (committed after every live run, alongside `data/discovery_state.json`).

## 5. Daily Quota Budget (Hard Cap: 9,000 / 10,000)

| Call Type | Unit Cost | Daily Max | Max Units |
| --- | ---: | ---: | ---: |
| `search.list` | 100 | 80 calls | 8,000 |
| `channels.list` (50 IDs/call) + `playlistItems.list` | 1 | remaining | ≤ 1,000 |
| **Total Hard Limit** | — | — | **≤ 9,000 / 10,000** |

On HTTP `403` or `quotaExceeded`, the script stops immediately without retrying, writes files atomically (temp file + rename), and preserves rotation state for the next day.
