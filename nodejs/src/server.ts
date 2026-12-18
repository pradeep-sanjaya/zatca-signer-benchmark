// HTTP server for spec/API.md. Runs ZATCA_WORKERS processes (node:cluster) so it can use every core.
import cluster from 'node:cluster';
import { readFileSync } from 'node:fs';
import http from 'node:http';
import { availableParallelism } from 'node:os';
import { buildParts, calculate, GENESIS_PIH, HttpError, loadCredentials, parseRequest, sha256, signInvoice, type Credentials, type FieldError } from './zatca.ts';
import { DuplicateUuid, Store, type StoredInvoice } from './store.ts';

const env = (k: string, d: string) => process.env[k] || d;
const MAX_BODY = 5 * 1024 * 1024;
const workers = Number(env('ZATCA_WORKERS', String(availableParallelism())));

if (cluster.isPrimary && workers > 1) {
  for (let i = 0; i < workers; i++) cluster.fork();
  cluster.on('exit', (w, code) => { if (code !== 0) console.error(`worker ${w.process.pid} exited with ${code}`); });
} else {
  await main();
}

async function main(): Promise<void> {
  const certPem = readFileSync(env('ZATCA_DEVICE_CERT_PATH', '../keys/dev/cert.pem'), 'utf8');
  const keyPem = readFileSync(env('ZATCA_DEVICE_KEY_PATH', '../keys/dev/private-key.pem'), 'utf8');
  const deviceIds = env('ZATCA_DEVICE_IDS', 'egs-1').split(',').map((s) => s.trim()).filter(Boolean);
  const creds = new Map<string, Credentials>(deviceIds.map((id) => [id, loadCredentials(id, certPem, keyPem)]));
  const autoPool = (process.env.ZATCA_AUTO_POOL ?? '').split(',').map((s) => s.trim()).filter(Boolean);
  for (const id of autoPool) if (!creds.has(id)) throw new Error(`auto pool device ${id} is not configured`);
  const store = new Store(env('ZATCA_PG_URL', 'postgres://zatca:zatca@localhost:55432/zatca_nodejs'), Number(env('ZATCA_DB_POOL', '20')),
    autoPool.length ? autoPool : [...creds.keys()].sort());
  await store.init(deviceIds, GENESIS_PIH);
  const fixedSigningTime = process.env.ZATCA_FIXED_SIGNING_TIME || '';
  const riyadh = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Riyadh', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' });
  const signingTime = () => fixedSigningTime || riyadh.format(new Date()).replace(' ', 'T');

  const send = (res: http.ServerResponse, status: number, body: unknown, type = 'application/json') => {
    const s = JSON.stringify(body);
    res.writeHead(status, { 'Content-Type': type, 'Content-Length': Buffer.byteLength(s) });
    res.end(s);
  };
  const problem = (res: http.ServerResponse, status: number, title: string, detail: string, errors: FieldError[] = []) =>
    send(res, status, { type: 'about:blank', title, status, detail, errors }, 'application/problem+json');
  const response = (i: StoredInvoice) => ({
    uuid: i.uuid, deviceId: i.deviceId, invoiceNumber: i.invoiceNumber, icv: Number(i.icv), invoiceHash: i.invoiceHash,
    previousInvoiceHash: i.previousInvoiceHash, signingTime: i.signingTime, qrCode: i.qrCode,
    totals: { lineExtension: i.lineExtension, taxExclusive: i.taxExclusive, vatTotal: i.vatTotal, taxInclusive: i.taxInclusive, payable: i.payable },
    signedXml: Buffer.from(i.signedXml, 'utf8').toString('base64'),
  });
  const replay = (res: http.ServerResponse, existing: StoredInvoice, fingerprint: string) => {
    if (existing.requestFingerprint !== fingerprint) throw new HttpError(409, 'Conflict', `uuid ${existing.uuid} was already signed with a different request`);
    send(res, 200, response(existing));
  };

  async function sign(body: Buffer, res: http.ServerResponse): Promise<void> {
    const calc = calculate(parseRequest(body));
    if (calc.deviceId && !creds.has(calc.deviceId)) throw new HttpError(404, 'Not found', `unknown deviceId ${calc.deviceId}`);
    const fingerprint = sha256(body).toString('hex');
    const existing = await store.find(calc.uuid);
    if (existing) return replay(res, existing, fingerprint);

    const parts = buildParts(calc); // chain-independent XML, built before taking the device lock
    try {
      const inv = await store.signLocked(calc.deviceId, (device, icv, pih) => {
        const cr = creds.get(device)!;
        const time = signingTime();
        const s = signInvoice(calc, cr, parts, icv, pih, time);
        const t = calc.totals;
        return { uuid: calc.uuid, deviceId: device, invoiceNumber: calc.invoiceNumber, icv, invoiceHash: s.invoiceHash,
          previousInvoiceHash: pih, signingTime: time, qrCode: s.qr, lineExtension: t.lineExtension, taxExclusive: t.taxExclusive,
          vatTotal: t.vatTotal, taxInclusive: t.taxInclusive, payable: t.payable, signedXml: s.xml, requestFingerprint: fingerprint };
      });
      send(res, 201, response(inv));
    } catch (e) {
      if (!(e instanceof DuplicateUuid)) throw e;
      const winner = await store.find(calc.uuid);
      if (!winner) throw e;
      replay(res, winner, fingerprint);
    }
  }

  const server = http.createServer((req, res) => {
    const url = req.url ?? '/';
    const handle = async () => {
      if (req.method === 'POST' && url === '/v1/invoices/simplified/sign') {
        const chunks: Buffer[] = [];
        let size = 0;
        for await (const c of req) {
          size += c.length;
          if (size > MAX_BODY) throw new HttpError(400, 'Malformed request', 'request body too large');
          chunks.push(c);
        }
        return sign(Buffer.concat(chunks), res);
      }
      if (req.method === 'GET' && url === '/healthz') return send(res, 200, { status: 'UP' });
      const m = /^\/v1\/invoices\/([^/?]+)$/.exec(url);
      if (req.method === 'GET' && m) {
        const uuid = decodeURIComponent(m[1]).toLowerCase();
        const inv = await store.find(uuid);
        if (!inv) throw new HttpError(404, 'Not found', `no invoice with uuid ${uuid}`);
        return send(res, 200, response(inv));
      }
      throw new HttpError(404, 'Not found', `no route for ${req.method} ${url}`);
    };
    handle().catch((e) => {
      if (e instanceof HttpError) return problem(res, e.status, e.title, e.message, e.errors);
      console.error('unexpected error', e);
      if (!res.headersSent) problem(res, 500, 'Internal error', 'unexpected error');
    });
  });
  server.keepAliveTimeout = 65_000;
  server.listen(Number(env('PORT', '8080')), () => console.log(`pid ${process.pid} listening on ${env('PORT', '8080')}, ${creds.size} device(s)`));
  const stop = () => server.close(() => store.pool.end().then(() => process.exit(0)));
  process.on('SIGTERM', stop);
  process.on('SIGINT', stop);
}
