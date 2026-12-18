import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { buildParts, calculate, GENESIS_PIH, HttpError, loadCredentials, parseRequest, signInvoice } from '../src/zatca.ts';

const root = new URL('../../', import.meta.url);
const read = (p: string) => readFileSync(new URL(p, root));

test('reproduces the golden files byte-for-byte', () => {
  const creds = loadCredentials('egs-1', read('keys/dev/cert.pem').toString(), read('keys/dev/private-key.pem').toString());
  let pih = GENESIS_PIH;
  ['invoice-basic', 'invoice-mixed-vat', 'credit-note'].forEach((name, i) => {
    const c = calculate(parseRequest(read(`spec/samples/${name}.json`)));
    const s = signInvoice(c, creds, buildParts(c), BigInt(i + 1), pih, '2026-12-18T14:30:06');
    assert.equal(s.xml, read(`spec/golden/${name}.xml`).toString(), name);
    pih = s.invoiceHash;
  });
});

test('rejects numbers where strings are required', () => {
  const body = JSON.parse(read('spec/samples/invoice-basic.json').toString());
  body.lines[0].quantity = 2;
  assert.throws(() => parseRequest(Buffer.from(JSON.stringify(body))), (e: HttpError) => e.status === 400);
});

test('rounding', () => {
  const body = JSON.parse(read('spec/samples/invoice-basic.json').toString());
  body.expectedTotals = null;
  body.lines = [{ name: 'x', quantity: '3.5', unitPrice: '12.99', vatCategory: 'S', vatRate: '15' }];
  const c = calculate(body);
  assert.equal(c.lines[0].net, '45.47');
  assert.equal(c.totals.vatTotal, '6.82');
});
