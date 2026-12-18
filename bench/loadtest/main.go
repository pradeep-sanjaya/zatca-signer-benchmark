// Closed-loop HTTP load generator for POST /v1/invoices/simplified/sign.
// Each request gets a fresh UUID (the API is idempotent per UUID, so reusing one would measure replays).
package main

import (
	"bytes"
	"crypto/rand"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"net/http"
	"os"
	"sort"
	"strings"
	"sync"
	"time"
)

func newUUID() string {
	var b [16]byte
	_, _ = rand.Read(b[:])
	b[6] = b[6]&0x0f | 0x40
	b[8] = b[8]&0x3f | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", b[0:4], b[4:6], b[6:8], b[8:10], b[10:16])
}

type result struct {
	Impl        string  `json:"impl"`
	Concurrency int     `json:"concurrency"`
	Devices     int     `json:"devices"`
	Requests    int     `json:"requests"`
	Errors      int     `json:"errors"`
	RPS         float64 `json:"rps"`
	P50         float64 `json:"p50_ms"`
	P90         float64 `json:"p90_ms"`
	P95         float64 `json:"p95_ms"`
	P99         float64 `json:"p99_ms"`
	Max         float64 `json:"max_ms"`
}

func main() {
	url := flag.String("url", "http://localhost:8080", "base URL")
	sample := flag.String("sample", "spec/samples/invoice-mixed-vat.json", "request template")
	conc := flag.Int("c", 16, "concurrent clients")
	dur := flag.Duration("d", 20*time.Second, "measured duration")
	warm := flag.Duration("warmup", 10*time.Second, "warm-up duration (not measured)")
	impl := flag.String("impl", "", "label for the JSON result")
	devices := flag.String("devices", "egs-1", "comma-separated device ids (clients are spread across them), or \"auto\" to omit deviceId")
	flag.Parse()

	raw, err := os.ReadFile(*sample)
	if err != nil {
		panic(err)
	}
	var tmpl map[string]any
	if err := json.Unmarshal(raw, &tmpl); err != nil {
		panic(err)
	}
	tr := &http.Transport{MaxIdleConns: *conc * 2, MaxIdleConnsPerHost: *conc * 2, IdleConnTimeout: time.Minute}
	client := &http.Client{Transport: tr, Timeout: 30 * time.Second}
	endpoint := *url + "/v1/invoices/simplified/sign"

	deviceList := strings.Split(*devices, ",")
	run := func(d time.Duration) ([]time.Duration, int) {
		var mu sync.Mutex
		var lat []time.Duration
		errs := 0
		deadline := time.Now().Add(d)
		var wg sync.WaitGroup
		for i := 0; i < *conc; i++ {
			wg.Add(1)
			device := deviceList[i%len(deviceList)]
			go func() {
				defer wg.Done()
				local := make([]time.Duration, 0, 4096)
				localErr := 0
				body := make(map[string]any, len(tmpl))
				for k, v := range tmpl {
					body[k] = v
				}
				if device == "auto" {
					delete(body, "deviceId") // let the service pick from its pool
				} else {
					body["deviceId"] = device
				}
				for time.Now().Before(deadline) {
					body["uuid"] = newUUID()
					payload, _ := json.Marshal(body)
					t0 := time.Now()
					resp, err := client.Post(endpoint, "application/json", bytes.NewReader(payload))
					if err != nil {
						localErr++
						continue
					}
					_, _ = io.Copy(io.Discard, resp.Body)
					resp.Body.Close()
					el := time.Since(t0)
					if resp.StatusCode != 201 {
						localErr++
						continue
					}
					local = append(local, el)
				}
				mu.Lock()
				lat = append(lat, local...)
				errs += localErr
				mu.Unlock()
			}()
		}
		wg.Wait()
		return lat, errs
	}

	run(*warm)
	lat, errs := run(*dur)
	sort.Slice(lat, func(i, j int) bool { return lat[i] < lat[j] })
	pct := func(p float64) float64 {
		if len(lat) == 0 {
			return 0
		}
		return float64(lat[int(p*float64(len(lat)-1))].Microseconds()) / 1000
	}
	r := result{Impl: *impl, Concurrency: *conc, Devices: len(deviceList), Requests: len(lat), Errors: errs,
		RPS: float64(len(lat)) / dur.Seconds(), P50: pct(0.50), P90: pct(0.90), P95: pct(0.95), P99: pct(0.99), Max: pct(1)}
	out, _ := json.Marshal(r)
	fmt.Println(string(out))
}
