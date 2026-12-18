// Package api exposes the HTTP contract of spec/API.md.
package api

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"strings"
	"time"

	"zatca/signer/internal/store"
	"zatca/signer/internal/zatca"
)

const maxBody = 5 << 20

type Server struct {
	Creds            map[string]*zatca.Credentials
	Pool             *store.Pool
	Store            *store.Store
	Zone             *time.Location
	FixedSigningTime string
}

func (s *Server) Routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /v1/invoices/simplified/sign", s.sign)
	mux.HandleFunc("GET /v1/invoices/{uuid}", s.get)
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) {
		writeJSON(w, 200, map[string]string{"status": "UP"})
	})
	return mux
}

type totals = zatca.Totals

type signResponse struct {
	UUID                string `json:"uuid"`
	DeviceID            string `json:"deviceId"`
	InvoiceNumber       string `json:"invoiceNumber"`
	ICV                 int64  `json:"icv"`
	InvoiceHash         string `json:"invoiceHash"`
	PreviousInvoiceHash string `json:"previousInvoiceHash"`
	SigningTime         string `json:"signingTime"`
	QRCode              string `json:"qrCode"`
	Totals              totals `json:"totals"`
	SignedXML           string `json:"signedXml"`
}

func responseOf(i *store.Invoice) signResponse {
	return signResponse{i.UUID, i.DeviceID, i.InvoiceNumber, i.ICV, i.InvoiceHash, i.PreviousHash, i.SigningTime,
		i.QRCode, totals{LineExtension: i.LineExtension, TaxExclusive: i.TaxExclusive, VATTotal: i.VATTotal, TaxInclusive: i.TaxInclusive, Payable: i.Payable},
		base64.StdEncoding.EncodeToString([]byte(i.SignedXML))}
}

type problem struct {
	Type   string             `json:"type"`
	Title  string             `json:"title"`
	Status int                `json:"status"`
	Detail string             `json:"detail"`
	Errors []zatca.FieldError `json:"errors"`
}

func writeProblem(w http.ResponseWriter, status int, title, detail string, errs []zatca.FieldError) {
	if errs == nil {
		errs = []zatca.FieldError{}
	}
	w.Header().Set("Content-Type", "application/problem+json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(problem{"about:blank", title, status, detail, errs})
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func (s *Server) sign(w http.ResponseWriter, r *http.Request) {
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxBody))
	if err != nil {
		writeProblem(w, 400, "Malformed request", "request body too large or unreadable", nil)
		return
	}
	var req zatca.SignRequest
	dec := json.NewDecoder(bytes.NewReader(body))
	if err := dec.Decode(&req); err != nil || dec.More() {
		writeProblem(w, 400, "Malformed request", "request body is not valid JSON for this API", nil)
		return
	}
	calc, err := zatca.Calculate(&req)
	if err != nil {
		var ve *zatca.ValidationError
		var tm *zatca.TotalsMismatch
		switch {
		case errors.As(err, &ve):
			writeProblem(w, 400, "Validation failed", ve.Error(), ve.Errors)
		case errors.As(err, &tm):
			writeProblem(w, 422, "Business rule violated", tm.Error(), tm.Errors)
		default:
			s.internal(w, err)
		}
		return
	}
	if _, ok := s.Creds[calc.DeviceID]; calc.DeviceID != "" && !ok {
		writeProblem(w, 404, "Not found", "unknown deviceId "+calc.DeviceID, nil)
		return
	}
	sum := sha256.Sum256(body)
	fingerprint := hex.EncodeToString(sum[:])
	ctx := r.Context()

	if existing, err := s.Store.Find(ctx, calc.UUID); err != nil {
		s.internal(w, err)
		return
	} else if existing != nil {
		s.replay(w, existing, fingerprint)
		return
	}

	parts := zatca.BuildParts(calc) // chain-independent XML, built before taking the device lock
	inv, err := s.Store.SignLocked(ctx, calc.DeviceID, s.Pool, func(device string, icv int64, pih string) (*store.Invoice, error) {
		creds := s.Creds[device]
		signingTime := s.FixedSigningTime
		if signingTime == "" {
			signingTime = time.Now().In(s.Zone).Format("2006-01-02T15:04:05")
		}
		signed, err := zatca.SignInvoice(calc, creds, parts, icv, pih, signingTime)
		if err != nil {
			return nil, err
		}
		t := calc.Totals
		return &store.Invoice{UUID: calc.UUID, DeviceID: device, InvoiceNumber: calc.InvoiceNumber, ICV: icv,
			InvoiceHash: signed.InvoiceHash, PreviousHash: pih, SigningTime: signingTime, QRCode: signed.QR,
			LineExtension: t.LineExtension, TaxExclusive: t.TaxExclusive, VATTotal: t.VATTotal,
			TaxInclusive: t.TaxInclusive, Payable: t.Payable, SignedXML: signed.XML, RequestFingerprint: fingerprint}, nil
	})
	if errors.Is(err, store.ErrDuplicate) {
		existing, ferr := s.Store.Find(ctx, calc.UUID)
		if ferr != nil || existing == nil {
			s.internal(w, errors.Join(err, ferr))
			return
		}
		s.replay(w, existing, fingerprint)
		return
	}
	if err != nil {
		s.internal(w, err)
		return
	}
	writeJSON(w, 201, responseOf(inv))
}

func (s *Server) replay(w http.ResponseWriter, existing *store.Invoice, fingerprint string) {
	if existing.RequestFingerprint != fingerprint {
		writeProblem(w, 409, "Conflict", "uuid "+existing.UUID+" was already signed with a different request", nil)
		return
	}
	writeJSON(w, 200, responseOf(existing))
}

func (s *Server) get(w http.ResponseWriter, r *http.Request) {
	uuid := strings.ToLower(r.PathValue("uuid"))
	inv, err := s.Store.Find(r.Context(), uuid)
	if err != nil {
		s.internal(w, err)
		return
	}
	if inv == nil {
		writeProblem(w, 404, "Not found", "no invoice with uuid "+uuid, nil)
		return
	}
	writeJSON(w, 200, responseOf(inv))
}

func (s *Server) internal(w http.ResponseWriter, err error) {
	slog.Error("unexpected error", "err", err)
	writeProblem(w, 500, "Internal error", "unexpected error", nil)
}
