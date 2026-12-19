#!/usr/bin/env python3
"""
Render a ZATCA qrCode string (the API's base64 TLV) as a PNG, the way a receipt would print it.

  python3 tools/qr_render.py 'ARN...' -o qr.png
  curl -s .../sign ... | jq -r .qrCode | python3 tools/qr_render.py - -o qr.png
  python3 tools/qr_render.py 'ARN...' --terminal          # also draw it in the terminal

The QR encodes the base64 text itself (byte mode); scanners such as the ZATCA app decode that text. The
image is read back with OpenCV afterwards to prove it scans to the identical payload. Needs only OpenCV.
"""
import argparse
import sys

import cv2
import numpy as np


def render(payload, module_px, quiet_zone):
    params = cv2.QRCodeEncoder.Params()
    params.correction_level = cv2.QRCodeEncoder_CORRECT_LEVEL_M  # ~15% damage tolerance; ZATCA has no fixed level
    params.mode = cv2.QRCodeEncoder_MODE_BYTE
    modules = cv2.QRCodeEncoder.create(params).encode(payload)  # 1 px per module, includes a small border
    # strip the encoder's border, then add the standard 4-module quiet zone
    ys, xs = np.where(modules == 0)
    modules = modules[ys.min(): ys.max() + 1, xs.min(): xs.max() + 1]
    side = modules.shape[0]
    modules = cv2.copyMakeBorder(modules, quiet_zone, quiet_zone, quiet_zone, quiet_zone, cv2.BORDER_CONSTANT, value=255)
    img = cv2.resize(modules, None, fx=module_px, fy=module_px, interpolation=cv2.INTER_NEAREST)
    return img, side


def to_terminal(img, module_px):
    m = img[::module_px, ::module_px] < 128  # True = dark module
    if m.shape[0] % 2:
        m = np.vstack([m, np.zeros((1, m.shape[1]), bool)])
    out = []
    for y in range(0, m.shape[0], 2):  # two module rows per text row, drawn as light-on-dark half blocks
        out.append("".join(" " if top and bot else "▀" if bot else "▄" if top else "█"
                           for top, bot in zip(m[y], m[y + 1])))
    return "\n".join(out)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("payload", help="the qrCode string, or - to read it from stdin")
    ap.add_argument("-o", "--output", default="qr.png")
    ap.add_argument("--module-px", type=int, default=6, help="pixels per QR module (default 6)")
    ap.add_argument("--terminal", action="store_true", help="also print the QR in the terminal")
    a = ap.parse_args()
    payload = (sys.stdin.read() if a.payload == "-" else a.payload).strip().strip('"')

    img, side = render(payload, a.module_px, quiet_zone=4)
    cv2.imwrite(a.output, img)
    version = (side - 17) // 4
    print(f"wrote {a.output}: {img.shape[1]}x{img.shape[0]} px, QR version {version} ({side}x{side} modules), "
          f"{len(payload)} characters, error correction M")

    decoded = ""
    for det in [cv2.QRCodeDetectorAruco(), cv2.QRCodeDetector()] if hasattr(cv2, "QRCodeDetectorAruco") else [cv2.QRCodeDetector()]:
        decoded = det.detectAndDecode(img)[0]
        if decoded:
            break
    if decoded == payload:
        print("read back: OK, the image scans to the identical payload")
    else:
        sys.exit("read back: FAILED, the image does not scan to the same payload")
    if a.terminal:
        print(to_terminal(img, a.module_px))


if __name__ == "__main__":
    main()
