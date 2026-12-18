// Minimal DER reader: just enough to take an X.509 certificate apart (Node exposes neither the
// certificate signature bytes nor the raw issuer RDN sequence).

export interface Tlv {
  tag: number;
  start: number; // offset of the tag byte
  valueStart: number;
  end: number; // exclusive
}

export function readTlv(buf: Uint8Array, pos: number): Tlv {
  const tag = buf[pos];
  let len = buf[pos + 1];
  let p = pos + 2;
  if (len & 0x80) {
    const n = len & 0x7f;
    len = 0;
    for (let i = 0; i < n; i++) len = len * 256 + buf[p++];
  }
  return { tag, start: pos, valueStart: p, end: p + len };
}

export function children(buf: Uint8Array, parent: Tlv): Tlv[] {
  const out: Tlv[] = [];
  for (let p = parent.valueStart; p < parent.end; ) {
    const t = readTlv(buf, p);
    out.push(t);
    p = t.end;
  }
  return out;
}

export function oid(buf: Uint8Array, t: Tlv): string {
  const parts: number[] = [];
  let v = 0;
  for (let i = t.valueStart; i < t.end; i++) {
    v = v * 128 + (buf[i] & 0x7f);
    if (!(buf[i] & 0x80)) {
      if (parts.length === 0) parts.push(v < 80 ? Math.floor(v / 40) : 2, v < 80 ? v % 40 : v - 80);
      else parts.push(v);
      v = 0;
    }
  }
  return parts.join('.');
}

export function integer(buf: Uint8Array, t: Tlv): bigint {
  let v = 0n;
  for (let i = t.valueStart; i < t.end; i++) v = (v << 8n) | BigInt(buf[i]);
  return v;
}
