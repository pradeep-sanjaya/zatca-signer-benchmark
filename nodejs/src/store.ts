// ICV/PIH chain per device + signed invoices in PostgreSQL.
import pg from 'pg';

const SCHEMA = `
CREATE TABLE IF NOT EXISTS egs_chain (
    device_id          VARCHAR(64)  PRIMARY KEY,
    last_icv           BIGINT       NOT NULL,
    last_invoice_hash  VARCHAR(100) NOT NULL,
    updated_at         TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE TABLE IF NOT EXISTS signed_invoice (
    uuid                   VARCHAR(36)  PRIMARY KEY,
    device_id              VARCHAR(64)  NOT NULL,
    invoice_number         VARCHAR(127) NOT NULL,
    icv                    BIGINT       NOT NULL,
    invoice_hash           VARCHAR(100) NOT NULL,
    previous_invoice_hash  VARCHAR(100) NOT NULL,
    signing_time           VARCHAR(19)  NOT NULL,
    qr_code                VARCHAR(2048) NOT NULL,
    line_extension         VARCHAR(20)  NOT NULL,
    tax_exclusive          VARCHAR(20)  NOT NULL,
    vat_total              VARCHAR(20)  NOT NULL,
    tax_inclusive          VARCHAR(20)  NOT NULL,
    payable                VARCHAR(20)  NOT NULL,
    signed_xml             TEXT         NOT NULL,
    request_fingerprint    VARCHAR(64)  NOT NULL,
    created_at             TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_signed_invoice_device_icv UNIQUE (device_id, icv)
);`;

export interface StoredInvoice {
  uuid: string; deviceId: string; invoiceNumber: string; icv: bigint; invoiceHash: string; previousInvoiceHash: string;
  signingTime: string; qrCode: string; lineExtension: string; taxExclusive: string; vatTotal: string;
  taxInclusive: string; payable: string; signedXml: string; requestFingerprint: string;
}

export class DuplicateUuid extends Error {}

const COLS = `uuid, device_id, invoice_number, icv, invoice_hash, previous_invoice_hash, signing_time, qr_code,
  line_extension, tax_exclusive, vat_total, tax_inclusive, payable, signed_xml, request_fingerprint`;

const fromRow = (r: any): StoredInvoice => ({
  uuid: r.uuid, deviceId: r.device_id, invoiceNumber: r.invoice_number, icv: BigInt(r.icv), invoiceHash: r.invoice_hash,
  previousInvoiceHash: r.previous_invoice_hash, signingTime: r.signing_time, qrCode: r.qr_code,
  lineExtension: r.line_extension, taxExclusive: r.tax_exclusive, vatTotal: r.vat_total, taxInclusive: r.tax_inclusive,
  payable: r.payable, signedXml: r.signed_xml, requestFingerprint: r.request_fingerprint,
});

export class Store {
  pool: pg.Pool;
  autoPool: string[];
  private freeSql: string;
  private next = 0;
  constructor(url: string, max: number, autoPool: string[]) {
    this.pool = new pg.Pool({ connectionString: url, max });
    this.autoPool = autoPool;
    const placeholders = autoPool.map((_, i) => '$' + (i + 1)).join(', ');
    this.freeSql = 'SELECT device_id, last_icv, last_invoice_hash FROM egs_chain WHERE device_id IN (' + placeholders + ')'
      + ' ORDER BY updated_at, device_id LIMIT 1 FOR UPDATE SKIP LOCKED';
  }

  /** Requested device, or ('') the least recently used free pool device; if all are busy, the next one round-robin. */
  private async lockDevice(client: pg.PoolClient, deviceId: string): Promise<{ device_id: string; last_icv: string; last_invoice_hash: string }> {
    if (!deviceId) {
      const free = await client.query(this.freeSql, this.autoPool);
      if (free.rows.length) return free.rows[0];
      deviceId = this.autoPool[this.next++ % this.autoPool.length];
    }
    const r = await client.query('SELECT device_id, last_icv, last_invoice_hash FROM egs_chain WHERE device_id = $1 FOR UPDATE', [deviceId]);
    return r.rows[0];
  }

  async init(deviceIds: string[], genesis: string): Promise<void> {
    await this.pool.query('SELECT pg_advisory_lock(7310001)'); // several cluster workers start at once
    try {
      await this.pool.query(SCHEMA);
    } finally {
      await this.pool.query('SELECT pg_advisory_unlock(7310001)');
    }
    for (const id of deviceIds) {
      await this.pool.query(`INSERT INTO egs_chain (device_id, last_icv, last_invoice_hash, updated_at)
        VALUES ($1, 0, $2, now()) ON CONFLICT (device_id) DO NOTHING`, [id, genesis]);
    }
  }

  async find(uuid: string): Promise<StoredInvoice | null> {
    const r = await this.pool.query(`SELECT ${COLS} FROM signed_invoice WHERE uuid = $1`, [uuid]);
    return r.rows.length ? fromRow(r.rows[0]) : null;
  }

  /** Locks the device chain row, builds the invoice for (icv, pih), stores it and advances the chain. */
  async signLocked(deviceId: string, build: (device: string, icv: bigint, pih: string) => StoredInvoice): Promise<StoredInvoice> {
    const client = await this.pool.connect();
    try {
      await client.query('BEGIN');
      const row = await this.lockDevice(client, deviceId);
      const inv = build(row.device_id, BigInt(row.last_icv) + 1n, row.last_invoice_hash);
      try {
        await client.query(`INSERT INTO signed_invoice (${COLS}, created_at)
          VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14,$15, now())`,
        [inv.uuid, inv.deviceId, inv.invoiceNumber, inv.icv.toString(), inv.invoiceHash, inv.previousInvoiceHash,
          inv.signingTime, inv.qrCode, inv.lineExtension, inv.taxExclusive, inv.vatTotal, inv.taxInclusive, inv.payable,
          inv.signedXml, inv.requestFingerprint]);
      } catch (e: any) {
        if (e.code === '23505' && e.constraint === 'signed_invoice_pkey') throw new DuplicateUuid();
        throw e;
      }
      await client.query('UPDATE egs_chain SET last_icv = $1, last_invoice_hash = $2, updated_at = now() WHERE device_id = $3',
        [inv.icv.toString(), inv.invoiceHash, inv.deviceId]);
      await client.query('COMMIT');
      return inv;
    } catch (e) {
      await client.query('ROLLBACK').catch(() => {});
      throw e;
    } finally {
      client.release();
    }
  }
}
