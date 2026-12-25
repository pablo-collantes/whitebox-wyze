// R2 on a local disk: the part of `R2Bucket` that `worker/routes/cloud.ts` uses
// (put, head, get with a byte range, delete), one file per object under
// `<root>/objects/<camera>/<key>`. Objects arrive sealed by the camera; this
// only stores bytes.

import { randomBytes } from "node:crypto";
import { createReadStream, createWriteStream, mkdirSync, renameSync, rmSync, type Stats, statfsSync, statSync } from "node:fs";
import { dirname, resolve, sep } from "node:path";
import { Readable, Transform } from "node:stream";
import { pipeline } from "node:stream/promises";

/** An upload larger than the per-object cap (HTTP 413). */
export class TooLarge extends Error {}
/** The disk is down to its reserve (HTTP 507 without quota numbers: the camera backs off, it doesn't evict). */
export class DiskFull extends Error {}

export interface FsBucketOptions {
	/** Store directory; objects go in `<root>/objects`. */
	root: string;
	maxObjectBytes: number;
	/** Refuse uploads while less than this is free on the disk. */
	reserveBytes: number;
}

type Body = ReadableStream | ArrayBuffer | ArrayBufferView | string | null;

export class FsBucket {
	private readonly objects: string;
	private readonly opts: FsBucketOptions;

	constructor(opts: FsBucketOptions) {
		this.opts = opts;
		this.objects = resolve(opts.root, "objects");
		mkdirSync(this.objects, { recursive: true });
	}

	freeBytes(): number {
		const s = statfsSync(this.opts.root);
		return s.bavail * s.bsize;
	}

	/** The routes validate keys (`validateCloudKey`); this refuses anything that would leave the store anyway. */
	private pathOf(key: string): string {
		const p = resolve(this.objects, key);
		if (!p.startsWith(this.objects + sep)) throw new Error(`key escapes the store: ${key}`);
		return p;
	}

	private stat(key: string): Stats | null {
		try {
			const st = statSync(this.pathOf(key));
			return st.isFile() ? st : null;
		} catch {
			return null;
		}
	}

	private describe(key: string, st: Stats) {
		const etag = `${st.size.toString(16)}-${Math.floor(st.mtimeMs).toString(16)}`;
		const contentType = key.endsWith(".json") || key.includes("/manifests/") ? "application/json" : "application/octet-stream";
		return { key, size: st.size, etag, httpEtag: `"${etag}"`, uploaded: st.mtime, httpMetadata: { contentType } };
	}

	async put(key: string, value: Body) {
		if (this.freeBytes() < this.opts.reserveBytes) throw new DiskFull("disk almost full");
		const path = this.pathOf(key);
		mkdirSync(dirname(path), { recursive: true });
		const tmp = `${path}.${randomBytes(6).toString("hex")}.part`;
		const max = this.opts.maxObjectBytes;
		let size = 0;
		const count = new Transform({
			transform(chunk: Buffer, _enc, done) {
				size += chunk.length;
				done(size > max ? new TooLarge("object too large") : null, chunk);
			},
		});
		try {
			// `flush`: fsync before the rename, so a power cut never leaves a short object behind.
			await pipeline(toReadable(value), count, createWriteStream(tmp, { flush: true }));
			renameSync(tmp, path);
		} catch (e) {
			rmSync(tmp, { force: true });
			throw e;
		}
		return this.describe(key, statSync(path));
	}

	async head(key: string) {
		const st = this.stat(key);
		return st ? this.describe(key, st) : null;
	}

	async get(key: string, opts?: { range?: { offset: number; length: number } }) {
		const st = this.stat(key);
		if (!st) return null;
		const range = opts?.range;
		const stream = createReadStream(
			this.pathOf(key),
			range ? { start: range.offset, end: range.offset + range.length - 1 } : {},
		);
		return { ...this.describe(key, st), body: Readable.toWeb(stream) as ReadableStream };
	}

	async delete(keys: string | string[]) {
		for (const k of Array.isArray(keys) ? keys : [keys]) {
			rmSync(this.pathOf(k), { force: true });
		}
	}
}

function toReadable(value: Body): Readable {
	if (value === null) return Readable.from([]);
	if (typeof value === "string") return Readable.from([Buffer.from(value)]);
	if (value instanceof ArrayBuffer) return Readable.from([Buffer.from(value)]);
	if (ArrayBuffer.isView(value)) return Readable.from([Buffer.from(value.buffer, value.byteOffset, value.byteLength)]);
	return Readable.fromWeb(value as import("node:stream/web").ReadableStream);
}
