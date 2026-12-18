// Command zatca-signer serves the ZATCA simplified-invoice signing API (spec/API.md).
package main

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"sort"
	"strconv"
	"strings"
	"syscall"
	"time"
	_ "time/tzdata" // Asia/Riyadh without relying on the host's zoneinfo

	"zatca/signer/internal/api"
	"zatca/signer/internal/store"
	"zatca/signer/internal/zatca"
)

func env(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

func main() {
	if err := run(); err != nil {
		slog.Error("fatal", "err", err)
		os.Exit(1)
	}
}

func run() error {
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	certPEM, err := os.ReadFile(env("ZATCA_DEVICE_CERT_PATH", "../keys/dev/cert.pem"))
	if err != nil {
		return err
	}
	keyPEM, err := os.ReadFile(env("ZATCA_DEVICE_KEY_PATH", "../keys/dev/private-key.pem"))
	if err != nil {
		return err
	}
	pool, _ := strconv.Atoi(env("ZATCA_DB_POOL", "20"))
	st, err := store.Open(ctx, env("ZATCA_PG_URL", "postgres://zatca:zatca@localhost:55432/zatca_go"), int32(pool))
	if err != nil {
		return err
	}
	defer st.Close()

	creds := map[string]*zatca.Credentials{}
	for _, id := range strings.Split(env("ZATCA_DEVICE_IDS", "egs-1"), ",") {
		id = strings.TrimSpace(id)
		if id == "" {
			continue
		}
		c, err := zatca.LoadCredentials(id, certPEM, keyPEM)
		if err != nil {
			return err
		}
		creds[id] = c
		if err := st.EnsureDevice(ctx, id, zatca.GenesisPIH); err != nil {
			return err
		}
	}
	var poolIDs []string
	for _, id := range strings.Split(os.Getenv("ZATCA_AUTO_POOL"), ",") {
		if id = strings.TrimSpace(id); id != "" {
			if creds[id] == nil {
				return errors.New("auto pool device " + id + " is not configured")
			}
			poolIDs = append(poolIDs, id)
		}
	}
	if len(poolIDs) == 0 {
		for id := range creds {
			poolIDs = append(poolIDs, id)
		}
		sort.Strings(poolIDs)
	}
	zone, err := time.LoadLocation("Asia/Riyadh")
	if err != nil {
		return err
	}
	srv := &http.Server{
		Addr:              ":" + env("PORT", "8080"),
		Handler:           (&api.Server{Creds: creds, Pool: store.NewPool(poolIDs), Store: st, Zone: zone, FixedSigningTime: os.Getenv("ZATCA_FIXED_SIGNING_TIME")}).Routes(),
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       30 * time.Second,
		WriteTimeout:      30 * time.Second,
	}
	go func() {
		<-ctx.Done()
		shutdown, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		_ = srv.Shutdown(shutdown)
	}()
	slog.Info("listening", "addr", srv.Addr, "devices", len(creds))
	if err := srv.ListenAndServe(); !errors.Is(err, http.ErrServerClosed) {
		return err
	}
	return nil
}
