#!/usr/bin/env python3
"""Generate RINGCOLLECT2 enrollment QR PNG (WP0 §7)."""
from __future__ import annotations

import argparse
import base64
import json
from pathlib import Path

try:
    import qrcode
except ImportError as exc:  # pragma: no cover
    raise SystemExit("pip install qrcode[pil]") from exc


def main() -> None:
    p = argparse.ArgumentParser(description="Make enrollment QR for RingCollect v2 payload")
    p.add_argument("--participant", required=True)
    p.add_argument("--server", required=True)
    p.add_argument("--upload-token", required=True)
    p.add_argument("--research-key", required=True, help="base64url-encoded 32-byte AES export key")
    p.add_argument("--oura-serial")
    p.add_argument("--oura-device-code", default="01")
    p.add_argument("--xalgo-mac")
    p.add_argument("--xalgo-device-code", default="01")
    p.add_argument("--show-cycle-prediction", action="store_true", help="向被试显示周期预测（默认不显示，D2）")
    p.add_argument("-o", "--output", type=Path, default=Path("enroll.png"))
    args = p.parse_args()

    payload = {
        "v": 2,
        "participant": args.participant,
        "server": args.server,
        "upload_token": args.upload_token,
        "research_key": args.research_key.strip(),
    }
    if args.show_cycle_prediction:
        payload["show_cycle_prediction"] = True
    if args.oura_serial:
        payload["oura"] = {"serial": args.oura_serial, "device_code": args.oura_device_code}
    if args.xalgo_mac:
        payload["xalgo"] = {"mac": args.xalgo_mac, "device_code": args.xalgo_device_code}

    blob = base64.urlsafe_b64encode(json.dumps(payload, separators=(",", ":")).encode()).decode().rstrip("=")
    text = f"RINGCOLLECT2:{blob}"
    img = qrcode.make(text)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    img.save(args.output)
    print(f"wrote {args.output}")


if __name__ == "__main__":
    main()
