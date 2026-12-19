// spec/API.md: validation, calculation, canonical UBL XML, XAdES signature and QR.
import { createHash, createPrivateKey } from 'node:crypto';
import { secp256k1 } from '@noble/curves/secp256k1.js';
import { children, integer, oid, readTlv } from './der.ts';

export const GENESIS_PIH = 'NWZlY2ViNjZmZmM4NmYzOGQ5NTI3ODZjNmQ2OTZjNzljMmRiYzIzOWRkNGU5MWI0NjcyOWQ3M2EyN2ZiNTdlOQ==';

export interface FieldError { field: string; message: string }

export class HttpError extends Error {
  status: number;
  title: string;
  errors: FieldError[];
  constructor(status: number, title: string, detail: string, errors: FieldError[] = []) {
    super(detail);
    this.status = status;
    this.title = title;
    this.errors = errors;
  }
}

// ---------- request shape (strict types: amounts must be JSON strings) ----------

type Shape = 'string' | { [k: string]: Shape } | Shape[];
const ADDRESS: Shape = { street: 'string', buildingNumber: 'string', additionalNumber: 'string', district: 'string', city: 'string', postalZone: 'string' };
const REQUEST: Shape = {
  deviceId: 'string', uuid: 'string', invoiceNumber: 'string', documentType: 'string', issueDate: 'string',
  issueTime: 'string', currency: 'string', paymentMeansCode: 'string', billingReference: { invoiceNumber: 'string' },
  noteReason: 'string',
  seller: { name: 'string', vatNumber: 'string', identification: { scheme: 'string', value: 'string' }, address: ADDRESS },
  buyer: { name: 'string', vatNumber: 'string' },
  lines: [{ name: 'string', quantity: 'string', unitPrice: 'string', vatCategory: 'string', vatRate: 'string',
    exemptionReasonCode: 'string', exemptionReason: 'string' }],
  expectedTotals: { taxExclusive: 'string', vatTotal: 'string', taxInclusive: 'string' },
};

/** Rejects values of the wrong JSON type (null/absent is allowed everywhere; validation decides). */
function checkShape(v: unknown, shape: Shape, path: string): void {
  if (v === null || v === undefined) return;
  const bad = () => { throw new HttpError(400, 'Malformed request', `request body is not valid JSON for this API: ${path || 'body'} has the wrong type`); };
  if (shape === 'string') { if (typeof v !== 'string') bad(); return; }
  if (Array.isArray(shape)) {
    if (!Array.isArray(v)) bad();
    (v as unknown[]).forEach((x, i) => checkShape(x, shape[0], `${path}[${i}]`));
    return;
  }
  if (typeof v !== 'object' || Array.isArray(v)) bad();
  for (const [k, s] of Object.entries(shape)) checkShape((v as Record<string, unknown>)[k], s, path ? `${path}.${k}` : k);
}

export function parseRequest(body: Buffer): any {
  let r: unknown;
  try {
    r = JSON.parse(body.toString('utf8'));
  } catch {
    throw new HttpError(400, 'Malformed request', 'request body is not valid JSON for this API');
  }
  if (r === null || typeof r !== 'object' || Array.isArray(r)) throw new HttpError(400, 'Malformed request', 'request body must be a JSON object');
  checkShape(r, REQUEST, '');
  return r;
}

// ---------- validation + calculation ----------

const RE = {
  vat: /^3[0-9]{13}3$/, uuid: /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/,
  date: /^[0-9]{4}-[0-9]{2}-[0-9]{2}$/, time: /^([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9]$/,
  payment: /^[0-9A-Za-z]{1,10}$/, idValue: /^[0-9A-Za-z]{1,40}$/, building: /^[0-9]{4}$/, postal: /^[0-9]{5}$/,
  qty: /^[0-9]{1,12}(\.[0-9]{1,6})?$/, price: /^[0-9]{1,12}(\.[0-9]{1,2})?$/, rate: /^[0-9]{1,3}(\.[0-9]{1,2})?$/,
  decimal: /^[+-]?[0-9]+(\.[0-9]+)?$/,
};
const SCHEMES = new Set(['CRN', 'MOM', 'MLS', '700', 'SAG', 'OTH']);
const CATEGORIES = new Set(['S', 'Z', 'E', 'O']);
const TYPE_CODES: Record<string, string> = { INVOICE: '388', CREDIT_NOTE: '381', DEBIT_NOTE: '383' };
// eslint-disable-next-line no-control-regex
const XML_ILLEGAL = /[^\t\n\r -퟿-�\u{10000}-\u{10FFFF}]/u;
const MAX_LINES = 1000;

export interface CalcLine { id: number; name: string; quantity: string; unitPrice: string; net: string; vat: string; gross: string; category: string; rate: string }
export interface Subtotal { category: string; rate: string; taxable: string; tax: string; exemptionCode?: string; exemptionText?: string }
export interface Totals { lineExtension: string; taxExclusive: string; vatTotal: string; taxInclusive: string; payable: string }
export interface Calculated {
  deviceId: string; uuid: string; invoiceNumber: string; typeCode: string; isNote: boolean; issueDate: string;
  issueTime: string; paymentMeansCode: string; billingReference: string; noteReason: string; seller: any;
  buyer: any; lines: CalcLine[]; subtotals: Subtotal[]; totals: Totals;
}

const blank = (s: unknown) => typeof s !== 'string' || s.trim() === '';
const pow10 = (n: number) => 10n ** BigInt(n);

/** "12.5" -> 1250n at scale 2 (input already regex-validated, non-negative). */
function parseDec(s: string, scale: number): bigint {
  const [i, f = ''] = s.split('.');
  return BigInt(i + f.padEnd(scale, '0'));
}
function halfUp(v: bigint, drop: number): bigint {
  const d = pow10(drop);
  const q = v / d;
  return (v % d) * 2n >= d ? q + 1n : q;
}
function fmt(v: bigint, scale: number): string {
  const s = v.toString().padStart(scale + 1, '0');
  return `${s.slice(0, s.length - scale)}.${s.slice(s.length - scale)}`;
}
function decEqual(s: string, v2: bigint): boolean {
  if (!RE.decimal.test(s)) return false;
  const neg = s.startsWith('-');
  const t = s.replace(/^[+-]/, '');
  const scale = Math.max(2, (t.split('.')[1] ?? '').length);
  const x = parseDec(t, scale) * (neg ? -1n : 1n);
  return x === v2 * pow10(scale - 2);
}

export function calculate(r: any): Calculated {
  const errors: FieldError[] = [];
  const add = (field: string, message: string) => errors.push({ field, message });
  const required = (field: string, v: unknown) => { if (blank(v)) { add(field, 'is required'); return false; } return true; };
  const xmlSafe = (field: string, v: unknown) => { if (typeof v === 'string' && XML_ILLEGAL.test(v)) add(field, 'contains a character not allowed in XML'); };

  if (r.deviceId != null && blank(r.deviceId)) add('deviceId', 'must not be blank (omit it to use the auto pool)');
  if (required('uuid', r.uuid) && !RE.uuid.test(r.uuid)) add('uuid', 'must be a UUID');
  if (required('invoiceNumber', r.invoiceNumber) && [...r.invoiceNumber].length > 127) add('invoiceNumber', 'must be at most 127 characters');
  xmlSafe('invoiceNumber', r.invoiceNumber);

  let docType = 'INVOICE';
  if (r.documentType != null) {
    if (TYPE_CODES[r.documentType]) docType = r.documentType;
    else add('documentType', 'must be INVOICE, CREDIT_NOTE or DEBIT_NOTE');
  }
  const isNote = docType !== 'INVOICE';
  if (required('issueDate', r.issueDate) && !validDate(r.issueDate)) add('issueDate', 'must be a valid date YYYY-MM-DD');
  if (required('issueTime', r.issueTime) && !RE.time.test(r.issueTime)) add('issueTime', 'must be HH:mm:ss');
  if (r.currency != null && r.currency !== 'SAR') add('currency', 'only SAR is supported');
  const payment: string = r.paymentMeansCode ?? '10';
  if (!RE.payment.test(payment)) add('paymentMeansCode', 'must match ^[0-9A-Za-z]{1,10}$');
  const billingRef: string | undefined = r.billingReference?.invoiceNumber ?? undefined;
  if (isNote) {
    required('billingReference.invoiceNumber', billingRef);
    required('noteReason', r.noteReason);
  }
  xmlSafe('billingReference.invoiceNumber', billingRef);
  xmlSafe('noteReason', r.noteReason);

  const s = r.seller;
  if (s == null) add('seller', 'is required');
  else {
    if (required('seller.name', s.name) && Buffer.byteLength(s.name, 'utf8') > 255) add('seller.name', 'must be at most 255 UTF-8 bytes');
    xmlSafe('seller.name', s.name);
    if (required('seller.vatNumber', s.vatNumber) && !RE.vat.test(s.vatNumber)) add('seller.vatNumber', 'must be 15 digits starting and ending with 3');
    const id = s.identification;
    if (id == null) add('seller.identification', 'is required');
    else {
      if (required('seller.identification.scheme', id.scheme) && !SCHEMES.has(id.scheme)) add('seller.identification.scheme', 'must be one of CRN MOM MLS 700 SAG OTH');
      if (required('seller.identification.value', id.value) && !RE.idValue.test(id.value)) add('seller.identification.value', 'must match ^[0-9A-Za-z]{1,40}$');
    }
    const a = s.address;
    if (a == null) add('seller.address', 'is required');
    else {
      for (const f of ['street', 'district', 'city']) { required(`seller.address.${f}`, a[f]); xmlSafe(`seller.address.${f}`, a[f]); }
      if (required('seller.address.buildingNumber', a.buildingNumber) && !RE.building.test(a.buildingNumber)) add('seller.address.buildingNumber', 'must be 4 digits');
      if (required('seller.address.additionalNumber', a.additionalNumber) && !RE.building.test(a.additionalNumber)) add('seller.address.additionalNumber', 'must be 4 digits');
      if (required('seller.address.postalZone', a.postalZone) && !RE.postal.test(a.postalZone)) add('seller.address.postalZone', 'must be 5 digits');
    }
  }
  const b = r.buyer;
  if (b != null) {
    required('buyer.name', b.name);
    xmlSafe('buyer.name', b.name);
    if (b.vatNumber != null && !RE.vat.test(b.vatNumber)) add('buyer.vatNumber', 'must be 15 digits starting and ending with 3');
  }

  let lines: any[] = Array.isArray(r.lines) ? r.lines : [];
  if (lines.length === 0 || lines.length > MAX_LINES) { add('lines', `must contain 1 to ${MAX_LINES} lines`); lines = []; }
  lines.forEach((l, i) => {
    const p = `lines[${i}]`;
    if (l == null) { add(p, 'is required'); return; }
    required(`${p}.name`, l.name);
    xmlSafe(`${p}.name`, l.name);
    if (l.quantity == null || !RE.qty.test(l.quantity) || parseDec(l.quantity, 6) <= 0n) add(`${p}.quantity`, 'must match ^[0-9]{1,12}(\\.[0-9]{1,6})?$ and be > 0');
    if (l.unitPrice == null || !RE.price.test(l.unitPrice)) add(`${p}.unitPrice`, 'must match ^[0-9]{1,12}(\\.[0-9]{1,2})?$');
    const catOk = l.vatCategory != null && CATEGORIES.has(l.vatCategory);
    if (!catOk) add(`${p}.vatCategory`, 'must be S, Z, E or O');
    if (l.vatRate == null || !RE.rate.test(l.vatRate)) add(`${p}.vatRate`, 'must match ^[0-9]{1,3}(\\.[0-9]{1,2})?$');
    else if (catOk) {
      const want = l.vatCategory === 'S' ? 1500n : 0n;
      if (parseDec(l.vatRate, 2) !== want) add(`${p}.vatRate`, `must be ${want / 100n} for category ${l.vatCategory}`);
    }
    if (catOk && l.vatCategory !== 'S') {
      required(`${p}.exemptionReasonCode`, l.exemptionReasonCode);
      required(`${p}.exemptionReason`, l.exemptionReason);
    }
    xmlSafe(`${p}.exemptionReasonCode`, l.exemptionReasonCode);
    xmlSafe(`${p}.exemptionReason`, l.exemptionReason);
  });
  if (errors.length) throw new HttpError(400, 'Validation failed', `${errors.length} field(s) invalid`, errors);

  // calculation (HALF_UP to 2 dp)
  const groups = new Map<string, { first: any; rate2: bigint; taxable: bigint }>();
  let sumNet = 0n;
  const out: CalcLine[] = lines.map((l, i) => {
    const q6 = parseDec(l.quantity, 6), p2 = parseDec(l.unitPrice, 2), r2 = parseDec(l.vatRate, 2);
    const net = halfUp(q6 * p2, 6);
    const vat = halfUp(net * r2, 4);
    const key = `${l.vatCategory}|${fmt(r2, 2)}`;
    const g = groups.get(key) ?? { first: l, rate2: r2, taxable: 0n };
    g.taxable += net;
    groups.set(key, g);
    sumNet += net;
    return { id: i + 1, name: l.name, quantity: fmt(q6, 6), unitPrice: fmt(p2, 2), net: fmt(net, 2), vat: fmt(vat, 2),
      gross: fmt(net + vat, 2), category: l.vatCategory, rate: fmt(r2, 2) };
  });
  let vatTotal = 0n;
  const subtotals: Subtotal[] = [...groups.values()].map((g) => {
    const tax = halfUp(g.taxable * g.rate2, 4);
    vatTotal += tax;
    const st: Subtotal = { category: g.first.vatCategory, rate: fmt(g.rate2, 2), taxable: fmt(g.taxable, 2), tax: fmt(tax, 2) };
    if (g.first.vatCategory !== 'S') { st.exemptionCode = g.first.exemptionReasonCode; st.exemptionText = g.first.exemptionReason; }
    return st;
  });
  const incl = sumNet + vatTotal;
  const totals: Totals = { lineExtension: fmt(sumNet, 2), taxExclusive: fmt(sumNet, 2), vatTotal: fmt(vatTotal, 2), taxInclusive: fmt(incl, 2), payable: fmt(incl, 2) };

  const x = r.expectedTotals;
  if (x != null) {
    const mism: FieldError[] = [];
    const chk = (f: string, exp: string | null | undefined, v: bigint, str: string) => {
      if (exp != null && !decEqual(exp, v)) mism.push({ field: `expectedTotals.${f}`, message: `expected ${exp} but computed ${str}` });
    };
    chk('taxExclusive', x.taxExclusive, sumNet, totals.taxExclusive);
    chk('vatTotal', x.vatTotal, vatTotal, totals.vatTotal);
    chk('taxInclusive', x.taxInclusive, incl, totals.taxInclusive);
    if (mism.length) throw new HttpError(422, 'Business rule violated', 'expected totals differ from the computed totals', mism);
  }
  return {
    deviceId: r.deviceId ?? '', uuid: r.uuid.toLowerCase(), invoiceNumber: r.invoiceNumber, typeCode: TYPE_CODES[docType], isNote,
    issueDate: r.issueDate, issueTime: r.issueTime, paymentMeansCode: payment, billingReference: billingRef ?? '',
    noteReason: isNote ? r.noteReason : '', seller: s, buyer: b ?? null, lines: out, subtotals, totals,
  };
}

function validDate(s: string): boolean {
  if (!RE.date.test(s)) return false;
  const [y, m, d] = s.split('-').map(Number);
  const dt = new Date(Date.UTC(y, m - 1, d));
  return dt.getUTCFullYear() === y && dt.getUTCMonth() === m - 1 && dt.getUTCDate() === d;
}

// ---------- canonical XML ----------

const escText = (s: string) => s.replace(/[&<>\r]/g, (c) => (c === '&' ? '&amp;' : c === '<' ? '&lt;' : c === '>' ? '&gt;' : '&#xD;'));
const ATTR_ESC: Record<string, string> = { '&': '&amp;', '<': '&lt;', '"': '&quot;', '\t': '&#x9;', '\n': '&#xA;', '\r': '&#xD;' };
const escAttr = (s: string) => s.replace(/[&<"\t\n\r]/g, (c) => ATTR_ESC[c]);

/** Element writer emitting C14N form; attrs are passed sorted by name. */
class X {
  parts: string[] = [];
  open(name: string, ...attrs: string[]): this {
    let s = `<${name}`;
    for (let i = 0; i < attrs.length; i += 2) s += ` ${attrs[i]}="${escAttr(attrs[i + 1])}"`;
    this.parts.push(s + '>');
    return this;
  }
  close(name: string): this { this.parts.push(`</${name}>`); return this; }
  leaf(name: string, text: string, ...attrs: string[]): this { return this.open(name, ...attrs).text(text).close(name); }
  text(t: string): this { this.parts.push(escText(t)); return this; }
  toString(): string { return this.parts.join(''); }
}

export const XML_DECLARATION = '<?xml version="1.0" encoding="UTF-8"?>\n';
export const ROOT_START = '<Invoice xmlns="urn:oasis:names:specification:ubl:schema:xsd:Invoice-2"'
  + ' xmlns:cac="urn:oasis:names:specification:ubl:schema:xsd:CommonAggregateComponents-2"'
  + ' xmlns:cbc="urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2"'
  + ' xmlns:ext="urn:oasis:names:specification:ubl:schema:xsd:CommonExtensionComponents-2">';
export const ROOT_END = '</Invoice>';
const CUR = ['currencyID', 'SAR'];

export interface Parts { head: string; partB: string }

export function buildParts(c: Calculated): Parts {
  const h = new X().leaf('cbc:ProfileID', 'reporting:1.0').leaf('cbc:ID', c.invoiceNumber).leaf('cbc:UUID', c.uuid)
    .leaf('cbc:IssueDate', c.issueDate).leaf('cbc:IssueTime', c.issueTime)
    .leaf('cbc:InvoiceTypeCode', c.typeCode, 'name', '0200000')
    .leaf('cbc:DocumentCurrencyCode', 'SAR').leaf('cbc:TaxCurrencyCode', 'SAR');
  if (c.isNote) {
    h.open('cac:BillingReference').open('cac:InvoiceDocumentReference').leaf('cbc:ID', c.billingReference)
      .close('cac:InvoiceDocumentReference').close('cac:BillingReference');
  }
  return { head: h.toString(), partB: partB(c) };
}

export function chainReferences(icv: bigint, pih: string): string {
  return new X().open('cac:AdditionalDocumentReference').leaf('cbc:ID', 'ICV').leaf('cbc:UUID', icv.toString())
    .close('cac:AdditionalDocumentReference')
    .open('cac:AdditionalDocumentReference').leaf('cbc:ID', 'PIH').open('cac:Attachment')
    .leaf('cbc:EmbeddedDocumentBinaryObject', pih, 'mimeCode', 'text/plain')
    .close('cac:Attachment').close('cac:AdditionalDocumentReference').toString();
}

export function qrAndSignatureMarker(qr: string): string {
  return new X().open('cac:AdditionalDocumentReference').leaf('cbc:ID', 'QR').open('cac:Attachment')
    .leaf('cbc:EmbeddedDocumentBinaryObject', qr, 'mimeCode', 'text/plain')
    .close('cac:Attachment').close('cac:AdditionalDocumentReference')
    .open('cac:Signature').leaf('cbc:ID', 'urn:oasis:names:specification:ubl:signature:Invoice')
    .leaf('cbc:SignatureMethod', 'urn:oasis:names:specification:ubl:dsig:enveloped:xades').close('cac:Signature').toString();
}

function partB(c: Calculated): string {
  const x = new X();
  const s = c.seller;
  x.open('cac:AccountingSupplierParty').open('cac:Party')
    .open('cac:PartyIdentification').leaf('cbc:ID', s.identification.value, 'schemeID', s.identification.scheme).close('cac:PartyIdentification')
    .open('cac:PostalAddress').leaf('cbc:StreetName', s.address.street).leaf('cbc:BuildingNumber', s.address.buildingNumber)
    .leaf('cbc:PlotIdentification', s.address.additionalNumber)
    .leaf('cbc:CitySubdivisionName', s.address.district).leaf('cbc:CityName', s.address.city).leaf('cbc:PostalZone', s.address.postalZone)
    .open('cac:Country').leaf('cbc:IdentificationCode', 'SA').close('cac:Country').close('cac:PostalAddress')
    .open('cac:PartyTaxScheme').leaf('cbc:CompanyID', s.vatNumber).open('cac:TaxScheme').leaf('cbc:ID', 'VAT').close('cac:TaxScheme').close('cac:PartyTaxScheme')
    .open('cac:PartyLegalEntity').leaf('cbc:RegistrationName', s.name).close('cac:PartyLegalEntity')
    .close('cac:Party').close('cac:AccountingSupplierParty');

  x.open('cac:AccountingCustomerParty');
  if (c.buyer) {
    x.open('cac:Party');
    if (c.buyer.vatNumber != null) {
      x.open('cac:PartyTaxScheme').leaf('cbc:CompanyID', c.buyer.vatNumber).open('cac:TaxScheme').leaf('cbc:ID', 'VAT')
        .close('cac:TaxScheme').close('cac:PartyTaxScheme');
    }
    x.open('cac:PartyLegalEntity').leaf('cbc:RegistrationName', c.buyer.name).close('cac:PartyLegalEntity').close('cac:Party');
  }
  x.close('cac:AccountingCustomerParty');

  x.open('cac:PaymentMeans').leaf('cbc:PaymentMeansCode', c.paymentMeansCode);
  if (c.isNote) x.leaf('cbc:InstructionNote', c.noteReason);
  x.close('cac:PaymentMeans');

  const t = c.totals;
  x.open('cac:TaxTotal').leaf('cbc:TaxAmount', t.vatTotal, ...CUR).close('cac:TaxTotal');
  x.open('cac:TaxTotal').leaf('cbc:TaxAmount', t.vatTotal, ...CUR);
  for (const st of c.subtotals) {
    x.open('cac:TaxSubtotal').leaf('cbc:TaxableAmount', st.taxable, ...CUR).leaf('cbc:TaxAmount', st.tax, ...CUR)
      .open('cac:TaxCategory').leaf('cbc:ID', st.category, 'schemeAgencyID', '6', 'schemeID', 'UN/ECE 5305').leaf('cbc:Percent', st.rate);
    if (st.exemptionCode != null) x.leaf('cbc:TaxExemptionReasonCode', st.exemptionCode).leaf('cbc:TaxExemptionReason', st.exemptionText ?? '');
    x.open('cac:TaxScheme').leaf('cbc:ID', 'VAT', 'schemeAgencyID', '6', 'schemeID', 'UN/ECE 5153').close('cac:TaxScheme')
      .close('cac:TaxCategory').close('cac:TaxSubtotal');
  }
  x.close('cac:TaxTotal');
  x.open('cac:LegalMonetaryTotal').leaf('cbc:LineExtensionAmount', t.lineExtension, ...CUR).leaf('cbc:TaxExclusiveAmount', t.taxExclusive, ...CUR)
    .leaf('cbc:TaxInclusiveAmount', t.taxInclusive, ...CUR).leaf('cbc:AllowanceTotalAmount', '0.00', ...CUR)
    .leaf('cbc:PrepaidAmount', '0.00', ...CUR).leaf('cbc:PayableAmount', t.payable, ...CUR).close('cac:LegalMonetaryTotal');
  for (const l of c.lines) {
    x.open('cac:InvoiceLine').leaf('cbc:ID', String(l.id)).leaf('cbc:InvoicedQuantity', l.quantity, 'unitCode', 'PCE')
      .leaf('cbc:LineExtensionAmount', l.net, ...CUR)
      .open('cac:TaxTotal').leaf('cbc:TaxAmount', l.vat, ...CUR).leaf('cbc:RoundingAmount', l.gross, ...CUR).close('cac:TaxTotal')
      .open('cac:Item').leaf('cbc:Name', l.name).open('cac:ClassifiedTaxCategory').leaf('cbc:ID', l.category).leaf('cbc:Percent', l.rate)
      .open('cac:TaxScheme').leaf('cbc:ID', 'VAT').close('cac:TaxScheme').close('cac:ClassifiedTaxCategory').close('cac:Item')
      .open('cac:Price').leaf('cbc:PriceAmount', l.unitPrice, ...CUR).close('cac:Price').close('cac:InvoiceLine');
  }
  return x.toString();
}

const sp = (n: number) => ' '.repeat(n);

export function signedProperties(signingTime: string, c: Credentials): string {
  return '<xades:SignedProperties xmlns:xades="http://uri.etsi.org/01903/v1.3.2#" Id="xadesSignedProperties">\n'
    + sp(36) + '<xades:SignedSignatureProperties>\n'
    + sp(40) + `<xades:SigningTime>${signingTime}</xades:SigningTime>\n`
    + sp(40) + '<xades:SigningCertificate>\n'
    + sp(44) + '<xades:Cert>\n'
    + sp(48) + '<xades:CertDigest>\n'
    + sp(52) + '<ds:DigestMethod xmlns:ds="http://www.w3.org/2000/09/xmldsig#" Algorithm="http://www.w3.org/2001/04/xmlenc#sha256"/>\n'
    + sp(52) + `<ds:DigestValue xmlns:ds="http://www.w3.org/2000/09/xmldsig#">${c.certificateHash}</ds:DigestValue>\n`
    + sp(48) + '</xades:CertDigest>\n'
    + sp(48) + '<xades:IssuerSerial>\n'
    + sp(52) + `<ds:X509IssuerName xmlns:ds="http://www.w3.org/2000/09/xmldsig#">${escText(c.issuerName)}</ds:X509IssuerName>\n`
    + sp(52) + `<ds:X509SerialNumber xmlns:ds="http://www.w3.org/2000/09/xmldsig#">${c.serialNumber}</ds:X509SerialNumber>\n`
    + sp(48) + '</xades:IssuerSerial>\n'
    + sp(44) + '</xades:Cert>\n'
    + sp(40) + '</xades:SigningCertificate>\n'
    + sp(36) + '</xades:SignedSignatureProperties>\n'
    + sp(32) + '</xades:SignedProperties>';
}

export function ublExtensions(invoiceHash: string, spHash: string, signature: string, c: Credentials, signedProps: string): string {
  return '<ext:UBLExtensions>\n'
    + '    <ext:UBLExtension>\n'
    + '        <ext:ExtensionURI>urn:oasis:names:specification:ubl:dsig:enveloped:xades</ext:ExtensionURI>\n'
    + '        <ext:ExtensionContent>\n'
    + '            <sig:UBLDocumentSignatures xmlns:sac="urn:oasis:names:specification:ubl:schema:xsd:SignatureAggregateComponents-2" xmlns:sbc="urn:oasis:names:specification:ubl:schema:xsd:SignatureBasicComponents-2" xmlns:sig="urn:oasis:names:specification:ubl:schema:xsd:CommonSignatureComponents-2">\n'
    + '                <sac:SignatureInformation>\n'
    + '                    <cbc:ID>urn:oasis:names:specification:ubl:signature:1</cbc:ID>\n'
    + '                    <sbc:ReferencedSignatureID>urn:oasis:names:specification:ubl:signature:Invoice</sbc:ReferencedSignatureID>\n'
    + '                    <ds:Signature xmlns:ds="http://www.w3.org/2000/09/xmldsig#" Id="signature">\n'
    + '                        <ds:SignedInfo>\n'
    + '                            <ds:CanonicalizationMethod Algorithm="http://www.w3.org/2006/12/xml-c14n11"/>\n'
    + '                            <ds:SignatureMethod Algorithm="http://www.w3.org/2001/04/xmldsig-more#ecdsa-sha256"/>\n'
    + '                            <ds:Reference Id="invoiceSignedData" URI="">\n'
    + '                                <ds:Transforms>\n'
    + '                                    <ds:Transform Algorithm="http://www.w3.org/TR/1999/REC-xpath-19991116">\n'
    + '                                        <ds:XPath>not(//ancestor-or-self::ext:UBLExtensions)</ds:XPath>\n'
    + '                                    </ds:Transform>\n'
    + '                                    <ds:Transform Algorithm="http://www.w3.org/TR/1999/REC-xpath-19991116">\n'
    + '                                        <ds:XPath>not(//ancestor-or-self::cac:Signature)</ds:XPath>\n'
    + '                                    </ds:Transform>\n'
    + '                                    <ds:Transform Algorithm="http://www.w3.org/TR/1999/REC-xpath-19991116">\n'
    + "                                        <ds:XPath>not(//ancestor-or-self::cac:AdditionalDocumentReference[cbc:ID='QR'])</ds:XPath>\n"
    + '                                    </ds:Transform>\n'
    + '                                    <ds:Transform Algorithm="http://www.w3.org/2006/12/xml-c14n11"/>\n'
    + '                                </ds:Transforms>\n'
    + '                                <ds:DigestMethod Algorithm="http://www.w3.org/2001/04/xmlenc#sha256"/>\n'
    + `                                <ds:DigestValue>${invoiceHash}</ds:DigestValue>\n`
    + '                            </ds:Reference>\n'
    + '                            <ds:Reference Type="http://www.w3.org/2000/09/xmldsig#SignatureProperties" URI="#xadesSignedProperties">\n'
    + '                                <ds:DigestMethod Algorithm="http://www.w3.org/2001/04/xmlenc#sha256"/>\n'
    + `                                <ds:DigestValue>${spHash}</ds:DigestValue>\n`
    + '                            </ds:Reference>\n'
    + '                        </ds:SignedInfo>\n'
    + `                        <ds:SignatureValue>${signature}</ds:SignatureValue>\n`
    + '                        <ds:KeyInfo>\n'
    + '                            <ds:X509Data>\n'
    + `                                <ds:X509Certificate>${c.certificateBase64}</ds:X509Certificate>\n`
    + '                            </ds:X509Data>\n'
    + '                        </ds:KeyInfo>\n'
    + '                        <ds:Object>\n'
    + '                            <xades:QualifyingProperties xmlns:xades="http://uri.etsi.org/01903/v1.3.2#" Target="signature">\n'
    + `                                ${signedProps}\n`
    + '                            </xades:QualifyingProperties>\n'
    + '                        </ds:Object>\n'
    + '                    </ds:Signature>\n'
    + '                </sac:SignatureInformation>\n'
    + '            </sig:UBLDocumentSignatures>\n'
    + '        </ext:ExtensionContent>\n'
    + '    </ext:UBLExtension>\n'
    + '</ext:UBLExtensions>';
}

// ---------- credentials, signing, QR ----------

export interface Credentials {
  deviceId: string;
  privateKey: Uint8Array;
  certificateBase64: string;
  certificateHash: string;
  issuerName: string;
  serialNumber: string;
  publicKeyDer: Buffer;
  certificateSignature: Buffer;
}

const RDN_NAMES: Record<string, string> = {
  '2.5.4.3': 'CN', '2.5.4.6': 'C', '2.5.4.10': 'O', '2.5.4.11': 'OU', '2.5.4.7': 'L', '2.5.4.8': 'ST',
  '0.9.2342.19200300.100.1.25': 'DC', '1.2.840.113549.1.9.1': 'E',
};

const escRdn = (v: string) => [...v].map((c, i, a) =>
  (',+"\\<>;'.includes(c) || (i === 0 && (c === '#' || c === ' ')) || (i === a.length - 1 && c === ' ') ? '\\' : '') + c).join('');

export const sha256 = (b: Uint8Array | string) => createHash('sha256').update(b).digest();
export const b64HexSha256 = (b: Uint8Array | string) => Buffer.from(createHash('sha256').update(b).digest('hex')).toString('base64');

export function loadCredentials(deviceId: string, certPem: string, keyPem: string): Credentials {
  const m = /-----BEGIN CERTIFICATE-----([\s\S]+?)-----END CERTIFICATE-----/.exec(certPem);
  if (!m) throw new Error('not a PEM certificate');
  const der = Buffer.from(m[1].replace(/\s+/g, ''), 'base64');
  const cert = readTlv(der, 0);
  const [tbsT, , sigT] = children(der, cert);
  let tbs = children(der, tbsT);
  if (tbs[0].tag === 0xa0) tbs = tbs.slice(1); // explicit version
  const [serialT, , issuerT, , , spkiT] = tbs;
  const issuer = children(der, issuerT).map((set) => children(der, set).map((atv) => {
    const [typeT, valT] = children(der, atv);
    const type = oid(der, typeT);
    return `${RDN_NAMES[type] ?? type}=${escRdn(der.subarray(valT.valueStart, valT.end).toString('utf8'))}`;
  }).join('+')).reverse().join(', ');
  const spki = children(der, spkiT);
  const point = der.subarray(spki[1].valueStart + 1, spki[1].end); // skip BIT STRING unused-bits byte

  const jwk = createPrivateKey(keyPem).export({ format: 'jwk' });
  if (jwk.crv !== 'secp256k1' || !jwk.d) throw new Error('private key is not secp256k1');
  const privateKey = Buffer.from(jwk.d, 'base64url');
  if (!Buffer.from(secp256k1.getPublicKey(privateKey, false)).equals(Buffer.from(secp256k1.Point.fromBytes(point).toBytes(false)))) {
    throw new Error(`private key does not match the certificate of device ${deviceId}`);
  }
  const certificateBase64 = der.toString('base64');
  return {
    deviceId, privateKey, certificateBase64, certificateHash: b64HexSha256(certificateBase64), issuerName: issuer,
    serialNumber: integer(der, serialT).toString(), publicKeyDer: der.subarray(spkiT.start, spkiT.end),
    certificateSignature: der.subarray(sigT.valueStart + 1, sigT.end),
  };
}

export function qr(values: Uint8Array[]): string {
  const chunks: Uint8Array[] = [];
  values.forEach((v, i) => {
    if (v.length > 255) throw new Error(`QR tag ${i + 1} exceeds 255 bytes`);
    chunks.push(Uint8Array.of(i + 1, v.length), v);
  });
  return Buffer.concat(chunks).toString('base64');
}

export interface Signed { invoiceHash: string; qr: string; xml: string }

/** Chain-dependent part: runs while the device row is locked. */
export function signInvoice(c: Calculated, cr: Credentials, p: Parts, icv: bigint, pih: string, signingTime: string): Signed {
  const refs = chainReferences(icv, pih);
  const hash = sha256(ROOT_START + p.head + refs + p.partB + ROOT_END);
  const invoiceHash = hash.toString('base64');
  // prehash (SHA-256 of the hash bytes), RFC 6979 deterministic k, low-S: the library defaults
  const signature = Buffer.from(secp256k1.sign(hash, cr.privateKey, { format: 'der' })).toString('base64');
  const sp = signedProperties(signingTime, cr);
  const code = qr([
    Buffer.from(c.seller.name), Buffer.from(c.seller.vatNumber), Buffer.from(`${c.issueDate}T${c.issueTime}`),
    Buffer.from(c.totals.taxInclusive), Buffer.from(c.totals.vatTotal), Buffer.from(invoiceHash), Buffer.from(signature),
    cr.publicKeyDer, cr.certificateSignature,
  ]);
  const xml = XML_DECLARATION + ROOT_START + ublExtensions(invoiceHash, b64HexSha256(sp), signature, cr, sp)
    + p.head + refs + qrAndSignatureMarker(code) + p.partB + ROOT_END;
  return { invoiceHash, qr: code, xml };
}
