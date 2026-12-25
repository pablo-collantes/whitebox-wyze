# Self-hosted cloud storage

Cloud Backup on your own disk instead of the relay's R2. This runs the
relay's own `/api/cloud/*` routes (`worker/routes/cloud.ts`, unchanged) on
Node. Files on disk stand in for R2, and SQLite stands in for the Hub Durable
Object. Recordings arrive already sealed by the camera, so this server can't
read them, the same as the relay.

The relay works the same way except in two places:

- Only cameras listed in `WB_CLOUD_CAMERAS` may upload, so a public hostname
  can't be used to fill the disk. Any other camera gets a 403 before it sends
  any data.
- The camera publishes its paired devices here (`PUT /api/cloud/devices`), and
  apps prove who they are against that list. The relay's hub gets the same list
  over the camera's WebSocket.

## Run it

```
cd web && npm ci
WB_CLOUD_DIR=/mnt/data/whitebox-cloud WB_CLOUD_CAMERAS=<camera id> node selfhost/server.ts
```

| Variable | Default | |
|---|---|---|
| `WB_CLOUD_DIR` | required | Store directory. It must already exist: a missing directory usually means the disk isn't mounted. |
| `WB_CLOUD_LISTEN` | `127.0.0.1:8790` | Put a TLS front (for example a Cloudflare Tunnel) in front of it. |
| `WB_CLOUD_CAMERAS` | none | Camera ids allowed to upload. The camera logs its id as `trust: camera <id>`, and refused cameras are logged by id. |
| `WB_CLOUD_QUOTA_MB` | `102400` | Largest per-camera cap. The camera asks for its Cloud Storage Limit and gets the smaller of the two. |
| `WB_CLOUD_RESERVE_MB` | `20480` | Refuse uploads (507) while less than this is free. The camera retries later and deletes nothing. |
| `WB_CLOUD_LEGACY_TOKEN_FILE`, `WB_CLOUD_LEGACY_CAMERA_ID` | unset, `pan` | For a camera that still signs in with the relay's bearer token. |

Objects are stored as `<dir>/objects/<camera>/<key>`, and the accounting and
paired devices are kept in `<dir>/index.sqlite`.

## Point the camera at it

Add these lines to `/etc/whitebox/env` on the camera, then restart the daemon
with `/etc/init.d/S95whitebox restart`:

```
WB_CLOUD_SERVER=https://<your hostname>
# only if apps reach it at a different address than the camera does:
# WB_CLOUD_APP_SERVER=https://...
```

The camera then sends its backups to this server instead of the relay. It
names the server in its storage stats, and the Android app reads cloud history
from there. The iOS app doesn't yet, so it keeps reading the relay.

The camera needs a whiteboxd that knows `WB_CLOUD_SERVER`. On a Pan v3 the
flash overlay (4 MB) can't hold the ~9 MB binary, so it goes on the SD card:

1. Copy the stripped build to `/mnt/mmcblk0p1/whitebox-bin/whiteboxd`.
2. Write its SHA-256 to `/etc/whitebox/sd-bin.sha256`, which is on the flash.
3. Install `deploy/thingino/whitebox-supervise`. It runs the card's binary only
   if the hash matches. Otherwise it runs the firmware's own binary with cloud
   backup off, because that binary would send backups to the relay.

To undo it, delete the `.sha256` file and the `WB_CLOUD_SERVER` line, then
restart.

A firmware update replaces the supervisor and the daemon, so backups go to the
relay again. Turn Cloud Backup off before installing one.

## Label the backups with a bigger detector (optional)

The camera's own detector (YOLO11n, INT8, 640 px, once a second) misses small
or distant things and takes a fan for motion. `analyzer/analyze.py` looks at
every backed-up minute again on this computer, with a larger YOLO at 1280 px.
It tracks what it finds and keeps only things that move. The app then shows
those events in place of the camera's own motion events for the times it has
covered.

Most minutes have nothing new in them, so a cheap pixel difference runs first
and the detector only sees the frames around a real change (about 2-5 % of
them). The difference ignores the whole room getting brighter or darker, and
it learns the pixels that change nearly all the time (a fan, trees, water)
and leaves them out.

The backups are end-to-end encrypted, so this computer has to be paired with
the camera like a phone. It can then read them, and the owner can remove it
from Devices at any time. Its findings go back sealed with the camera's epoch
keys, so the server can't read those either. Video is decrypted only into
pipes, never onto the disk.

1. Build the tool: `cargo build --release -p wb-analyze`.
2. Pair this computer. On the phone, open Devices → **+** → **Share Link**,
   then run:
   `target/release/wb-analyze join '<whitebox://join link>'`
   Approve "Whitebox PC" on the phone once the safety codes match. Within a
   minute the camera adds it to the keyring:
   `WB_CLOUD_DIR=... target/release/wb-analyze status` lists the epochs it can
   read.
3. Set up Python (3.12) with Ultralytics, and export the model to ncnn so it
   runs on the GPU through Vulkan. PyTorch itself only runs on the CPU here:
   its ROCm build crashes on this GPU (Radeon 8060S, gfx1151).
   ```
   uv venv --python 3.12 venv
   uv pip install --python venv --index-url https://download.pytorch.org/whl/cpu torch torchvision
   uv pip install --python venv ultralytics opencv-python-headless ncnn pnnx lap
   venv/bin/yolo export model=$MODELS_DIR/yolo26/yolo26m.pt format=ncnn imgsz=1280
   ```
4. Run it: `WB_CLOUD_DIR=... venv/bin/python analyzer/analyze.py`. It labels
   the newest hour first, then works back through the backlog, then keeps up
   as new segments arrive. `--bench <seg_key>` times one segment and prints
   every track it found and why each one did or didn't count.
5. To keep it running, install `analyzer/whitebox-analyzer.service` as a
   systemd user unit (adjust its paths first). It runs at low CPU and I/O
   priority.

| Variable | Default | |
|---|---|---|
| `WB_ANALYZE_MODEL` | `$MODELS_DIR/yolo26/yolo26m_ncnn_model` | Any Ultralytics detection model. Changing it labels everything again. |
| `WB_ANALYZE_DEVICE` | `vulkan:0` for an ncnn model, else `cpu` | |
| `WB_ANALYZE_IMGSZ` | `1280` | Detector input. Higher finds smaller things, at about the square of the cost. |
| `WB_ANALYZE_FPS` | `3` | Frames looked at per second of video. |
| `WB_ANALYZE_STATE` | `~/.local/share/whitebox-analyzer/state.sqlite` | Progress and the tracks found so far. |

`GET /api/cloud/analysis?camera=<id>&since=<ms>` serves the sealed results to
paired devices (`analysis/<camera>/<hour bucket>.json`).

## Test

```
npm test                                                  # includes selfhost/tests
cargo test -p whiteboxd selfhost -- --ignored             # the camera's HTTP client against it
```
