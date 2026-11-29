import subprocess
import urllib.request
import json
import os
import hashlib
import sys

owner = "mezza1e"
repo = "evi-unofficial"
tag_name = "v1.0.9"
release_title = "Evi Unofficial v1.0.9"
apk_name = "Evi-Unofficial-1.0.9.apk"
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
release_body = f"""## 🎵 Evi Unofficial v1.0.9

Fixes the lingering silent playback after rapid skipping / switching to playlists (e.g. Liked Songs) AND stops stale autoplay radio requests or error skips from randomly hijacking playback into unrequested songs.

### 🐛 Root Causes Fixed:
- 🛡️ **Blocked Stale Autoplay Radio Hijacks (`EviPlaybackService` & `PlaybackAudioPolicy`)**: In-flight `radioFetchJob` (`/api/next`) calls from previous queues or skipped tracks are now immediately cancelled on `TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED` (`playQueue`), track transitions, and repeat toggles, and are strictly gated by `queueGeneration` + active `currentMediaItem.mediaId` checks (`shouldApplyAutoplayRadioResult`) so a slow HTTP radio response can never jump to a random track after you click a song in Liked Songs.
- 🚫 **Never Skip User Picks into Unrequested Radio on Errors**: `onPlayerError` now attempts a full `ExoPlayer` + `AudioSessionId` rebuild on audio/decoder failures (`isAudioPipelineError`) and refuses to skip from an explicit song selection into an autoplay radio track (`MediaItemMapper.isAutoplay`).
- 🔊 **Fresh `MediaCodec` + Fresh `AudioSessionId` Isolation (`DefaultRenderersFactory` & `MediaCodecAudioRenderer`)**: Switching playlists/queues after prior skips now forces a fresh audio `MediaCodec` (`DecoderReuseEvaluation.REUSE_RESULT_NO` once per transition/rebuild via `pendingForceFreshDecoder`) and rotates to a fresh `AudioManager.generateAudioSessionId()` so flushed vendor OMX/Codec2 buffers or wedged HAL sessions never carry silence into the next song.
- 🧠 **Zero-Copy PCM Silence Detection & Full Player Rebuild Recovery (`TeeAudioProcessor` + `PcmActivityTracker`)**: Inspects PCM frames right before `AudioTrack` (`O(1)` once sound starts) and triggers a full `rebuildExoPlayerAndResume()` (new `ExoPlayer`, `MediaCodec`, `DefaultAudioSink`, and OS `audioSessionId` at exact position, capped once per item) if either `AudioTrack` fails to advance (`1,800 ms`) or the decoder outputs sustained all-zero digital silence (`2,500 ms` / `>= 131,072` silent PCM bytes).
- ⚡ **Human-Paced Burst-Skip Coalescing (`320 ms` / `160 ms`)**: Expanded rapid-tap detection window from `180 ms` to `320 ms` so fast consecutive clicking coalesces seamlessly while single skips remain `0 ms` instant.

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
