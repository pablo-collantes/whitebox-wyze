// Self-hosted whitebox cloud storage: the relay's own `/api/cloud/*` routes
// (worker/routes/cloud.ts, unchanged) with R2 swapped for a local disk
// (FsBucket) and the Hub Durable Object for node:sqlite (LocalHub).
//
// Differences from the relay:
// - Only cameras named in `allowedCameras` may upload (the relay takes any
//   camera key), so a public hostname can't be used to fill the disk.
// - `PUT /api/cloud/devices`: the camera publishes its paired devices here,
//   which the relay's hub learns over the camera's WebSocket instead.
// - `GET /api/cloud/analysis`: what this computer's detector found in the
//   backups (selfhost/analyzer), sealed with the camera's epoch keys like the
//   manifests, so this server can't read it either.

import { readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { Hono } from "hono";
import { createMiddleware } from "hono/factory";
import { safeEqual, verifyCameraToken } from "../worker/auth/crypto.ts";
import { extractCameraToken, extractDeviceToken } from "../worker/auth/headers.ts";
import { requireCameraLocal } from "../worker/auth/middleware.ts";
import { r2KeyFor, validateCloudKey } from "../worker/cloud/keys.ts";
import type { AppEnv, Bindings } from "../worker/env.ts";
import { jsonError } from "../worker/lib/http.ts";
import { cloudRoutes } from "../worker/routes/cloud.ts";
import { DiskFull, type FsBucket, TooLarge } from "./fs-bucket.ts";
import type { ClipFeedback, LocalHub, RegisteredDevice } from "./local-hub.ts";

export interface SelfHostOptions {
	bucket: FsBucket;
	hub: LocalHub;
	/** Camera ids (`key_id` of the identity key, as the camera logs it) allowed to upload. */
	allowedCameras: ReadonlySet<string>;
	quotaMb: number;
	/** A camera still on the relay's legacy bearer token: its name and token. */
	legacy?: { cameraId: string; token: string };
	/** Where the analyzer writes `<camera>/<hour bucket>.json` (default: none, the route lists nothing). */
	analysisDir?: string;
	/** Local-only secret token required for `POST /internal/prune` (written 0600 inside WB_CLOUD_DIR). */
	internalToken?: string;
	log?: (line: string) => void;
}

const MAX_ANALYSIS_ITEMS = 24 * 120;

/** The sealed analyses of `camera` for hour buckets from `sinceBucket`, oldest first. */
function readAnalyses(dir: string | undefined, camera: string, sinceBucket: number): unknown[] {
	if (!dir) return [];
	let names: string[];
	try {
		names = readdirSync(join(dir, camera));
	} catch {
		return [];
	}
	const buckets = names
		.map((n) => /^(\d{1,10})\.json$/.exec(n)?.[1])
		.filter((b): b is string => b !== undefined && Number(b) >= sinceBucket)
		.map(Number)
		.sort((a, b) => a - b)
		.slice(-MAX_ANALYSIS_ITEMS);
	const out: unknown[] = [];
	for (const b of buckets) {
		try {
			out.push(JSON.parse(readFileSync(join(dir, camera, `${b}.json`), "utf8")));
		} catch {
			// Being rewritten right now (it is renamed into place) or unreadable: skip it.
		}
	}
	return out;
}

const MAX_DEVICES = 64;
const MAX_DEVICES_BODY = 64 * 1024;
const B64U = /^[A-Za-z0-9_-]{1,200}$/;
const EVENT_ID = /^[A-Za-z0-9:_-]{1,80}$/;

function parseFeedback(raw: unknown, device: string): ClipFeedback | null {
	if (typeof raw !== "object" || raw === null) return null;
	const o = raw as Record<string, unknown>;
	const camera = typeof o.camera === "string" ? o.camera : "";
	const event_id = typeof o.event_id === "string" ? o.event_id : "";
	const bucket = Number(o.bucket);
	const start_ms = Number(o.start_ms);
	const end_ms = Number(o.end_ms);
	const decision = o.decision === "keep" || o.decision === "discard" ? o.decision : null;
	if (!B64U.test(camera) || !EVENT_ID.test(event_id) || !decision) return null;
	if (!Number.isFinite(bucket) || !Number.isFinite(start_ms) || !Number.isFinite(end_ms) || end_ms < start_ms) return null;
	const labels = Array.isArray(o.labels)
		? o.labels.filter((x): x is string => typeof x === "string" && x.length <= 24).slice(0, 8)
		: [];
	const objects = Array.isArray(o.objects)
		? o.objects.filter((x): x is string => typeof x === "string" && x.length <= 32).slice(0, 8)
		: [];
	const scoreNum = Number(o.score ?? 0);
	const score = Number.isFinite(scoreNum) ? Math.max(0, Math.min(1, scoreNum)) : 0;
	let bbox: [number, number, number, number] | null = null;
	if (Array.isArray(o.bbox) && o.bbox.length === 4 && o.bbox.every((v) => typeof v === "number" && Number.isFinite(v))) {
		bbox = [o.bbox[0], o.bbox[1], o.bbox[2], o.bbox[3]];
	}
	return {
		camera,
		event_id,
		bucket: Math.floor(bucket),
		start_ms: Math.floor(start_ms),
		end_ms: Math.floor(end_ms),
		decision,
		labels,
		objects,
		score,
		bbox,
		device,
		updated_ms: Date.now(),
	};
}

function parseDevices(raw: unknown): RegisteredDevice[] | null {
	if (typeof raw !== "object" || raw === null) return null;
	const list = (raw as { devices?: unknown }).devices;
	if (!Array.isArray(list) || list.length > MAX_DEVICES) return null;
	const out: RegisteredDevice[] = [];
	for (const d of list) {
		const { id, sig_pub } = (d ?? {}) as { id?: unknown; sig_pub?: unknown };
		if (typeof id !== "string" || typeof sig_pub !== "string" || !B64U.test(id) || !B64U.test(sig_pub)) return null;
		out.push({ id, sig_pub });
	}
	return out;
}

export function createSelfHostApp(opts: SelfHostOptions) {
	const log = opts.log ?? ((line: string) => console.log(line));
	const env = {
		RECORDINGS: opts.bucket,
		HUB: { idFromName: () => ({}), get: () => opts.hub },
		CAMERA_ID: opts.legacy?.cameraId ?? "",
		CAMERA_TOKEN: opts.legacy?.token ?? "",
		DEFAULT_CLOUD_QUOTA_MB: String(opts.quotaMb),
		MAX_CLOUD_QUOTA_MB: String(opts.quotaMb),
	} as unknown as Bindings;

	const refused = new Set<string>();
	/** Turn away any camera not on the list before it can send a byte of body. */
	const onlyOurCameras = createMiddleware<AppEnv>(async (c, next) => {
		const token = extractCameraToken(c.req.raw);
		if (token) {
			const v = await verifyCameraToken(token);
			if (!v) return jsonError(c, "unauthorized", 401);
			if (!opts.allowedCameras.has(v.camera)) {
				if (!refused.has(v.camera)) {
					refused.add(v.camera);
					log(`refused camera ${v.camera}: not in WB_CLOUD_CAMERAS`);
				}
				return jsonError(c, "this camera may not use this server", 403);
			}
		} else if (
			!(c.req.header("Authorization") ?? "").startsWith("Bearer ") &&
			c.req.method !== "GET" &&
			c.req.path !== "/api/cloud/feedback"
		) {
			// Devices only read, except submitting clip feedback (verified by route).
			return jsonError(c, "unauthorized", 401);
		}
		await next();
	});

	const api = new Hono<AppEnv>()
		.use(async (c, next) => {
			await next();
			c.header("Cache-Control", "no-store");
		})
		.use("/cloud/*", onlyOurCameras)
		.put("/cloud/devices", requireCameraLocal, async (c) => {
			const auth = c.get("cameraAuth");
			const len = Number(c.req.header("Content-Length") ?? "0");
			if (!(len > 0 && len <= MAX_DEVICES_BODY)) return jsonError(c, "invalid devices", 400);
			const devices = parseDevices(await c.req.json().catch(() => null));
			if (!devices) return jsonError(c, "invalid devices", 400);
			if (!(await opts.hub.setDevices(auth.camera, devices, auth.nonce))) return jsonError(c, "unauthorized", 401);
			log(`camera ${auth.camera}: ${devices.length} paired device(s) may read its backups`);
			return c.json({ devices: devices.length });
		})
		.get("/cloud/analysis", async (c) => {
			const camera = c.req.query("camera") ?? "";
			const since = Number(c.req.query("since") ?? "0");
			const devToken = extractDeviceToken(c.req.raw);
			if (!B64U.test(camera) || !devToken || !(await opts.hub.verifyDevice(camera, devToken, "cloud"))) {
				return jsonError(c, "unauthorized", 401);
			}
			const sinceBucket = Number.isFinite(since) && since > 0 ? Math.floor(since / 3_600_000) : 0;
			return c.json({ items: readAnalyses(opts.analysisDir, camera, sinceBucket) });
		})
		.get("/cloud/feedback", async (c) => {
			const camera = c.req.query("camera") ?? "";
			const since = Number(c.req.query("since") ?? "0");
			const devToken = extractDeviceToken(c.req.raw);
			if (!B64U.test(camera) || !devToken || !(await opts.hub.verifyDevice(camera, devToken, "cloud"))) {
				return jsonError(c, "unauthorized", 401);
			}
			const sinceMs = Number.isFinite(since) && since > 0 ? Math.floor(since) : 0;
			return c.json({ items: opts.hub.listClipFeedback(camera, sinceMs) });
		})
		.post("/cloud/feedback", async (c) => {
			const devToken = extractDeviceToken(c.req.raw);
			if (!devToken) return jsonError(c, "unauthorized", 401);
			const raw = await c.req.json().catch(() => null);
			const camera = typeof (raw as { camera?: unknown } | null)?.camera === "string" ? (raw as { camera: string }).camera : "";
			if (!B64U.test(camera)) return jsonError(c, "invalid feedback", 400);
			const device = await opts.hub.verifyDevice(camera, devToken, "cloud");
			if (!device) return jsonError(c, "unauthorized", 401);
			const item = parseFeedback(raw, device);
			if (!item) return jsonError(c, "invalid feedback", 400);
			opts.hub.saveClipFeedback(item);
			log(`feedback camera=${item.camera} event=${item.event_id} decision=${item.decision} by=${device}`);
			return c.json({ ok: true, event_id: item.event_id, decision: item.decision });
		})
		.route("/cloud", cloudRoutes)
		.all("*", (c) => jsonError(c, "not found", 404));

	const app = new Hono<AppEnv>()
		.get("/healthz", (c) => c.json({ ok: true, free_bytes: opts.bucket.freeBytes() }))
		.post("/internal/prune", async (c) => {
			if (!opts.internalToken) return jsonError(c, "not found", 404);
			const provided = c.req.header("X-WB-Internal-Token") ?? "";
			if (!(await safeEqual(provided, opts.internalToken))) return jsonError(c, "unauthorized", 401);
			const body = (await c.req.json().catch(() => null)) as {
				camera?: unknown;
				keys?: unknown;
				prune_orphan_thumbs?: unknown;
			} | null;
			const camera = typeof body?.camera === "string" ? body.camera : "";
			if (!B64U.test(camera)) return jsonError(c, "invalid camera", 400);
			const rawKeys = Array.isArray(body?.keys) ? body.keys : [];
			if (rawKeys.length > 2000) return jsonError(c, "too many keys", 400);
			const keys: string[] = [];
			for (const k of rawKeys) {
				if (typeof k !== "string" || !validateCloudKey(k)) return jsonError(c, "invalid key", 400);
				keys.push(k);
			}
			const orphanKeys = body?.prune_orphan_thumbs === true ? opts.hub.listOrphanThumbs(camera) : [];
			const allKeys = Array.from(new Set([...keys, ...orphanKeys]));
			const res = opts.hub.pruneObjects(camera, allKeys);
			if (allKeys.length > 0) {
				await opts.bucket.delete(allKeys.map((k) => r2KeyFor(camera, k)));
				log(
					`prune camera=${camera}: deleted ${res.deleted} objects (${orphanKeys.length} orphan thumbs), used ${(res.used_bytes / 1048576).toFixed(1)} MB / ${(res.quota_bytes / 1048576).toFixed(1)} MB`,
				);
			}
			return c.json({
				deleted: res.deleted,
				orphan_thumbs_deleted: orphanKeys.length,
				used_bytes: res.used_bytes,
				quota_bytes: res.quota_bytes,
			});
		})
		.route("/api", api)
		.all("*", (c) => c.text("not found\n", 404));

	app.onError((err, c) => {
		if (err instanceof TooLarge) return jsonError(c, "object too large", 413);
		if (err instanceof DiskFull) return jsonError(c, "disk almost full", 507);
		log(`error: ${err.stack ?? err}`);
		return jsonError(c, "internal error", 500);
	});

	return { fetch: (req: Request) => app.fetch(req, env) };
}
