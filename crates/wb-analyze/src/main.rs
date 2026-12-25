//! wb-analyze: this computer as a paired device of the camera, reading its
//! cloud backups straight off the self-hosted storage server's disk
//! (`WB_CLOUD_DIR`), for the detector in `web/selfhost/analyzer/`.
//!
//! The backups are end-to-end encrypted: the camera wraps each epoch key to
//! every paired device in `keyring.json`. Paired like a phone (an owner's
//! invite, approved on the phone), this computer is one of them, and the owner
//! can remove it from Devices like any other. What it finds goes back sealed
//! with the same epoch keys (`analysis/<camera>/<bucket>.json`), so the server
//! still can't read either.
//!
//!   wb-analyze join '<whitebox://join link>' [name]   pair (default name "Whitebox PC")
//!   wb-analyze status                                 who this is, and whether the keyring has it
//!   wb-analyze segments [--since MS]                  every backed-up segment, oldest first (JSON lines)
//!   wb-analyze frames <seg_key>                       one segment's video: a JSON line, then Annex-B
//!   wb-analyze publish <bucket> < analysis.json       seal and store an hour's findings
//!
//! Options: --store DIR (default $WB_CLOUD_DIR). Keys: $WB_ANALYZE_HOME
//! (default ~/.config/whitebox/analyzer).
use std::collections::BTreeMap;
use std::io::{Read, Write};
use std::path::{Path, PathBuf};

use serde::Serialize;
use wb_loadgen::device::{self, Device};
use wb_media::container::{RecordingKey, RecordingKeyring, Reader};
use wb_media::FrameKind;
use wb_trust::cloud::{self, CloudAnalysis, CloudKeyring, CloudManifestEnvelope, CloudMotionMeta};
use wb_trust::{from_b64u, key_id};

fn fail(msg: &str) -> ! {
    eprintln!("wb-analyze: {msg}");
    std::process::exit(1)
}

fn usage() -> ! {
    eprintln!("{}", include_str!("main.rs").lines().take_while(|l| l.starts_with("//!")).map(|l| l.trim_start_matches("//!").strip_prefix(' ').unwrap_or("")).collect::<Vec<_>>().join("\n"));
    std::process::exit(2)
}

/// The camera's files on the server's disk, opened with this device's keys.
struct Store {
    dir: PathBuf,
    camera: String,
    device: Device,
    sig_pub: Vec<u8>,
    epochs: BTreeMap<u32, [u8; 32]>,
}

impl Store {
    fn open(root: &Path) -> Result<Self, String> {
        let device = Device::load()?;
        let sig_pub = from_b64u(&device.pinned.camera.sig_pub).map_err(|e| e.to_string())?;
        let camera = key_id(&sig_pub);
        let dir = root.join("objects").join(&camera);
        if !dir.is_dir() {
            return Err(format!("{}: no backups from camera {camera} here", dir.display()));
        }
        let raw = std::fs::read(dir.join("keyring.json")).map_err(|e| format!("keyring: {e}"))?;
        let kr: CloudKeyring = serde_json::from_slice(&raw).map_err(|e| format!("keyring: {e}"))?;
        let epochs = cloud::open_keyring(&kr, &device.identity, &sig_pub)
            .map_err(|e| format!("keyring: {e} (the camera adds a new device to it within a minute of pairing)"))?
            .into_iter()
            .collect();
        Ok(Self { dir, camera, device, sig_pub, epochs })
    }

    fn manifests(&self) -> Vec<cloud::CloudManifest> {
        let mut out = Vec::new();
        let Ok(rd) = std::fs::read_dir(self.dir.join("manifests")) else { return out };
        for e in rd.flatten() {
            let Ok(raw) = std::fs::read(e.path()) else { continue };
            let Ok(env) = serde_json::from_slice::<CloudManifestEnvelope>(&raw) else { continue };
            let Some(key) = self.epochs.get(&env.epoch) else { continue };
            match cloud::open_manifest(&env, &self.sig_pub, key) {
                Ok(m) => out.push(m),
                Err(err) => eprintln!("wb-analyze: {}: {err}", e.path().display()),
            }
        }
        out.sort_by_key(|m| m.bucket);
        out
    }

    fn keyring(&self) -> RecordingKeyring {
        let current = self.epochs.keys().last().copied().unwrap_or(0);
        RecordingKeyring::from_entries(current, self.epochs.iter().map(|(e, k)| (*e, RecordingKey::from_bytes(*k))))
    }
}

#[derive(Serialize)]
struct SegmentLine<'a> {
    seg_key: &'a str,
    #[serde(skip_serializing_if = "Option::is_none")]
    thm_key: Option<&'a str>,
    bucket: u64,
    start_ms: u64,
    end_ms: u64,
    epoch: u32,
    bytes: u64,
    /// The camera's own motion events in this segment.
    motion: Vec<&'a CloudMotionMeta>,
}

#[derive(Serialize)]
struct FramesHeader {
    h265: bool,
    width: u16,
    height: u16,
    start_wall_ms: u64,
    /// pts (µs) of every video frame that follows, in order.
    pts: Vec<u64>,
    keyframes: Vec<usize>,
    bytes: usize,
}

fn segments(store: &Store, since: u64) {
    let manifests = store.manifests();
    let mut out = std::io::stdout().lock();
    for m in &manifests {
        let mut segs: Vec<_> = m.segments.iter().filter(|s| s.end_ms >= since).collect();
        segs.sort_by_key(|s| s.start_ms);
        for s in segs {
            // Skip segments already pruned from disk by the analyzer's smart pruner.
            if !store.dir.join(&s.seg_key).is_file() {
                continue;
            }
            let motion = m.motion.iter().filter(|e| e.start_ms <= s.end_ms && e.end_ms >= s.start_ms).collect();
            let line = SegmentLine {
                seg_key: &s.seg_key,
                thm_key: s.thm_key.as_deref(),
                bucket: m.bucket,
                start_ms: s.start_ms,
                end_ms: s.end_ms,
                epoch: s.epoch,
                bytes: s.bytes,
                motion,
            };
            if writeln!(out, "{}", serde_json::to_string(&line).expect("serializes")).is_err() {
                return;
            }
        }
    }
}

fn frames(store: &Store, seg_key: &str) {
    if seg_key.contains("..") || !seg_key.starts_with("segs/") || !seg_key.ends_with(".wbrec") {
        fail("not a segment key");
    }
    let path = store.dir.join(seg_key);
    let ring = store.keyring();
    let mut r = Reader::open_sealed_keyring(&path, Some(&ring)).unwrap_or_else(|e| fail(&format!("{}: {e}", path.display())));
    let mut body = Vec::new();
    let mut pts = Vec::new();
    let mut keyframes = Vec::new();
    while let Some(f) = r.next_frame() {
        if f.kind != FrameKind::Video {
            continue;
        }
        if f.keyframe {
            keyframes.push(pts.len());
        }
        pts.push(f.pts_us);
        body.extend_from_slice(&f.data);
    }
    if pts.is_empty() && r.is_sealed() {
        fail(&format!("{seg_key}: could not decrypt (epoch {} not in the keyring?)", r.key_epoch()));
    }
    let h = &r.header;
    let head = FramesHeader { h265: h.h265, width: h.width, height: h.height, start_wall_ms: h.start_wall_ms, pts, keyframes, bytes: body.len() };
    let mut out = std::io::stdout().lock();
    let _ = writeln!(out, "{}", serde_json::to_string(&head).expect("serializes"));
    let _ = out.write_all(&body);
}

fn publish(store: &Store, root: &Path, bucket: u64) {
    let mut raw = Vec::new();
    std::io::stdin().read_to_end(&mut raw).unwrap_or_else(|e| fail(&e.to_string()));
    let mut a: CloudAnalysis = serde_json::from_slice(&raw).unwrap_or_else(|e| fail(&format!("analysis: {e}")));
    if a.bucket != bucket {
        fail("bucket differs from the analysis");
    }
    a.updated_ms = device::now_ms();
    // The epoch the camera sealed this hour with (its manifest's), else the newest.
    let epoch = store.manifests().iter().find(|m| m.bucket == bucket).and_then(|m| m.segments.first().map(|s| s.epoch));
    let (epoch, key) = epoch
        .and_then(|e| store.epochs.get(&e).map(|k| (e, *k)))
        .or_else(|| store.epochs.iter().last().map(|(e, k)| (*e, *k)))
        .unwrap_or_else(|| fail("no epoch keys"));
    let env = cloud::seal_analysis(&store.camera, &store.device.identity.id(), epoch, &key, &a).unwrap_or_else(|e| fail(&e.to_string()));
    let dir = root.join("analysis").join(&store.camera);
    std::fs::create_dir_all(&dir).unwrap_or_else(|e| fail(&e.to_string()));
    let path = dir.join(format!("{bucket}.json"));
    let tmp = dir.join(format!(".{bucket}.json.part"));
    std::fs::write(&tmp, serde_json::to_vec(&env).expect("serializes")).and_then(|_| std::fs::rename(&tmp, &path)).unwrap_or_else(|e| fail(&e.to_string()));
}

fn main() {
    let mut args: Vec<String> = std::env::args().skip(1).collect();
    let mut opt = |name: &str| -> Option<String> {
        let i = args.iter().position(|a| a == name)?;
        if i + 1 >= args.len() {
            return None;
        }
        let v = args.remove(i + 1);
        args.remove(i);
        Some(v)
    };
    let store_dir = opt("--store").or_else(|| std::env::var("WB_CLOUD_DIR").ok()).map(PathBuf::from);
    let since: u64 = opt("--since").and_then(|s| s.parse().ok()).unwrap_or(0);
    let home = std::env::var_os("WB_ANALYZE_HOME").map(PathBuf::from).unwrap_or_else(|| {
        PathBuf::from(std::env::var_os("HOME").unwrap_or_default()).join(".config/whitebox/analyzer")
    });
    device::use_home(home);
    let cmd = args.first().cloned().unwrap_or_else(|| usage());
    if cmd == "join" {
        let link = args.get(1).cloned().unwrap_or_else(|| usage());
        let name = args.get(2).cloned().unwrap_or_else(|| "Whitebox PC".into());
        device::join_as(&link, &name, "wb-analyze").unwrap_or_else(|e| fail(&e));
        return;
    }
    let root = store_dir.unwrap_or_else(|| fail("no store: pass --store DIR or set WB_CLOUD_DIR"));
    if cmd == "camera-id" {
        let d = Device::load().unwrap_or_else(|e| fail(&e));
        let sig_pub = from_b64u(&d.pinned.camera.sig_pub).unwrap_or_else(|e| fail(&e.to_string()));
        println!("{}", key_id(&sig_pub));
        return;
    }
    if cmd == "status" {
        let d = Device::load().unwrap_or_else(|e| fail(&e));
        println!("device {} paired with '{}' ({})", d.identity.id(), d.pinned.camera.name, d.pinned.camera.id);
        match Store::open(&root) {
            Ok(s) => println!("keyring: can read epochs {:?}", s.epochs.keys().collect::<Vec<_>>()),
            Err(e) => println!("keyring: {e}"),
        }
        return;
    }
    let store = Store::open(&root).unwrap_or_else(|e| fail(&e));
    match cmd.as_str() {
        "segments" => segments(&store, since),
        "frames" => frames(&store, args.get(1).map(String::as_str).unwrap_or_else(|| usage())),
        "publish" => publish(&store, &root, args.get(1).and_then(|b| b.parse().ok()).unwrap_or_else(|| usage())),
        _ => usage(),
    }
}
