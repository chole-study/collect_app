import hashlib
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

import main

TOKENS = Path(__file__).resolve().parents[1] / "tokens.yaml"


@pytest.fixture()
def client(tmp_path, monkeypatch):
    monkeypatch.setenv("RING_UPLOAD_DATA", str(tmp_path / "data"))
    monkeypatch.setenv("RING_UPLOAD_TOKENS", str(TOKENS))
    main._UPLOADS.clear()
    return TestClient(main.app)


def test_ping(client):
    r = client.get("/api/v1/ping", headers={"Authorization": "Bearer test-token"})
    assert r.status_code == 204


def test_upload_flow(client):
    payload = b"hello-ring-collect-zip-bytes"
    sha = hashlib.sha256(payload).hexdigest()
    headers = {"Authorization": "Bearer test-token", "X-Chunk-SHA256": sha}
    create = client.post(
        "/api/v1/uploads",
        headers={"Authorization": "Bearer test-token"},
        json={
            "participant": "P001",
            "file_name": "P001.zip",
            "bytes": len(payload),
            "sha256": sha,
            "chunk_bytes": 4096,
            "manifest": {"schema_version": 1},
        },
    )
    assert create.status_code == 201
    upload_id = create.json()["upload_id"]
    put = client.put(f"/api/v1/uploads/{upload_id}/chunks/0", headers=headers, content=payload)
    assert put.status_code == 204
    done = client.post(f"/api/v1/uploads/{upload_id}/complete", headers={"Authorization": "Bearer test-token"})
    assert done.status_code == 200
    assert done.json()["status"] == "VERIFIED"
