import subprocess
import urllib.request
import json
import os
import hashlib
import sys

owner = "mezza1e"
repo = "evi-unofficial"
tag_name = "v1.0.13"
release_title = "Evi Unofficial v1.0.13"
apk_name = "Evi-Unofficial-1.0.13.apk"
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
release_body = f"""## 🎵 Evi Unofficial v1.0.13

Adds cold-start playback state restoration, YouTube & SoundCloud playlist importing, full Home personalization shelves, a new Friends tab replacing Charts, and a dedicated Profile tab.

### ✨ What's New:
- 🔄 **Last Song Restoration Across App Restarts (`PlaybackStateStore.kt`, `EviPlaybackService.kt`, `PlaybackController.kt`)**: Restores the last played track, queue, position, shuffle, and repeat mode immediately on cold launch in a paused state without auto-playing.
- 📺 **YouTube & SoundCloud Playlist Import (`PlaylistImporter.kt`, `EviApiClient.kt`)**: Supports `youtube.com/playlist?list=...`, `music.youtube.com`, `watch?v=...&list=...`, `youtu.be`, `soundcloud.com/.../sets/...`, `/likes`, and `on.soundcloud.com/...` shortlinks, with HTML metadata fallback parsers (`ytInitialData` and SoundCloud `window.__sc_hydration` + `/tracks` hydration).
- 🏠 **Expanded Home Page (`MainScreens.kt`, `EviViewModel.kt`)**: Adds **Jump back in**, **Recently played**, **Made for you** (`Discover Weekly`, `Release Radar`, `Liked Songs Mix`), **Daily mixes**, **Because you listened** (`/api/flow`), **Recommended for you**, and **Your artists**.
- 👥 **Friends Tab (`FriendsAndProfileScreens.kt`, `MainActivity.kt`)**: Replaces the Charts tab with live friend listening activity (`online`/`idle`/`offline` indicators), 1-tap listening to what friends are playing, friend requests & suggestions, and adding friends by code/username.
- 👤 **User & Friend Profiles (`FriendsAndProfileScreens.kt`)**: Adds a dedicated **Profile** tab to the right of Library plus clickable friend profiles showing **hours listened**, **plays (30d)**, **songs heard**, 30-day listening activity, pinned favorites, top songs/artists, public playlists, and recently played tracks.

### 🔒 Security & Verification:
- Built and tested via `./gradlew.bat testDebugUnitTest assembleRelease` (`72/72` unit & ExoPlayer tests passed, `0` skipped).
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
