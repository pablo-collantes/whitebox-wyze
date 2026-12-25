// Entry point: `node selfhost/server.ts` (from web/). Configured by environment
// (see selfhost/README.md); stores everything under WB_CLOUD_DIR.

import { randomBytes } from "node:crypto";
import { chmodSync, existsSync, readFileSync, writeFileSync } from "node:fs";
import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import { join } from "node:path";
import { Readable } from "node:stream";
import { pipeline } from "node:stream/promises";
import { MAX_CLOUD_OBJECT_BYTES } from "../worker/cloud/keys.ts";
import { createSelfHostApp } from "./app.ts";
import { FsBucket } from "./fs-bucket.ts";
import { LocalHub } from "./local-hub.ts";

const env = (k: string) => process.env[k]?.trim() || undefined;
const num = (k: string, d: number) => {
	const v = Number(env(k));
	return Number.isFinite(v) && v > 0 ? v : d;
};
const log = (line: string) => console.log(line);

const dir = env("WB_CLOUD_DIR");
if (!dir || !existsSync(dir)) {
	// Never create it: a missing directory usually means the disk isn't mounted,
	// and writing to the empty mount point would fill the system disk.
	console.error(`WB_CLOUD_DIR ${dir ?? "(unset)"} does not exist; is the disk mounted?`);
	process.exit(1);
}
const [host, port] = (env("WB_CLOUD_LISTEN") ?? "127.0.0.1:8790").split(/:(?=\d+$)/);
const quotaMb = num("WB_CLOUD_QUOTA_MB", 102_400);
const allowedCameras = new Set((env("WB_CLOUD_CAMERAS") ?? "").split(/[\s,]+/).filter(Boolean));
const legacyFile = env("WB_CLOUD_LEGACY_TOKEN_FILE");
const legacy = legacyFile
	? { cameraId: env("WB_CLOUD_LEGACY_CAMERA_ID") ?? "pan", token: readFileSync(legacyFile, "utf8").trim() }
	: undefined;

const bucket = new FsBucket({
	root: dir,
	maxObjectBytes: MAX_CLOUD_OBJECT_BYTES,
	reserveBytes: num("WB_CLOUD_RESERVE_MB", 20_480) * 1024 * 1024,
});
const hub = new LocalHub(join(dir, "index.sqlite"), { defaultQuotaMb: String(quotaMb), maxQuotaMb: String(quotaMb) });
const internalTokenPath = join(dir, ".internal-token");
const internalToken = randomBytes(32).toString("hex");
writeFileSync(internalTokenPath, `${internalToken}\n`, { mode: 0o600 });
chmodSync(internalTokenPath, 0o600);
const app = createSelfHostApp({
	bucket,
	hub,
	allowedCameras,
	quotaMb,
	legacy,
	analysisDir: join(dir, "analysis"),
	internalToken,
	log,
});

/** node:http ⇄ fetch Request/Response, streaming both bodies. */
async function handle(req: IncomingMessage, res: ServerResponse): Promise<void> {
	const started = Date.now();
	const headers = new Headers();
	for (const [k, v] of Object.entries(req.headers)) {
		if (v !== undefined) headers.set(k, Array.isArray(v) ? v.join(", ") : v);
	}
	const hasBody = req.method !== "GET" && req.method !== "HEAD";
	const request = new Request(`http://${req.headers.host ?? "localhost"}${req.url ?? "/"}`, {
		method: req.method,
		headers,
		body: hasBody ? (Readable.toWeb(req) as ReadableStream) : undefined,
		duplex: "half",
	} as RequestInit);
	const response = await app.fetch(request);
	res.writeHead(response.status, Object.fromEntries(response.headers));
	if (response.body && req.method !== "HEAD") {
		await pipeline(Readable.fromWeb(response.body as import("node:stream/web").ReadableStream), res);
	} else {
		res.end();
	}
	log(`${req.method} ${req.url} ${response.status} ${req.headers["content-length"] ?? "-"}B ${Date.now() - started}ms`);
}

const server = createServer((req, res) => {
	handle(req, res).catch((e) => {
		log(`request failed: ${e?.stack ?? e}`);
		if (!res.headersSent) res.writeHead(500, { "Content-Type": "application/json" });
		res.end();
	});
});
server.requestTimeout = 10 * 60_000;
server.listen(Number(port), host, () => {
	const cams = allowedCameras.size ? [...allowedCameras].join(", ") : "none yet (set WB_CLOUD_CAMERAS)";
	log(`whitebox cloud storage on http://${host}:${port}: ${dir}, ${quotaMb} MiB per camera; cameras: ${cams}`);
});

for (const sig of ["SIGTERM", "SIGINT"] as const) {
	process.on(sig, () => {
		server.close();
		hub.close();
		process.exit(0);
	});
}
