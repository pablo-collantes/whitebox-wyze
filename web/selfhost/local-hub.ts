// The Hub Durable Object's auth and cloud RPCs (worker/hub/Hub.ts) on node:sqlite,
// with the same CloudStorageStore and NonceStore. One difference: the relay's
// hub learns a camera's paired devices over the camera's WebSocket; here the
// camera publishes them itself (`PUT /api/cloud/devices`, WB_CLOUD_SERVER).

import { DatabaseSync, type SQLInputValue } from "node:sqlite";
import type { CloudCameraUsage, CloudListResponse, CloudObjectKind, CloudUsageResponse } from "../shared/api.ts";
import { type AuthPurpose, verifyCameraToken, verifyDeviceToken } from "../worker/auth/crypto.ts";
import { type CloudQuotaConfig, CloudStorageStore } from "../worker/cloud/store.ts";
import { NonceStore } from "../worker/hub/nonces.ts";

type CameraNonce = { n: string; t: number } | null | undefined;

/** A paired device as the camera publishes it (wb-proto `HubDevice`). */
export interface RegisteredDevice {
	id: string;
	/** X9.63 uncompressed P-256 point, b64u. */
	sig_pub: string;
}

/** User keep/discard feedback for an analyzer clip (especially Unsure clips). */
export interface ClipFeedback {
	camera: string;
	event_id: string;
	bucket: number;
	start_ms: number;
	end_ms: number;
	decision: "keep" | "discard";
	labels: string[];
	objects: string[];
	score: number;
	bbox: [number, number, number, number] | null;
	device: string;
	updated_ms: number;
}

/** Durable Object `SqlStorage` over node:sqlite (exec → cursor with toArray/one). */
export function sqlStorage(db: DatabaseSync): SqlStorage {
	return {
		exec(query: string, ...bindings: unknown[]) {
			const rows = db.prepare(query).all(...(bindings as SQLInputValue[]));
			return {
				toArray: () => rows,
				one: () => {
					if (rows.length !== 1) throw new Error(`expected exactly one row, got ${rows.length}`);
					return rows[0];
				},
				[Symbol.iterator]: () => rows[Symbol.iterator](),
			};
		},
	} as unknown as SqlStorage;
}

export class LocalHub {
	private readonly db: DatabaseSync;
	private readonly cloudStore: CloudStorageStore;
	private readonly nonces: NonceStore;

	constructor(dbPath: string, quota: CloudQuotaConfig) {
		this.db = new DatabaseSync(dbPath);
		this.db.exec("PRAGMA journal_mode = WAL");
		this.db.exec(
			"CREATE TABLE IF NOT EXISTS devices (camera TEXT PRIMARY KEY, devices TEXT NOT NULL, updated_ms INTEGER NOT NULL)",
		);
		this.db.exec(`CREATE TABLE IF NOT EXISTS clip_feedback (
			camera TEXT NOT NULL,
			event_id TEXT NOT NULL,
			bucket INTEGER NOT NULL,
			start_ms INTEGER NOT NULL,
			end_ms INTEGER NOT NULL,
			decision TEXT NOT NULL,
			labels TEXT NOT NULL,
			objects TEXT NOT NULL,
			score REAL NOT NULL,
			bbox TEXT,
			device TEXT NOT NULL,
			updated_ms INTEGER NOT NULL,
			PRIMARY KEY (camera, event_id)
		)`);
		this.db.exec("CREATE INDEX IF NOT EXISTS idx_clip_feedback_cam_updated ON clip_feedback (camera, updated_ms)");
		const sql = sqlStorage(this.db);
		this.cloudStore = new CloudStorageStore(sql, quota);
		this.nonces = new NonceStore(sql);
	}

	close(): void {
		this.db.close();
	}

	private devicesOf(camera: string): RegisteredDevice[] {
		const row = this.db.prepare("SELECT devices FROM devices WHERE camera = ?").get(camera) as { devices: string } | undefined;
		return row ? (JSON.parse(row.devices) as RegisteredDevice[]) : [];
	}

	private acceptCameraNonce(nonce?: CameraNonce): boolean {
		return !nonce || this.nonces.consume(nonce.n, nonce.t);
	}

	/** Replace `camera`'s paired devices: the ones whose tokens may read its backups. */
	async setDevices(camera: string, devices: RegisteredDevice[], nonce: CameraNonce): Promise<boolean> {
		if (!this.acceptCameraNonce(nonce)) return false;
		this.db
			.prepare("INSERT OR REPLACE INTO devices (camera, devices, updated_ms) VALUES (?, ?, ?)")
			.run(camera, JSON.stringify(devices), Date.now());
		return true;
	}

	// ── The Hub RPCs worker/routes/cloud.ts and worker/auth/middleware.ts call ──

	async verifyDevice(camera: string, token: string, purpose: AuthPurpose): Promise<string | null> {
		if (!camera) return null;
		const devices = this.devicesOf(camera);
		const verified = await verifyDeviceToken(token, camera, purpose, (id) => devices.find((d) => d.id === id)?.sig_pub ?? null);
		if (!verified || !this.nonces.consume(verified.nonce, verified.t)) return null;
		return verified.device;
	}

	async verifyCameraAuth(token: string): Promise<string | null> {
		const verified = await verifyCameraToken(token);
		if (!verified || !this.nonces.consume(verified.nonce, verified.t)) return null;
		return verified.camera;
	}

	async setCloudQuota(camera: string, requestedBytes: number, nonce?: CameraNonce) {
		if (!this.acceptCameraNonce(nonce)) return { ok: false as const };
		return { ok: true as const, ...this.cloudStore.setQuota(camera, requestedBytes) };
	}

	async cloudCommitPut(
		camera: string,
		nonce: CameraNonce,
		objKey: string,
		bytes: number,
		kind: CloudObjectKind,
		epoch: number,
		startMs: number,
		endMs: number,
		enforceQuota: boolean,
	) {
		if (!this.acceptCameraNonce(nonce)) return { status: "unauthorized" as const };
		return this.cloudStore.commitPut({ camera, objKey, bytes, kind, epoch, startMs, endMs, enforceQuota });
	}

	async cloudRecordDelete(camera: string, objKeys: string[], nonce?: CameraNonce) {
		if (!this.acceptCameraNonce(nonce)) return { ok: false as const };
		return { ok: true as const, ...this.cloudStore.recordDelete(camera, objKeys) };
	}

	async cloudListObjects(
		camera: string,
		prefix = "",
		limit = 2000,
		nonce?: CameraNonce,
		afterMs?: number,
		afterKey?: string,
	): Promise<CloudListResponse | null> {
		if (!this.acceptCameraNonce(nonce)) return null;
		return this.cloudStore.listObjects(camera, prefix, limit, afterMs, afterKey);
	}

	/** Save or update a paired device's Keep/Discard feedback on a clip. */
	saveClipFeedback(item: ClipFeedback): void {
		this.db
			.prepare(
				`INSERT OR REPLACE INTO clip_feedback
				 (camera, event_id, bucket, start_ms, end_ms, decision, labels, objects, score, bbox, device, updated_ms)
				 VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
			)
			.run(
				item.camera,
				item.event_id,
				item.bucket,
				item.start_ms,
				item.end_ms,
				item.decision,
				JSON.stringify(item.labels),
				JSON.stringify(item.objects),
				item.score,
				item.bbox ? JSON.stringify(item.bbox) : null,
				item.device,
				item.updated_ms,
			);
	}

	/** List user feedback decisions for `camera` (optionally since `sinceMs`). */
	listClipFeedback(camera: string, sinceMs = 0): ClipFeedback[] {
		const rows = this.db
			.prepare(
				`SELECT camera, event_id, bucket, start_ms, end_ms, decision, labels, objects, score, bbox, device, updated_ms
				 FROM clip_feedback WHERE camera = ? AND updated_ms >= ? ORDER BY updated_ms ASC`,
			)
			.all(camera, sinceMs) as Array<{
			camera: string;
			event_id: string;
			bucket: number;
			start_ms: number;
			end_ms: number;
			decision: "keep" | "discard";
			labels: string;
			objects: string;
			score: number;
			bbox: string | null;
			device: string;
			updated_ms: number;
		}>;
		return rows.map((r) => ({
			...r,
			labels: JSON.parse(r.labels) as string[],
			objects: JSON.parse(r.objects) as string[],
			bbox: r.bbox ? (JSON.parse(r.bbox) as [number, number, number, number]) : null,
		}));
	}

	/** Local analyzer/pruner deletion: remove objects from accounting without camera nonce. */
	pruneObjects(camera: string, objKeys: string[]): { deleted: number; used_bytes: number; quota_bytes: number } {
		return this.cloudStore.recordDelete(camera, objKeys);
	}

	/** Find orphaned `.wbthm` objects older than `minAgeMs` that have no matching `.wbrec` segment. */
	listOrphanThumbs(camera: string, minAgeMs = 5 * 60_000): string[] {
		const cutoff = Date.now() - minAgeMs;
		const rows = this.db
			.prepare(
				`SELECT t.obj_key
				 FROM cloud_objects t
				 WHERE t.camera = ? AND t.kind = 'thm' AND t.updated_ms < ?
				   AND NOT EXISTS (
				     SELECT 1 FROM cloud_objects s
				     WHERE s.camera = t.camera AND s.kind = 'seg' AND s.start_ms = t.start_ms
				   )`,
			)
			.all(camera, cutoff) as Array<{ obj_key: string }>;
		return rows.map((r) => r.obj_key);
	}

	async cloudCameraUsage(camera: string, nonce?: CameraNonce): Promise<CloudCameraUsage | null> {
		if (!this.acceptCameraNonce(nonce)) return null;
		return this.cloudStore.cameraUsage(camera);
	}

	async cloudUsageForDevice(deviceId: string): Promise<CloudUsageResponse> {
		const rows = this.db.prepare("SELECT camera, devices FROM devices ORDER BY camera").all() as {
			camera: string;
			devices: string;
		}[];
		const cameras: CloudCameraUsage[] = [];
		for (const row of rows) {
			if ((JSON.parse(row.devices) as RegisteredDevice[]).some((d) => d.id === deviceId)) {
				cameras.push(this.cloudStore.cameraUsage(row.camera));
			}
		}
		return {
			total_used_bytes: cameras.reduce((n, c) => n + c.used_bytes, 0),
			total_quota_bytes: cameras.reduce((n, c) => n + c.quota_bytes, 0),
			cameras,
		};
	}
}
