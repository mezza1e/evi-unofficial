import subprocess
import urllib.request
import json
import os
import hashlib
import sys

owner = "mezza1e"
repo = "evi-unofficial"
tag_name = "v1.0.6"
release_title = "Evi Unofficial v1.0.6"
apk_name = "Evi-Unofficial-1.0.6.apk"
apk_path = os.path.join(os.path.dirname(__file__), apk_name)

if not os.path.exists(apk_path):
    print(f"[ERROR] APK file not found at: {apk_path}")
    sys.exit(1)

# 1. Compute SHA-256
with open(apk_path, "rb") as f:
    apk_bytes = f.read()
sha256_hash = hashlib.sha256(apk_bytes).hexdigest().upper()
print(f"[*] Computed SHA-256: {sha256_hash}")

# 2. Get GitHub Token
token = os.environ.get("GITHUB_TOKEN")
if not token:
    try:
        p = subprocess.Popen(["git", "credential", "fill"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        out, _ = p.communicate(input="protocol=https\nhost=github.com\n")
        for line in out.splitlines():
            if line.startswith("password="):
                token = line.split("password=", 1)[1].strip()
                break
    except Exception as e:
        print(f"[!] Warning: Could not get token from git credential manager: {e}")

if not token:
    print("[ERROR] No GitHub token found. Please sign in or set GITHUB_TOKEN.")
    sys.exit(1)

headers = {
    "Authorization": f"Bearer {token}",
    "Accept": "application/vnd.github+json",
    "User-Agent": "Evi-Release-Script",
    "X-GitHub-Api-Version": "2022-11-28"
}

# 3. Prepare Release Description
release_body = f"""## 🎵 Evi Unofficial v1.0.6

Permanently resolves global timeline/seekbar unresponsiveness (inability to scrub forward or go back) and sluggish track skipping across all online streamed songs, while preserving full `REPEAT_MODE_ONE` ("Loop 1") and offline download stability.

### 🐛 Root Causes Fixed:
- 🔓 **Removed `SimpleCache` & 2MB `CacheDataSink` Bottleneck on Online Streams**: Eliminated global `SimpleCache` monitor/SQLite lock contention, automatic legacy cache corruption (`stream_cache_v3` purged on startup), and forced `Range: bytes=0-2097151` 2MB fragment teardowns on initial opens — restoring single clean HTTP opens (`GET /api/stream/...`) and preventing `$O(N^2)$` `skipBytes()` stalls on non-ranged (`200 OK`) servers.
- 🎯 **Universal Seekability for Chunked & Unindexed Audio (`SeekabilityEnsuringExtractorsFactory`)**: Wrapped `SeekMap.Unseekable` streams (including fragmented MP4 without `sidx` and chunked ADTS AAC / FLAC / Ogg) in a seekable timeline map so `MediaController` always exposes `COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM` and in-buffer / RAM-cached backward & forward seeks never get silently dropped or clamped to `0:00`.
- 🧠 **Lock-Free In-Memory Stream Prefix & Repeat Cache (`ActiveStreamMemoryCache`)**: Stores contiguous `[0..prefix)` bytes (up to 16 MB per entry / 24 MB total) purely in RAM so backward scrubbing works instantaneously even on chunked or non-ranged `200 OK` endpoints, and completed tracks loop on `REPEAT_MODE_ONE` straight from RAM with zero upstream truncation risk.
- ⚡ **Out-of-Band HTTP Socket Cancellation (`CancelAwareMediaPeriod` & `SourceCallTracker`)**: Skipping tracks or seeking past buffer now calls `OkHttp Call.cancel()` synchronously on the playback thread (`releasePeriod` when active periods drop to 0, `releaseSourceInternal`, and out-of-buffer `seekToUs`), aborting blocked sockets immediately without interrupting concurrent `REPEAT_MODE_ONE` preloads.
- 🧪 **Expanded Regression & Stress Suite (`51/51` Passing)**: Fixed `FakeClock` test determinism and added end-to-end `MediaSession` + `MediaController` verification covering `fMP4` without `sidx`, chunked `ADTS AAC`, `200 OK` non-ranged backward scrubs, and immediate cancellation of stalled HTTP sockets during track skips.

### 🔒 Security & Verification:
- Built and tested via `./gradlew testDebugUnitTest assembleRelease` (`51/51` unit & ExoPlayer tests passed, `0` skipped).
- **File**: `{apk_name}`
- **SHA-256 Checksum**:
  `{sha256_hash}`
"""

# 4. Check if release exists
print(f"[*] Checking if release {tag_name} exists...")
rel_url = f"https://api.github.com/repos/{owner}/{repo}/releases/tags/{tag_name}"
existing_release = None
try:
    req = urllib.request.Request(rel_url, headers=headers)
    with urllib.request.urlopen(req) as resp:
        existing_release = json.loads(resp.read().decode())
        print(f"[+] Found existing release ID: {existing_release['id']}")
except urllib.error.HTTPError as e:
    if e.code != 404:
        print(f"[ERROR] HTTP Error {e.code}: {e.read().decode()}")
        sys.exit(1)

if not existing_release:
    print(f"[*] Creating new release {tag_name}...")
    create_url = f"https://api.github.com/repos/{owner}/{repo}/releases"
    payload = json.dumps({
        "tag_name": tag_name,
        "target_commitish": "main",
        "name": release_title,
        "body": release_body,
        "draft": False,
        "prerelease": False
    }).encode("utf-8")
    req = urllib.request.Request(create_url, data=payload, headers={**headers, "Content-Type": "application/json"})
    with urllib.request.urlopen(req) as resp:
        release = json.loads(resp.read().decode())
        print(f"[+] Release created successfully (ID: {release['id']})")
else:
    release = existing_release
    # Update release body
    print(f"[*] Updating existing release description...")
    edit_url = f"https://api.github.com/repos/{owner}/{repo}/releases/{release['id']}"
    payload = json.dumps({
        "name": release_title,
        "body": release_body
    }).encode("utf-8")
    req = urllib.request.Request(edit_url, data=payload, headers={**headers, "Content-Type": "application/json"})
    with urllib.request.urlopen(req) as resp:
        release = json.loads(resp.read().decode())
        print("[+] Release description updated.")

release_id = release["id"]

# 5. Check if asset already exists and delete if present
for asset in release.get("assets", []):
    if asset["name"] == apk_name:
        print(f"[*] Deleting previous asset: {asset['name']} (ID: {asset['id']})...")
        del_req = urllib.request.Request(f"https://api.github.com/repos/{owner}/{repo}/releases/assets/{asset['id']}", headers=headers, method="DELETE")
        urllib.request.urlopen(del_req)
        print("[+] Deleted previous asset.")

# 6. Upload the APK asset
print(f"[*] Uploading {apk_name} ({len(apk_bytes):,} bytes)...")
upload_url = f"https://uploads.github.com/repos/{owner}/{repo}/releases/{release_id}/assets?name={apk_name}"
upload_headers = {
    **headers,
    "Content-Type": "application/vnd.android.package-archive",
    "Content-Length": str(len(apk_bytes))
}
upload_req = urllib.request.Request(upload_url, data=apk_bytes, headers=upload_headers)
with urllib.request.urlopen(upload_req) as resp:
    asset_data = json.loads(resp.read().decode())
    print(f"[+] Asset uploaded successfully: {asset_data.get('browser_download_url')}")

print("\n" + "=" * 60)
print(f"🎉 SUCCESS! Release {tag_name} is published:")
print(f"👉 {release['html_url']}")
print("=" * 60)
