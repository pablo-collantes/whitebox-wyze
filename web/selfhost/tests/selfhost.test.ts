// Self-hosted cloud storage: the relay's cloud routes on FsBucket + LocalHub,
// driven with real camera and device tokens (worker/auth/crypto.ts format).
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { keyId } from "../../worker/auth/crypto.ts";
import { toBase64Url } from "../../worker/lib/base64.ts";
import { createSelfHostApp } from "../app.ts";
import { FsBucket } from "../fs-bucket.ts";
import { LocalHub } from "../local-hub.ts";

const enc = new TextEncoder();
const GiB = 1024 * 1024 * 1024;

interface Key {
	kp: CryptoKeyPair;
	pub: string;
	id: string;
}

async function makeKey(): Promise<Key> {
	const kp = (await crypto.subtle.generateKey({ name: "ECDSA", namedCurve: "P-256" }, true, ["sign", "verify"])) as CryptoKeyPair;
	const raw = new Uint8Array(await crypto.subtle.exportKey("raw", kp.publicKey));
	return { kp, pub: toBase64Url(raw), id: await keyId(raw) };
}

async function token(k: Key, context: string, claims: Record<string, unknown>): Promise<string> {
	const n = toBase64Url(crypto.getRandomValues(new Uint8Array(12)));
	const payload = toBase64Url(enc.encode(JSON.stringify({ ...claims, t: Date.now(), n })));
	const sig = await crypto.subtle.sign({ name: "ECDSA", hash: "SHA-256" }, k.kp.privateKey, enc.encode(`${context}\0${payload}`));
	return `${payload}.${toBase64Url(new Uint8Array(sig))}`;
}
const cameraAuth = async (cam: Key) => `WhiteboxCamera ${await token(cam, "whitebox.v2 camera-auth", { k: cam.pub })}`;
const deviceAuth = async (dev: Key, camera: string, p = "cloud") =>
	`Whitebox ${await token(dev, "whitebox.v2 hub-auth", { d: dev.id, c: camera, p })}`;

function setup(maxObjectBytes = 96 * 1024 * 1024) {
	const dir = mkdtempSync(join(tmpdir(), "wb-selfhost-"));
	const bucket = new FsBucket({ root: dir, maxObjectBytes, reserveBytes: 0 });
	const hub = new LocalHub(join(dir, "index.sqlite"), { defaultQuotaMb: "102400", maxQuotaMb: "102400" });
	return { dir, bucket, hub };
}

function files(dir: string): string[] {
	const root = join(dir, "objects");
	return existsSync(root) ? (readdirSync(root, { recursive: true }) as string[]).filter((f) => /\.\w+$/.test(f)) : [];
}

test("refuses cameras that aren't on the list before reading the upload", async () => {
	const { dir, bucket, hub } = setup();
	const stranger = await makeKey();
	const app = createSelfHostApp({ bucket, hub, allowedCameras: new Set(), quotaMb: 102400, log: () => {} });
	const res = await app.fetch(
		new Request("http://x/api/cloud/object?key=1/a.wbrec", {
			method: "PUT",
			headers: { Authorization: await cameraAuth(stranger), "Content-Length": "4" },
			body: "abcd",
		}),
	);
	assert.equal(res.status, 403);
	assert.deepEqual(files(dir), []);
	hub.close();
	rmSync(dir, { recursive: true });
});

test("camera uploads; its paired devices read, others can't", async () => {
	const { dir, bucket, hub } = setup();
	const cam = await makeKey();
	const phone = await makeKey();
	const stranger = await makeKey();
	const app = createSelfHostApp({ bucket, hub, allowedCameras: new Set([cam.id]), quotaMb: 102400, log: () => {} });
	const call = async (method: string, path: string, auth: string, body?: BodyInit, headers: Record<string, string> = {}) =>
		app.fetch(new Request(`http://x${path}`, { method, headers: { Authorization: auth, ...headers }, body }));
	const json = (body: unknown) => {
		const s = JSON.stringify(body);
		return { body: s, headers: { "Content-Type": "application/json", "Content-Length": String(enc.encode(s).length) } };
	};

	// Quota: the camera asks for 200 GiB, the server caps it at 100 GiB.
	const q = json({ quota_bytes: 200 * GiB });
	let res = await call("PUT", "/api/cloud/quota", await cameraAuth(cam), q.body, q.headers);
	assert.equal(res.status, 200);
	assert.equal(((await res.json()) as { quota_bytes: number }).quota_bytes, 100 * GiB);

	// Before the camera publishes its devices, nobody can read.
	res = await call("GET", `/api/cloud/list?camera=${cam.id}`, await deviceAuth(phone, cam.id));
	assert.equal(res.status, 401);

	const d = json({ devices: [{ id: phone.id, sig_pub: phone.pub }] });
	res = await call("PUT", "/api/cloud/devices", await cameraAuth(cam), d.body, d.headers);
	assert.equal(res.status, 200);

	res = await call("PUT", "/api/cloud/keyring", await cameraAuth(cam), '{"v":1}', { "Content-Length": "7" });
	assert.equal(res.status, 200);

	const seg = crypto.getRandomValues(new Uint8Array(5000));
	res = await call("PUT", "/api/cloud/object?key=493000/1774800000000.wbrec", await cameraAuth(cam), seg, {
		"Content-Length": "5000",
		"X-WB-Kind": "seg",
		"X-WB-Epoch": "0",
		"X-WB-Start": "1774800000000",
		"X-WB-End": "1774800060000",
	});
	assert.equal(res.status, 200);
	assert.equal(((await res.json()) as { bytes: number }).bytes, 5000);
	assert.deepEqual(files(dir).sort(), [`${cam.id}/493000/1774800000000.wbrec`, `${cam.id}/keyring.json`].sort());

	// The phone reads the keyring, the listing and a byte range of the segment.
	res = await call("GET", `/api/cloud/keyring?camera=${cam.id}`, await deviceAuth(phone, cam.id));
	assert.equal(await res.text(), '{"v":1}');
	res = await call("GET", `/api/cloud/list?camera=${cam.id}`, await deviceAuth(phone, cam.id));
	const list = (await res.json()) as { objects: { key: string; start_ms: number }[]; used_bytes: number };
	assert.equal(list.objects.find((o) => o.key.endsWith(".wbrec"))?.start_ms, 1774800000000);
	assert.equal(list.used_bytes, 5007);
	res = await call("GET", `/api/cloud/object?camera=${cam.id}&key=493000/1774800000000.wbrec`, await deviceAuth(phone, cam.id), undefined, {
		Range: "bytes=100-199",
	});
	assert.equal(res.status, 206);
	assert.deepEqual(new Uint8Array(await res.arrayBuffer()), seg.slice(100, 200));

	// A stranger, a replayed token and a token for another purpose are refused.
	res = await call("GET", `/api/cloud/list?camera=${cam.id}`, await deviceAuth(stranger, cam.id));
	assert.equal(res.status, 401);
	const once = await deviceAuth(phone, cam.id);
	assert.equal((await call("GET", `/api/cloud/keyring?camera=${cam.id}`, once)).status, 200);
	assert.equal((await call("GET", `/api/cloud/keyring?camera=${cam.id}`, once)).status, 401);
	res = await call("GET", `/api/cloud/keyring?camera=${cam.id}`, await deviceAuth(phone, cam.id, "ws"));
	assert.equal(res.status, 401);
	// Devices never write.
	res = await call("PUT", "/api/cloud/object?key=1/x.wbrec", await deviceAuth(phone, cam.id), "zz", { "Content-Length": "2" });
	assert.equal(res.status, 401);

	// Delete frees the file and the accounting.
	const del = json({ keys: ["493000/1774800000000.wbrec"] });
	res = await call("POST", "/api/cloud/delete", await cameraAuth(cam), del.body, del.headers);
	assert.equal(((await res.json()) as { deleted: number }).deleted, 1);
	assert.deepEqual(files(dir), [`${cam.id}/keyring.json`]);

	// Unpairing the phone takes its access away.
	const none = json({ devices: [] });
	await call("PUT", "/api/cloud/devices", await cameraAuth(cam), none.body, none.headers);
	res = await call("GET", `/api/cloud/keyring?camera=${cam.id}`, await deviceAuth(phone, cam.id));
	assert.equal(res.status, 401);

	hub.close();
	rmSync(dir, { recursive: true });
});

test("paired devices list the analyzer's sealed findings; others can't", async () => {
	const { dir, bucket, hub } = setup();
	const cam = await makeKey();
	const phone = await makeKey();
	const stranger = await makeKey();
	const analysisDir = join(dir, "analysis");
	const app = createSelfHostApp({ bucket, hub, allowedCameras: new Set([cam.id]), quotaMb: 102400, analysisDir, log: () => {} });
	const s = JSON.stringify({ devices: [{ id: phone.id, sig_pub: phone.pub }] });
	let res = await app.fetch(
		new Request("http://x/api/cloud/devices", {
			method: "PUT",
			headers: { Authorization: await cameraAuth(cam), "Content-Type": "application/json", "Content-Length": String(enc.encode(s).length) },
			body: s,
		}),
	);
	assert.equal(res.status, 200);
	mkdirSync(join(analysisDir, cam.id), { recursive: true });
	for (const b of [499000, 499001, 499002]) writeFileSync(join(analysisDir, cam.id, `${b}.json`), JSON.stringify({ v: 1, bucket: b, blob: "x" }));
	writeFileSync(join(analysisDir, cam.id, ".499003.json.part"), "half written");
	const get = async (who: Key, q: string) =>
		app.fetch(new Request(`http://x/api/cloud/analysis?${q}`, { headers: { Authorization: await deviceAuth(who, cam.id) } }));

	res = await get(phone, `camera=${cam.id}&since=${499001 * 3_600_000 + 5}`);
	assert.equal(res.status, 200);
	const items = ((await res.json()) as { items: { bucket: number }[] }).items;
	assert.deepEqual(items.map((i) => i.bucket), [499001, 499002]);

	assert.equal((await get(stranger, `camera=${cam.id}`)).status, 401);
	assert.equal((await get(phone, "camera=../../etc")).status, 401);
	hub.close();
	rmSync(dir, { recursive: true });
});

test("an upload over the object cap is refused and leaves nothing behind", async () => {
	const { dir, bucket, hub } = setup(1000);
	const cam = await makeKey();
	const app = createSelfHostApp({ bucket, hub, allowedCameras: new Set([cam.id]), quotaMb: 102400, log: () => {} });
	const res = await app.fetch(
		new Request("http://x/api/cloud/object?key=1/big.wbrec", {
			method: "PUT",
			headers: { Authorization: await cameraAuth(cam), "Content-Length": "2000", "X-WB-Kind": "seg" },
			body: new Uint8Array(2000),
		}),
	);
	assert.equal(res.status, 413);
	assert.deepEqual(files(dir), []);
	assert.deepEqual(readdirSync(join(dir, "objects"), { recursive: true }).filter((f) => String(f).endsWith(".part")), []);
	hub.close();
	rmSync(dir, { recursive: true });
});

test("list cursor pagination, clip feedback, and authenticated internal pruning", async () => {
	const { dir, bucket, hub } = setup();
	const cam = await makeKey();
	const phone = await makeKey();
	const stranger = await makeKey();
	const internalToken = "secret-prune-token-123";
	const app = createSelfHostApp({
		bucket,
		hub,
		allowedCameras: new Set([cam.id]),
		quotaMb: 102400,
		internalToken,
		log: () => {},
	});
	const s = JSON.stringify({ devices: [{ id: phone.id, sig_pub: phone.pub }] });
	assert.equal(
		(
			await app.fetch(
				new Request("http://x/api/cloud/devices", {
					method: "PUT",
					headers: { Authorization: await cameraAuth(cam), "Content-Type": "application/json", "Content-Length": String(enc.encode(s).length) },
					body: s,
				}),
			)
		).status,
		200,
	);

	// Upload 3 segments + 1 orphan thumbnail
	for (const [i, st] of [1000, 2000, 3000].entries()) {
		const res = await app.fetch(
			new Request(`http://x/api/cloud/object?key=segs/1/${st}-${st + 500}.wbrec`, {
				method: "PUT",
				headers: {
					Authorization: await cameraAuth(cam),
					"Content-Length": "4",
					"X-WB-Kind": "seg",
					"X-WB-Start": String(st),
					"X-WB-End": String(st + 500),
				},
				body: `seg${i}`,
			}),
		);
		assert.equal(res.status, 200);
	}

	// Cursor pagination: limit=2 returns first 2, then after_ms/after_key returns 3rd
	let res = await app.fetch(
		new Request(`http://x/api/cloud/list?camera=${cam.id}&limit=2`, {
			headers: { Authorization: await deviceAuth(phone, cam.id) },
		}),
	);
	assert.equal(res.status, 200);
	const page1 = (await res.json()) as { objects: { key: string; start_ms: number }[] };
	assert.equal(page1.objects.length, 2);
	const last = page1.objects[1];
	res = await app.fetch(
		new Request(
			`http://x/api/cloud/list?camera=${cam.id}&limit=2&after_ms=${last.start_ms}&after_key=${encodeURIComponent(last.key)}`,
			{ headers: { Authorization: await deviceAuth(phone, cam.id) } },
		),
	);
	assert.equal(res.status, 200);
	const page2 = (await res.json()) as { objects: { key: string; start_ms: number }[] };
	assert.equal(page2.objects.length, 1);
	assert.equal(page2.objects[0].start_ms, 3000);

	// Feedback: paired phone can submit keep/discard; stranger is refused
	const fbBody = JSON.stringify({
		camera: cam.id,
		event_id: "499001:1796403605000",
		bucket: 499001,
		start_ms: 1796403605000,
		end_ms: 1796403612000,
		decision: "keep",
		labels: ["pet"],
		objects: ["cat"],
		score: 0.34,
		bbox: [0.4, 0.5, 0.1, 0.12],
	});
	res = await app.fetch(
		new Request("http://x/api/cloud/feedback", {
			method: "POST",
			headers: { Authorization: await deviceAuth(stranger, cam.id), "Content-Type": "application/json" },
			body: fbBody,
		}),
	);
	assert.equal(res.status, 401);
	res = await app.fetch(
		new Request("http://x/api/cloud/feedback", {
			method: "POST",
			headers: { Authorization: await deviceAuth(phone, cam.id), "Content-Type": "application/json" },
			body: fbBody,
		}),
	);
	assert.equal(res.status, 200);
	res = await app.fetch(
		new Request(`http://x/api/cloud/feedback?camera=${cam.id}`, {
			headers: { Authorization: await deviceAuth(phone, cam.id) },
		}),
	);
	assert.equal(res.status, 200);
	const fbList = (await res.json()) as { items: { event_id: string; decision: string; labels: string[] }[] };
	assert.equal(fbList.items.length, 1);
	assert.equal(fbList.items[0].event_id, "499001:1796403605000");
	assert.equal(fbList.items[0].decision, "keep");
	assert.deepEqual(fbList.items[0].labels, ["pet"]);

	// Internal prune: requires internalToken, removes files and accounting
	res = await app.fetch(
		new Request("http://x/internal/prune", {
			method: "POST",
			headers: { "Content-Type": "application/json" },
			body: JSON.stringify({ camera: cam.id, keys: ["segs/1/1000-1500.wbrec"] }),
		}),
	);
	assert.equal(res.status, 401);
	res = await app.fetch(
		new Request("http://x/internal/prune", {
			method: "POST",
			headers: { "Content-Type": "application/json", "X-WB-Internal-Token": internalToken },
			body: JSON.stringify({ camera: cam.id, keys: ["segs/1/1000-1500.wbrec"] }),
		}),
	);
	assert.equal(res.status, 200);
	const pruned = (await res.json()) as { deleted: number; used_bytes: number };
	assert.equal(pruned.deleted, 1);
	assert.equal(pruned.used_bytes, 8);
	assert.equal(files(dir).length, 2);

	hub.close();
	rmSync(dir, { recursive: true });
});

test("the server streams a 3 MB segment through node:http", async () => {
	const dir = mkdtempSync(join(tmpdir(), "wb-selfhost-"));
	const cam = await makeKey();
	const port = 20000 + Math.floor(Math.random() * 20000);
	const child = spawn(process.execPath, [join(import.meta.dirname, "..", "server.ts")], {
		env: { ...process.env, WB_CLOUD_DIR: dir, WB_CLOUD_LISTEN: `127.0.0.1:${port}`, WB_CLOUD_CAMERAS: cam.id, WB_CLOUD_RESERVE_MB: "1" },
		stdio: ["ignore", "pipe", "inherit"],
	});
	try {
		await new Promise<void>((resolve, reject) => {
			child.stdout!.on("data", (b: Buffer) => b.toString().includes("whitebox cloud storage on") && resolve());
			child.on("exit", (code) => reject(new Error(`server exited ${code}`)));
		});
		const base = `http://127.0.0.1:${port}`;
		const big = new Uint8Array(3 * 1024 * 1024);
		for (let i = 0; i < big.length; i += 65536) crypto.getRandomValues(big.subarray(i, i + 65536));
		let res = await fetch(`${base}/api/cloud/object?key=9/big.wbrec`, {
			method: "PUT",
			headers: { Authorization: await cameraAuth(cam), "X-WB-Kind": "seg", "X-WB-Start": "1", "X-WB-End": "2" },
			body: big,
		});
		assert.equal(res.status, 200);
		assert.deepEqual(new Uint8Array(readFileSync(join(dir, "objects", cam.id, "9", "big.wbrec"))), big);
		res = await fetch(`${base}/api/cloud/object?key=9/big.wbrec`, {
			headers: { Authorization: await cameraAuth(cam), Range: "bytes=2000000-2000009" },
		});
		assert.equal(res.status, 206);
		assert.deepEqual(new Uint8Array(await res.arrayBuffer()), big.slice(2000000, 2000010));
		res = await fetch(`${base}/healthz`);
		assert.equal(res.status, 200);
	} finally {
		child.kill("SIGTERM");
		rmSync(dir, { recursive: true });
	}
});
