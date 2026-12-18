// Package store keeps the per-device ICV/PIH chain and the signed invoices in PostgreSQL.
package store

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"sync/atomic"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"
)

const schema = `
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
);`

type Invoice struct {
	UUID, DeviceID, InvoiceNumber string
	ICV                           int64
	InvoiceHash, PreviousHash     string
	SigningTime, QRCode           string
	LineExtension, TaxExclusive   string
	VATTotal, TaxInclusive        string
	Payable, SignedXML            string
	RequestFingerprint            string
}

// ErrDuplicate means another request already stored this UUID (the transaction was rolled back).
var ErrDuplicate = errors.New("duplicate uuid")

type Store struct{ pool *pgxpool.Pool }

func Open(ctx context.Context, url string, maxConns int32) (*Store, error) {
	cfg, err := pgxpool.ParseConfig(url)
	if err != nil {
		return nil, err
	}
	cfg.MaxConns = maxConns
	pool, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		return nil, err
	}
	if _, err := pool.Exec(ctx, schema); err != nil {
		return nil, err
	}
	return &Store{pool}, nil
}

func (s *Store) Close() { s.pool.Close() }

func (s *Store) EnsureDevice(ctx context.Context, deviceID, genesis string) error {
	_, err := s.pool.Exec(ctx, `INSERT INTO egs_chain (device_id, last_icv, last_invoice_hash, updated_at)
		VALUES ($1, 0, $2, $3) ON CONFLICT (device_id) DO NOTHING`, deviceID, genesis, time.Now())
	return err
}

const cols = `uuid, device_id, invoice_number, icv, invoice_hash, previous_invoice_hash, signing_time, qr_code,
	line_extension, tax_exclusive, vat_total, tax_inclusive, payable, signed_xml, request_fingerprint`

func (s *Store) Find(ctx context.Context, uuid string) (*Invoice, error) {
	var i Invoice
	err := s.pool.QueryRow(ctx, "SELECT "+cols+" FROM signed_invoice WHERE uuid = $1", uuid).Scan(
		&i.UUID, &i.DeviceID, &i.InvoiceNumber, &i.ICV, &i.InvoiceHash, &i.PreviousHash, &i.SigningTime, &i.QRCode,
		&i.LineExtension, &i.TaxExclusive, &i.VATTotal, &i.TaxInclusive, &i.Payable, &i.SignedXML, &i.RequestFingerprint)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return &i, nil
}

// Pool is the set of devices used when a request names none.
type Pool struct {
	IDs     []string
	freeSQL string
	next    atomic.Uint64
}

func NewPool(ids []string) *Pool {
	ph := make([]string, len(ids))
	for i := range ids {
		ph[i] = fmt.Sprintf("$%d", i+1)
	}
	return &Pool{IDs: ids, freeSQL: "SELECT device_id, last_icv, last_invoice_hash FROM egs_chain WHERE device_id IN (" +
		strings.Join(ph, ", ") + ") ORDER BY updated_at, device_id LIMIT 1 FOR UPDATE SKIP LOCKED"}
}

// lockDevice locks the requested device, or for "" the least recently used free pool device; if every pool
// device is busy it waits on the next one round-robin.
func (s *Store) lockDevice(ctx context.Context, tx pgx.Tx, deviceID string, pool *Pool) (string, int64, string, error) {
	var id, hash string
	var icv int64
	if deviceID == "" {
		args := make([]any, len(pool.IDs))
		for i, d := range pool.IDs {
			args[i] = d
		}
		err := tx.QueryRow(ctx, pool.freeSQL, args...).Scan(&id, &icv, &hash)
		if err == nil {
			return id, icv, hash, nil
		}
		if !errors.Is(err, pgx.ErrNoRows) {
			return "", 0, "", err
		}
		deviceID = pool.IDs[(pool.next.Add(1)-1)%uint64(len(pool.IDs))]
	}
	err := tx.QueryRow(ctx, "SELECT device_id, last_icv, last_invoice_hash FROM egs_chain WHERE device_id = $1 FOR UPDATE",
		deviceID).Scan(&id, &icv, &hash)
	return id, icv, hash, err
}

// SignLocked locks a device's chain row (see lockDevice), lets build produce the invoice for
// (device, icv, pih), stores it and advances the chain, all in one transaction.
func (s *Store) SignLocked(ctx context.Context, deviceID string, pool *Pool, build func(device string, icv int64, pih string) (*Invoice, error)) (*Invoice, error) {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback(ctx) //nolint:errcheck // no-op after commit

	deviceID, lastICV, lastHash, err := s.lockDevice(ctx, tx, deviceID, pool)
	if err != nil {
		return nil, err
	}
	inv, err := build(deviceID, lastICV+1, lastHash)
	if err != nil {
		return nil, err
	}
	now := time.Now()
	if _, err := tx.Exec(ctx, "INSERT INTO signed_invoice ("+cols+`, created_at)
		VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14,$15,$16)`,
		inv.UUID, inv.DeviceID, inv.InvoiceNumber, inv.ICV, inv.InvoiceHash, inv.PreviousHash, inv.SigningTime,
		inv.QRCode, inv.LineExtension, inv.TaxExclusive, inv.VATTotal, inv.TaxInclusive, inv.Payable, inv.SignedXML,
		inv.RequestFingerprint, now); err != nil {
		var pg *pgconn.PgError
		if errors.As(err, &pg) && pg.Code == "23505" && pg.ConstraintName == "signed_invoice_pkey" {
			return nil, ErrDuplicate
		}
		return nil, err
	}
	if _, err := tx.Exec(ctx, "UPDATE egs_chain SET last_icv = $1, last_invoice_hash = $2, updated_at = $3 WHERE device_id = $4",
		inv.ICV, inv.InvoiceHash, now, deviceID); err != nil {
		return nil, err
	}
	if err := tx.Commit(ctx); err != nil {
		return nil, err
	}
	return inv, nil
}
