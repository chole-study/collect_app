#!/usr/bin/env python3
"""Minimal §9 upload API (WP5 reference server)."""
from __future__ import annotations

import hashlib
import json
import os
import uuid
from pathlib import Path
from typing import Any

import yaml
from fastapi import Depends, FastAPI, Header, HTTPException, Request, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field

DATA_DIR = Path(os.environ.get("RING_UPLOAD_DATA", "./data"))
TOKENS_PATH = Path(os.environ.get("RING_UPLOAD_TOKENS", "./tokens.yaml"))
CHUNK_BYTES_DEFAULT = 4 * 1024 * 1024

app = FastAPI(title="RingCollect Upload API", version="0.1.0")
_UPLOADS: dict[str, dict[str, Any]] = {}


def load_tokens() -> set[str]:
    if not TOKENS_PATH.is_file():
        return set()
    data = yaml.safe_load(TOKENS_PATH.read_text(encoding="utf-8")) or {}
    return set(data.get("upload_tokens") or [])


def auth(authorization: str | None = Header(default=None)) -> str:
    if not authorization or not authorization.startswith("Bearer "):
        raise HTTPException(status_code=401, detail="missing token")
    token = authorization.removeprefix("Bearer ").strip()
    if token not in load_tokens():
        raise HTTPException(status_code=401, detail="invalid token")
    return token


class CreateUploadBody(BaseModel):
    participant: str
    file_name: str
    bytes: int
    sha256: str
    chunk_bytes: int = Field(default=CHUNK_BYTES_DEFAULT)
    manifest: dict[str, Any]


@app.get("/api/v1/ping")
def ping(_: str = Depends(auth)) -> Response:
    return Response(status_code=204)


@app.post("/api/v1/uploads")
def create_upload(body: CreateUploadBody, _: str = Depends(auth)):
    for uid, meta in _UPLOADS.items():
        if meta.get("sha256") == body.sha256 and meta.get("status") == "VERIFIED":
            return JSONResponse({"upload_id": uid, "status": "VERIFIED"}, status_code=200)
    upload_id = f"u_{uuid.uuid4().hex[:12]}"
    _UPLOADS[upload_id] = {
        "participant": body.participant,
        "file_name": body.file_name,
        "bytes": body.bytes,
        "sha256": body.sha256,
        "chunk_bytes": body.chunk_bytes,
        "manifest": body.manifest,
        "received_chunks": [],
        "chunks_dir": str(DATA_DIR / body.participant / upload_id),
        "status": "UPLOADING",
    }
    Path(_UPLOADS[upload_id]["chunks_dir"]).mkdir(parents=True, exist_ok=True)
    return JSONResponse({"upload_id": upload_id, "received_chunks": []}, status_code=201)


@app.get("/api/v1/uploads/{upload_id}")
def upload_status(upload_id: str, _: str = Depends(auth)):
    meta = _UPLOADS.get(upload_id)
    if not meta:
        raise HTTPException(404)
    return {"received_chunks": meta["received_chunks"], "status": meta["status"]}


@app.put("/api/v1/uploads/{upload_id}/chunks/{index}")
async def upload_chunk(
    upload_id: str,
    index: int,
    request: Request,
    x_chunk_sha256: str | None = Header(default=None, alias="X-Chunk-SHA256"),
    _: str = Depends(auth),
):
    meta = _UPLOADS.get(upload_id)
    if not meta:
        raise HTTPException(404)
    data = await request.body()
    digest = hashlib.sha256(data).hexdigest()
    if x_chunk_sha256 and digest != x_chunk_sha256.lower():
        raise HTTPException(422, detail="chunk sha256 mismatch")
    path = Path(meta["chunks_dir"]) / f"chunk_{index:05d}.bin"
    path.write_bytes(data)
    if index not in meta["received_chunks"]:
        meta["received_chunks"].append(index)
        meta["received_chunks"].sort()
    return Response(status_code=204)


@app.post("/api/v1/uploads/{upload_id}/complete")
def complete(upload_id: str, _: str = Depends(auth)):
    meta = _UPLOADS.get(upload_id)
    if not meta:
        raise HTTPException(404)
    parts = sorted(Path(meta["chunks_dir"]).glob("chunk_*.bin"))
    h = hashlib.sha256()
    total = 0
    for p in parts:
        blob = p.read_bytes()
        total += len(blob)
        h.update(blob)
    if total != meta["bytes"] or h.hexdigest() != meta["sha256"]:
        meta["status"] = "SHA256_MISMATCH"
        return JSONResponse({"status": "SHA256_MISMATCH"}, status_code=409)
    out_dir = DATA_DIR / meta["participant"]
    out_dir.mkdir(parents=True, exist_ok=True)
    out_file = out_dir / meta["file_name"]
    with out_file.open("wb") as out:
        for p in parts:
            out.write(p.read_bytes())
    manifest_path = out_dir / f"{meta['file_name']}.manifest.json"
    manifest_path.write_text(json.dumps(meta["manifest"], ensure_ascii=False, indent=2), encoding="utf-8")
    meta["status"] = "VERIFIED"
    return {"status": "VERIFIED"}


if __name__ == "__main__":
    import uvicorn

    uvicorn.run(app, host="0.0.0.0", port=int(os.environ.get("PORT", "8765")))
