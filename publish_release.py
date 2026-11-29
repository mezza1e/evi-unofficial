import subprocess
import urllib.request
import json
import os
import hashlib
import sys

owner = "mezza1e"
repo = "evi-unofficial"
tag_name = "v1.0.11"
release_title = "Evi Unofficial v1.0.11"
apk_name = "Evi-Unofficial-1.0.11.apk"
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
release_body = f"""## 🎵 Evi Unofficial v1.0.11

Fixes broken Spotify playlist importing by implementing Evi's full two-stage playlist import & catalog track matching pipeline, canonical Spotify URL/URI/shortlink handling, public Spotify embed fallback, and live import progress controls.

### 🐛 Root Causes Fixed:
- 🔗 **Two-Stage `/api/import` + Catalog Matching Pipeline (`Models.kt`, `PlaylistImporter.kt`, `EviApiClient.kt`)**: Fixed `ImportResponse` to decode unresolved `ImportedTrack` metadata (`title`, `artist`, `album`, `duration`, `artists`, `isrc`, `external_ids`, optional `song`) instead of empty-ID `Song` shells, and implemented concurrent 6-worker `/api/search` matching (`PlaylistImportMatcher.matchTracks`) with `429 Retry-After` + `5xx` backoff, 3s retry pass, simplified fallback queries, variant/remaster/duration/ISRC scoring (`bestImportMatch`), and `dedupeImportSongs` deduplication.
- 🎧 **Spotify Link Normalization & Public Embed Fallback (`SpotifyUrlHelper`, `SpotifyEmbedParser`, `EviApiClient.kt`)**: Extracts and canonicalizes `spotify:playlist:` / `spotify:album:` / `spotify:track:` URIs, `/intl-xx/` and `/embed/` links, share-sheet text, and `spotify.link` / `spoti.fi` mobile shortlink redirects; falls back directly to public `open.spotify.com/embed/...` `__NEXT_DATA__` tracklists when non-auth upstream `/api/import` reading fails on public Spotify links (while preserving HTTP `401`/`403` auth errors and never forwarding Evi session cookies off-domain).
- 📊 **Live Progress, Cancel & Save Verification (`EviApplication.kt`, `EviViewModel.kt`, `MainScreens.kt`)**: Added deterministic/indeterminate import progress bar (`Reading playlist...` -> `Matching songs (X/Y)...` -> `Saving ...`), cancel support, an `Open playlist` action upon completion, and real save error reporting via `createPlaylistResult()`.
- 🧪 **Unit & `MockWebServer` Regression Tests (`60/60` Passing)**: Added 8 new tests in `PlaylistImportTest` covering Spotify URL normalization, metadata deserialization, scoring/deduplication, embed HTML parsing, `MockWebServer` rate-limit retry & embed fallback, and `401` handling.

### 🔒 Security & Verification:
- Built and tested via `./gradlew testDebugUnitTest assembleRelease` (`60/60` unit & ExoPlayer tests passed, `0` skipped).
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
