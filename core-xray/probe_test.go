package yumi

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/dns/localdns"
	"github.com/xtls/xray-core/infra/conf/serial"
	"github.com/xtls/xray-core/transport/internet"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
)

type probeCallbackRecorder struct {
	mu      sync.Mutex
	results map[string]int
	order   []string
	ch      chan string
}

func newProbeCallbackRecorder() *probeCallbackRecorder {
	return &probeCallbackRecorder{
		results: make(map[string]int),
		ch:      make(chan string, 32),
	}
}

func (r *probeCallbackRecorder) OnResult(tag string, delay int) {
	r.mu.Lock()
	r.results[tag] = delay
	r.order = append(r.order, tag)
	r.mu.Unlock()
	select {
	case r.ch <- tag:
	default:
	}
}

func (r *probeCallbackRecorder) snapshot() map[string]int {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make(map[string]int, len(r.results))
	for k, v := range r.results {
		out[k] = v
	}
	return out
}

type captureLogger struct {
	mu    sync.Mutex
	lines []string
}

func (l *captureLogger) Log(level int, message string) {
	l.mu.Lock()
	l.lines = append(l.lines, fmt.Sprintf("%d:%s", level, message))
	l.mu.Unlock()
}

func (l *captureLogger) count() int {
	l.mu.Lock()
	defer l.mu.Unlock()
	return len(l.lines)
}

func freeTCPPort(t *testing.T) int {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("freeTCPPort: %v", err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	_ = ln.Close()
	return port
}

func freeUDPPort(t *testing.T) int {
	t.Helper()
	pc, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("freeUDPPort: %v", err)
	}
	port := pc.LocalAddr().(*net.UDPAddr).Port
	_ = pc.Close()
	return port
}

func startXrayTestServer(t *testing.T, configJSON string) *core.Instance {
	t.Helper()
	cfg, err := serial.LoadJSONConfig(strings.NewReader(configJSON))
	if err != nil {
		t.Fatalf("LoadJSONConfig server: %v", err)
	}
	inst, err := core.New(cfg)
	if err != nil {
		t.Fatalf("core.New server: %v", err)
	}
	// core.New resets xray-core's global system dialer obm to the test server's manager;
	// restore compositeObm so subsequent StartProbe dialerProxy lookups route to probe handlers.
	if probeHost.Load() != nil && !IsRunning() {
		internet.InitSystemDialer(localdns.New(), compositeObm)
	}
	if err := inst.Start(); err != nil {
		_ = inst.Close()
		t.Fatalf("inst.Start server: %v", err)
	}
	t.Cleanup(func() { _ = inst.Close() })
	return inst
}

func generatePinnedSelfSignedCert(t *testing.T, dnsName string) (certLines []string, keyLines []string, sha256Hex string) {
	t.Helper()
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("GenerateKey: %v", err)
	}
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: dnsName},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(24 * time.Hour),
		KeyUsage:     x509.KeyUsageKeyEncipherment | x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		DNSNames:     []string{dnsName},
		IPAddresses:  []net.IP{net.ParseIP("127.0.0.1")},
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &priv.PublicKey, priv)
	if err != nil {
		t.Fatalf("CreateCertificate: %v", err)
	}
	keyDER, err := x509.MarshalECPrivateKey(priv)
	if err != nil {
		t.Fatalf("MarshalECPrivateKey: %v", err)
	}
	certPEM := string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}))
	keyPEM := string(pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER}))
	sum := sha256.Sum256(der)
	return strings.Split(strings.TrimSpace(certPEM), "\n"),
		strings.Split(strings.TrimSpace(keyPEM), "\n"),
		hex.EncodeToString(sum[:])
}

func TestStartProbeStreamsResultsAndCancels(t *testing.T) {
	_ = Stop()

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()
	probeURL := srv.URL + "/generate_204"

	// Local Xray VLESS server for TCP and Fragment probes.
	vlessPort := freeTCPPort(t)
	vlessUUID := "11111111-2222-3333-4444-555555555555"
	serverCfg := fmt.Sprintf(`{
		"log": {"loglevel": "none"},
		"inbounds": [{
			"tag": "in-vless",
			"listen": "127.0.0.1",
			"port": %d,
			"protocol": "vless",
			"settings": {
				"clients": [{"id": "%s"}],
				"decryption": "none"
			}
		}],
		"outbounds": [{
			"tag": "direct",
			"protocol": "freedom",
			"settings": {"finalRules": [{"action": "allow", "ip": ["127.0.0.1/32"]}]}
		}]
	}`, vlessPort, vlessUUID)
	startXrayTestServer(t, serverCfg)

	// Black-hole TCP listener that accepts but never writes back, forcing timeout unless cancelled.
	stallLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen stall: %v", err)
	}
	defer stallLn.Close()
	var held []net.Conn
	var heldMu sync.Mutex
	go func() {
		for {
			c, err := stallLn.Accept()
			if err != nil {
				return
			}
			heldMu.Lock()
			held = append(held, c)
			heldMu.Unlock()
		}
	}()
	defer func() {
		heldMu.Lock()
		for _, c := range held {
			_ = c.Close()
		}
		heldMu.Unlock()
	}()
	stallPort := stallLn.Addr().(*net.TCPAddr).Port
	deadPort := freeTCPPort(t)

	probeCfg := fmt.Sprintf(`{
		"outbounds": [
			{
				"tag": "proxy-ok",
				"protocol": "vless",
				"settings": {
					"vnext": [{
						"address": "127.0.0.1",
						"port": %d,
						"users": [{"id": "%s", "encryption": "none"}]
					}]
				}
			},
			{
				"tag": "proxy-frag",
				"protocol": "vless",
				"settings": {
					"vnext": [{
						"address": "127.0.0.1",
						"port": %d,
						"users": [{"id": "%s", "encryption": "none"}]
					}]
				},
				"streamSettings": {
					"sockopt": {"dialerProxy": "fragment"}
				}
			},
			{
				"tag": "proxy-dead",
				"protocol": "vless",
				"settings": {
					"vnext": [{
						"address": "127.0.0.1",
						"port": %d,
						"users": [{"id": "%s", "encryption": "none"}]
					}]
				}
			},
			{
				"tag": "fragment",
				"protocol": "freedom",
				"settings": {
					"domainStrategy": "AsIs",
					"fragment": {"packets": "1-3", "length": "10-20", "interval": "1-2"}
				}
			},
			{"tag": "direct", "protocol": "freedom", "settings": {"domainStrategy": "AsIs"}}
		]
	}`, vlessPort, vlessUUID, vlessPort, vlessUUID, deadPort, vlessUUID)

	rec := newProbeCallbackRecorder()
	sess, err := StartProbe(probeCfg, "proxy-ok proxy-frag proxy-dead", probeURL, 2000, 3, rec)
	if err != nil {
		t.Fatalf("StartProbe: %v", err)
	}
	sess.Await()

	got := rec.snapshot()
	if got["proxy-ok"] <= 0 {
		t.Fatalf("expected proxy-ok > 0 ms, got %v", got)
	}
	if got["proxy-frag"] <= 0 {
		t.Fatalf("expected proxy-frag > 0 ms, got %v", got)
	}
	if got["proxy-dead"] != -1 {
		t.Fatalf("expected proxy-dead = -1, got %v", got)
	}

	// Verify Cancel aborts a stalling probe well before its 8s timeout and suppresses late callbacks.
	stallCfg := fmt.Sprintf(`{
		"outbounds": [
			{
				"tag": "proxy-ok",
				"protocol": "vless",
				"settings": {
					"vnext": [{
						"address": "127.0.0.1",
						"port": %d,
						"users": [{"id": "%s", "encryption": "none"}]
					}]
				}
			},
			{
				"tag": "proxy-stall",
				"protocol": "vless",
				"settings": {
					"vnext": [{
						"address": "127.0.0.1",
						"port": %d,
						"users": [{"id": "%s", "encryption": "none"}]
					}]
				}
			}
		]
	}`, vlessPort, vlessUUID, stallPort, vlessUUID)

	recCancel := newProbeCallbackRecorder()
	cancelStart := time.Now()
	sess2, err := StartProbe(stallCfg, "proxy-ok proxy-stall", probeURL, 8000, 2, recCancel)
	if err != nil {
		t.Fatalf("StartProbe(cancel): %v", err)
	}
	select {
	case firstTag := <-recCancel.ch:
		if firstTag != "proxy-ok" {
			t.Fatalf("expected proxy-ok to stream first, got %q", firstTag)
		}
	case <-time.After(3 * time.Second):
		sess2.Cancel()
		t.Fatal("timed out waiting for streaming proxy-ok callback before Wait()")
	}
	sess2.Cancel()
	sess2.Await()
	if elapsed := time.Since(cancelStart); elapsed > 2500*time.Millisecond {
		t.Fatalf("Cancel()+Wait() took too long: %v", elapsed)
	}
	afterCancel := recCancel.snapshot()
	if _, leaked := afterCancel["proxy-stall"]; leaked {
		t.Fatalf("expected cancelled proxy-stall not to emit late callback, got %v", afterCancel)
	}
}

func TestStartProbeHysteria2SalamanderAndSharedEndpointMultiAuth(t *testing.T) {
	_ = Stop()

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()
	probeURL := srv.URL + "/generate_204"

	certLines, keyLines, certHash := generatePinnedSelfSignedCert(t, "hy2.test.local")
	hyPort := freeUDPPort(t)
	salamanderPass := "obfs-secret-key"

	serverDoc := map[string]any{
		"log": map[string]any{"loglevel": "none"},
		"inbounds": []any{
			map[string]any{
				"tag":      "in-hy2",
				"listen":   "127.0.0.1",
				"port":     hyPort,
				"protocol": "hysteria",
				"settings": map[string]any{
					"version": 2,
					"users": []any{
						map[string]any{"auth": "good-pass"},
					},
				},
				"streamSettings": map[string]any{
					"network":  "hysteria",
					"security": "tls",
					"tlsSettings": map[string]any{
						"certificates": []any{
							map[string]any{
								"certificate": certLines,
								"key":         keyLines,
							},
						},
					},
					"hysteriaSettings": map[string]any{
						"version": 2,
					},
					"finalmask": map[string]any{
						"udp": []any{
							map[string]any{
								"type":     "salamander",
								"settings": map[string]any{"password": salamanderPass},
							},
						},
					},
				},
			},
		},
		"outbounds": []any{
			map[string]any{
				"tag":      "direct",
				"protocol": "freedom",
				"settings": map[string]any{
					"finalRules": []any{
						map[string]any{
							"action": "allow",
							"ip":     []string{"127.0.0.1/32"},
						},
					},
				},
			},
		},
	}
	serverBytes, err := json.Marshal(serverDoc)
	if err != nil {
		t.Fatalf("marshal hy2 server config: %v", err)
	}
	startXrayTestServer(t, string(serverBytes))

	buildHyOutbound := func(tag, auth string) map[string]any {
		return map[string]any{
			"tag":      tag,
			"protocol": "hysteria",
			"settings": map[string]any{
				"version": 2,
				"address": "127.0.0.1",
				"port":    hyPort,
			},
			"streamSettings": map[string]any{
				"network":  "hysteria",
				"security": "tls",
				"tlsSettings": map[string]any{
					"serverName":           "hy2.test.local",
					"pinnedPeerCertSha256": certHash,
				},
				"hysteriaSettings": map[string]any{
					"version": 2,
					"auth":    auth,
				},
				"finalmask": map[string]any{
					"udp": []any{
						map[string]any{
							"type":     "salamander",
							"settings": map[string]any{"password": salamanderPass},
						},
					},
				},
			},
		}
	}

	probeDoc := map[string]any{
		"outbounds": []any{
			buildHyOutbound("proxy-hy-bad", "wrong-pass"),
			buildHyOutbound("proxy-hy-good", "good-pass"),
		},
	}
	probeBytes, err := json.Marshal(probeDoc)
	if err != nil {
		t.Fatalf("marshal hy2 probe config: %v", err)
	}

	rec := newProbeCallbackRecorder()
	sess, err := StartProbe(string(probeBytes), "proxy-hy-bad proxy-hy-good", probeURL, 3000, 2, rec)
	if err != nil {
		t.Fatalf("StartProbe(hy2): %v", err)
	}
	sess.Await()

	got := rec.snapshot()
	if got["proxy-hy-good"] <= 0 {
		t.Fatalf("expected proxy-hy-good > 0 ms with Salamander + cert pin, got %v", got)
	}
	if got["proxy-hy-bad"] != -1 {
		t.Fatalf("expected proxy-hy-bad = -1 (no shared cache bleed on same ip:port), got %v", got)
	}
}

func TestStartProbeCoexistsWithLiveCore(t *testing.T) {
	_ = Stop()
	defer func() {
		SetLogger(nil)
		_ = Stop()
	}()

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()
	probeURL := srv.URL + "/generate_204"

	vlessPort := freeTCPPort(t)
	vlessUUID := "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
	serverCfg := fmt.Sprintf(`{
		"log": {"loglevel": "none"},
		"inbounds": [{
			"tag": "in-vless",
			"listen": "127.0.0.1",
			"port": %d,
			"protocol": "vless",
			"settings": {
				"clients": [{"id": "%s"}],
				"decryption": "none"
			}
		}],
		"outbounds": [{
			"tag": "direct",
			"protocol": "freedom",
			"settings": {"finalRules": [{"action": "allow", "ip": ["127.0.0.1/32"]}]}
		}]
	}`, vlessPort, vlessUUID)
	startXrayTestServer(t, serverCfg)

	liveCfg := fmt.Sprintf(`{
		"log": {"loglevel": "info"},
		"inbounds": [{
			"tag": "tun-in",
			"protocol": "tun",
			"settings": {"name": "tun0", "mtu": 1400, "userLevel": 0}
		}],
		"outbounds": [
			{
				"tag": "proxy-live",
				"protocol": "vless",
				"settings": {
					"vnext": [{
						"address": "127.0.0.1",
						"port": %d,
						"users": [{"id": "%s", "encryption": "none"}]
					}]
				}
			},
			{"tag": "direct", "protocol": "freedom", "settings": {"domainStrategy": "AsIs"}}
		],
		"routing": {
			"balancers": [{"tag": "proxy", "selector": ["proxy-"]}],
			"rules": []
		}
	}`, vlessPort, vlessUUID)

	probeCfg := fmt.Sprintf(`{
		"outbounds": [
			{
				"tag": "proxy-a",
				"protocol": "vless",
				"settings": {
					"vnext": [{
						"address": "127.0.0.1",
						"port": %d,
						"users": [{"id": "%s", "encryption": "none"}]
					}]
				},
				"streamSettings": {"sockopt": {"dialerProxy": "fragment"}}
			},
			{
				"tag": "proxy-b",
				"protocol": "vless",
				"settings": {
					"vnext": [{
						"address": "127.0.0.1",
						"port": %d,
						"users": [{"id": "%s", "encryption": "none"}]
					}]
				}
			},
			{
				"tag": "fragment",
				"protocol": "freedom",
				"settings": {
					"domainStrategy": "AsIs",
					"fragment": {"packets": "1-3", "length": "10-20", "interval": "1-2"}
				}
			},
			{"tag": "direct", "protocol": "freedom", "settings": {"domainStrategy": "AsIs"}}
		]
	}`, vlessPort, vlessUUID, vlessPort, vlessUUID)

	t.Run("probe_while_tunnel_connected", func(t *testing.T) {
		logger := &captureLogger{}
		SetLogger(logger)

		ep := channel.New(16, 1400, "")
		defer ep.Close()
		if err := startCore(liveCfg, 0, "proxy-live", testProtector{}, &testGuard{allow: true}, ep); err != nil {
			t.Fatalf("startCore failed: %v", err)
		}
		defer func() { _ = Stop() }()

		code, err := ProbeHTTP(probeURL, 2000, false)
		if err != nil || code != http.StatusNoContent {
			t.Fatalf("live ProbeHTTP before probe failed: code=%d err=%v", code, err)
		}
		beforeLogs := logger.count()

		rec := newProbeCallbackRecorder()
		sess, err := StartProbe(probeCfg, "proxy-a proxy-b", probeURL, 2000, 2, rec)
		if err != nil {
			t.Fatalf("StartProbe while connected: %v", err)
		}
		sess.Await()

		got := rec.snapshot()
		if got["proxy-a"] <= 0 || got["proxy-b"] <= 0 {
			t.Fatalf("expected probes to succeed while connected, got %v", got)
		}

		// Live tunnel and logger must still work undisturbed after probe finishes.
		code, err = ProbeHTTP(probeURL, 2000, false)
		if err != nil || code != http.StatusNoContent {
			t.Fatalf("live ProbeHTTP after probe failed: code=%d err=%v", code, err)
		}
		if logger.count() < beforeLogs {
			t.Fatalf("logger count regressed: before=%d after=%d", beforeLogs, logger.count())
		}
	})

	t.Run("tunnel_starts_and_stops_mid_probe", func(t *testing.T) {
		var slowHits atomic.Int32
		slowSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			slowHits.Add(1)
			select {
			case <-time.After(250 * time.Millisecond):
				w.WriteHeader(http.StatusNoContent)
			case <-r.Context().Done():
			}
		}))
		defer slowSrv.Close()
		slowURL := slowSrv.URL + "/generate_204"

		// Pre-warm probeHost so startCore & StartProbe mirror real lifecycle cleanly.
		rec := newProbeCallbackRecorder()
		sess, err := StartProbe(probeCfg, "proxy-a proxy-b", slowURL, 3000, 2, rec)
		if err != nil {
			t.Fatalf("StartProbe mid-toggle: %v", err)
		}

		time.Sleep(50 * time.Millisecond)
		ep := channel.New(16, 1400, "")
		defer ep.Close()
		if err := startCore(liveCfg, 0, "proxy-live", testProtector{}, &testGuard{allow: true}, ep); err != nil {
			sess.Cancel()
			sess.Await()
			t.Fatalf("startCore mid-probe failed: %v", err)
		}

		code, err := ProbeHTTP(probeURL, 2000, false)
		if err != nil || code != http.StatusNoContent {
			_ = Stop()
			sess.Cancel()
			sess.Await()
			t.Fatalf("live ProbeHTTP mid-probe failed: code=%d err=%v", code, err)
		}

		if err := Stop(); err != nil {
			sess.Cancel()
			sess.Await()
			t.Fatalf("Stop mid-probe failed: %v", err)
		}

		sess.Await()
		got := rec.snapshot()
		if got["proxy-a"] <= 0 || got["proxy-b"] <= 0 {
			t.Fatalf("expected probes to finish cleanly across start/stop, got %v (slowHits=%d)", got, slowHits.Load())
		}
	})
}

func TestStartProbeDeadServerFailFast(t *testing.T) {
	_ = Stop()

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()
	probeURL := srv.URL + "/generate_204"

	deadPort := freeTCPPort(t)
	vlessUUID := "11111111-2222-3333-4444-555555555555"
	probeCfg := fmt.Sprintf(`{
		"outbounds": [
			{
				"tag": "dead-tcp",
				"protocol": "vless",
				"settings": {
					"vnext": [{
						"address": "127.0.0.1",
						"port": %d,
						"users": [{"id": "%s", "encryption": "none"}]
					}]
				}
			},
			{
				"tag": "dead-frag",
				"protocol": "vless",
				"settings": {
					"vnext": [{
						"address": "127.0.0.1",
						"port": %d,
						"users": [{"id": "%s", "encryption": "none"}]
					}]
				},
				"streamSettings": {"sockopt": {"dialerProxy": "fragment"}}
			},
			{
				"tag": "fragment",
				"protocol": "freedom",
				"settings": {
					"domainStrategy": "AsIs",
					"fragment": {"packets": "1-3", "length": "10-20", "interval": "1-2"}
				}
			}
		]
	}`, deadPort, vlessUUID, deadPort, vlessUUID)

	rec := newProbeCallbackRecorder()
	start := time.Now()
	sess, err := StartProbe(probeCfg, "dead-tcp dead-frag", probeURL, 5000, 2, rec)
	if err != nil {
		t.Fatalf("StartProbe(dead): %v", err)
	}
	sess.Await()
	elapsed := time.Since(start)

	got := rec.snapshot()
	if got["dead-tcp"] != -1 || got["dead-frag"] != -1 {
		t.Fatalf("expected both dead outbounds to return -1, got %v", got)
	}
	// Without fail-fast, Xray's retry.ExponentialBackoff(5, 200) / (5, 100) sleeps 1-2s per dead
	// outbound even on immediate ECONNREFUSED.
	if elapsed > 600*time.Millisecond {
		t.Fatalf("dead probes should fail fast instead of waiting on ExponentialBackoff, took %v", elapsed)
	}
}

func TestStartProbeFastCancelOnStalledProtocols(t *testing.T) {
	_ = Stop()

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()
	probeURL := srv.URL + "/generate_204"

	// Fast working VLESS server to signal when the sweep is actively running.
	vlessPort := freeTCPPort(t)
	vlessUUID := "22222222-3333-4444-5555-666666666666"
	serverCfg := fmt.Sprintf(`{
		"log": {"loglevel": "none"},
		"inbounds": [{
			"tag": "in-vless",
			"listen": "127.0.0.1",
			"port": %d,
			"protocol": "vless",
			"settings": {
				"clients": [{"id": "%s"}],
				"decryption": "none"
			}
		}],
		"outbounds": [{
			"tag": "direct",
			"protocol": "freedom",
			"settings": {"finalRules": [{"action": "allow", "ip": ["127.0.0.1/32"]}]}
		}]
	}`, vlessPort, vlessUUID)
	startXrayTestServer(t, serverCfg)

	// Black-hole TCP listener that accepts connections and holds them silently.
	stallLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen tcp stall: %v", err)
	}
	defer stallLn.Close()
	var acceptedTCP atomic.Int32
	var heldMu sync.Mutex
	var held []net.Conn
	go func() {
		for {
			c, err := stallLn.Accept()
			if err != nil {
				return
			}
			acceptedTCP.Add(1)
			heldMu.Lock()
			held = append(held, c)
			heldMu.Unlock()
		}
	}()
	defer func() {
		heldMu.Lock()
		for _, c := range held {
			_ = c.Close()
		}
		heldMu.Unlock()
	}()
	stallTCPPort := stallLn.Addr().(*net.TCPAddr).Port

	// Black-hole UDP listener for stalled Hysteria2 QUIC handshakes.
	udpConn, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen udp stall: %v", err)
	}
	defer udpConn.Close()
	go func() {
		buf := make([]byte, 2048)
		for {
			if _, _, err := udpConn.ReadFrom(buf); err != nil {
				return
			}
		}
	}()
	stallUDPPort := udpConn.LocalAddr().(*net.UDPAddr).Port

	_, _, certHash := generatePinnedSelfSignedCert(t, "stall.test.local")

	probeDoc := map[string]any{
		"outbounds": []any{
			map[string]any{
				"tag":      "proxy-ok",
				"protocol": "vless",
				"settings": map[string]any{
					"vnext": []any{map[string]any{
						"address": "127.0.0.1",
						"port":    vlessPort,
						"users":   []any{map[string]any{"id": vlessUUID, "encryption": "none"}},
					}},
				},
			},
			map[string]any{
				"tag":      "stall-tcp",
				"protocol": "vless",
				"settings": map[string]any{
					"vnext": []any{map[string]any{
						"address": "127.0.0.1",
						"port":    stallTCPPort,
						"users":   []any{map[string]any{"id": vlessUUID, "encryption": "none"}},
					}},
				},
			},
			map[string]any{
				"tag":      "stall-frag",
				"protocol": "vless",
				"settings": map[string]any{
					"vnext": []any{map[string]any{
						"address": "127.0.0.1",
						"port":    stallTCPPort,
						"users":   []any{map[string]any{"id": vlessUUID, "encryption": "none"}},
					}},
				},
				"streamSettings": map[string]any{
					"sockopt": map[string]any{"dialerProxy": "fragment"},
				},
			},
			map[string]any{
				"tag":      "stall-grpc",
				"protocol": "vless",
				"settings": map[string]any{
					"vnext": []any{map[string]any{
						"address": "127.0.0.1",
						"port":    stallTCPPort,
						"users":   []any{map[string]any{"id": vlessUUID, "encryption": "none"}},
					}},
				},
				"streamSettings": map[string]any{
					"network":      "grpc",
					"security":     "none",
					"grpcSettings": map[string]any{"serviceName": "svc", "authority": "stall.test.local"},
				},
			},
			map[string]any{
				"tag":      "stall-xhttp",
				"protocol": "vless",
				"settings": map[string]any{
					"vnext": []any{map[string]any{
						"address": "127.0.0.1",
						"port":    stallTCPPort,
						"users":   []any{map[string]any{"id": vlessUUID, "encryption": "none"}},
					}},
				},
				"streamSettings": map[string]any{
					"network":       "xhttp",
					"security":      "none",
					"xhttpSettings": map[string]any{"path": "/xhttp", "mode": "stream-one"},
				},
			},
			map[string]any{
				"tag":      "stall-hy2",
				"protocol": "hysteria",
				"settings": map[string]any{
					"version": 2,
					"address": "127.0.0.1",
					"port":    stallUDPPort,
				},
				"streamSettings": map[string]any{
					"network":  "hysteria",
					"security": "tls",
					"tlsSettings": map[string]any{
						"serverName":           "stall.test.local",
						"pinnedPeerCertSha256": certHash,
					},
					"hysteriaSettings": map[string]any{
						"version": 2,
						"auth":    "secret",
					},
				},
			},
			map[string]any{
				"tag":      "fragment",
				"protocol": "freedom",
				"settings": map[string]any{
					"domainStrategy": "AsIs",
					"fragment":       map[string]any{"packets": "1-3", "length": "10-20", "interval": "1-2"},
				},
			},
		},
	}
	probeBytes, err := json.Marshal(probeDoc)
	if err != nil {
		t.Fatalf("marshal stalled probe config: %v", err)
	}

	rec := newProbeCallbackRecorder()
	tags := "proxy-ok stall-tcp stall-frag stall-grpc stall-xhttp stall-hy2"
	sess, err := StartProbe(string(probeBytes), tags, probeURL, 10000, 6, rec)
	if err != nil {
		t.Fatalf("StartProbe(stalled): %v", err)
	}

	select {
	case first := <-rec.ch:
		if first != "proxy-ok" {
			t.Fatalf("expected proxy-ok first, got %q", first)
		}
	case <-time.After(3 * time.Second):
		sess.Cancel()
		sess.Await()
		t.Fatal("timed out waiting for proxy-ok callback")
	}

	// Wait briefly until stalled TCP/gRPC/XHTTP/fragment dials have actually connected.
	waitDeadline := time.Now().Add(500 * time.Millisecond)
	for time.Now().Before(waitDeadline) && acceptedTCP.Load() < 4 {
		time.Sleep(5 * time.Millisecond)
	}

	cancelStart := time.Now()
	sess.Cancel()
	sess.Await()
	cancelElapsed := time.Since(cancelStart)

	if cancelElapsed > 500*time.Millisecond {
		t.Fatalf("Cancel()+Await() on stalled protocols took too long: %v", cancelElapsed)
	}
	if cnt := yumiGrpcConnCount(); cnt != 0 {
		t.Fatalf("expected 0 active yumi-grpc ClientConns after cancelled probe, got %d", cnt)
	}
	got := rec.snapshot()
	if got["proxy-ok"] <= 0 {
		t.Fatalf("expected proxy-ok > 0 ms, got %v", got)
	}
	for _, stalledTag := range []string{"stall-tcp", "stall-frag", "stall-grpc", "stall-xhttp", "stall-hy2"} {
		if _, leaked := got[stalledTag]; leaked {
			t.Fatalf("expected cancelled %s not to emit late callback, got %v", stalledTag, got)
		}
	}
}

func TestStartProbeXhttpTLSWorkingAndCleanup(t *testing.T) {
	_ = Stop()

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()
	probeURL := srv.URL + "/generate_204"

	certLines, keyLines, certHash := generatePinnedSelfSignedCert(t, "xhttp.test.local")
	xhttpPort := freeTCPPort(t)
	vlessUUID := "33333333-4444-5555-6666-777777777777"

	serverDoc := map[string]any{
		"log": map[string]any{"loglevel": "none"},
		"inbounds": []any{
			map[string]any{
				"tag":      "in-xhttp",
				"listen":   "127.0.0.1",
				"port":     xhttpPort,
				"protocol": "vless",
				"settings": map[string]any{
					"clients":    []any{map[string]any{"id": vlessUUID}},
					"decryption": "none",
				},
				"streamSettings": map[string]any{
					"network":  "xhttp",
					"security": "tls",
					"tlsSettings": map[string]any{
						"alpn": []string{"h2"},
						"certificates": []any{
							map[string]any{
								"certificate": certLines,
								"key":         keyLines,
							},
						},
					},
					"xhttpSettings": map[string]any{
						"path": "/xhttp-probe",
						"mode": "stream-one",
					},
				},
			},
		},
		"outbounds": []any{
			map[string]any{
				"tag":      "direct",
				"protocol": "freedom",
				"settings": map[string]any{
					"finalRules": []any{
						map[string]any{"action": "allow", "ip": []string{"127.0.0.1/32"}},
					},
				},
			},
		},
	}
	serverBytes, err := json.Marshal(serverDoc)
	if err != nil {
		t.Fatalf("marshal xhttp server: %v", err)
	}
	startXrayTestServer(t, string(serverBytes))

	probeDoc := map[string]any{
		"outbounds": []any{
			map[string]any{
				"tag":      "proxy-xhttp",
				"protocol": "vless",
				"settings": map[string]any{
					"vnext": []any{map[string]any{
						"address": "127.0.0.1",
						"port":    xhttpPort,
						"users":   []any{map[string]any{"id": vlessUUID, "encryption": "none"}},
					}},
				},
				"streamSettings": map[string]any{
					"network":  "xhttp",
					"security": "tls",
					"tlsSettings": map[string]any{
						"serverName":           "xhttp.test.local",
						"alpn":                 []string{"h2"},
						"pinnedPeerCertSha256": certHash,
					},
					"xhttpSettings": map[string]any{
						"path": "/xhttp-probe",
						"mode": "stream-one",
					},
				},
			},
		},
	}
	probeBytes, err := json.Marshal(probeDoc)
	if err != nil {
		t.Fatalf("marshal xhttp probe: %v", err)
	}

	rec := newProbeCallbackRecorder()
	sess, err := StartProbe(string(probeBytes), "proxy-xhttp", probeURL, 3000, 1, rec)
	if err != nil {
		t.Fatalf("StartProbe(xhttp): %v", err)
	}
	sess.Await()

	got := rec.snapshot()
	if got["proxy-xhttp"] <= 0 {
		t.Fatalf("expected proxy-xhttp > 0 ms over TLS/H2 XHTTP, got %v", got)
	}
}

func TestStartProbe500OutboundsHighConcurrencyAndThroughput(t *testing.T) {
	_ = Stop()

	var inflight atomic.Int32
	var maxInflight atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		cur := inflight.Add(1)
		for {
			prev := maxInflight.Load()
			if cur <= prev || maxInflight.CompareAndSwap(prev, cur) {
				break
			}
		}
		time.Sleep(15 * time.Millisecond)
		inflight.Add(-1)
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()
	probeURL := srv.URL + "/generate_204"

	vlessPort := freeTCPPort(t)
	deadPort := freeTCPPort(t)
	vlessUUID := "44444444-5555-6666-7777-888888888888"
	serverCfg := fmt.Sprintf(`{
		"log": {"loglevel": "none"},
		"inbounds": [{
			"tag": "in-vless",
			"listen": "127.0.0.1",
			"port": %d,
			"protocol": "vless",
			"settings": {
				"clients": [{"id": "%s"}],
				"decryption": "none"
			}
		}],
		"outbounds": [{
			"tag": "direct",
			"protocol": "freedom",
			"settings": {"finalRules": [{"action": "allow", "ip": ["127.0.0.1/32"]}]}
		}]
	}`, vlessPort, vlessUUID)
	startXrayTestServer(t, serverCfg)

	const totalNodes = 500
	outbounds := make([]any, 0, totalNodes+2)
	tags := make([]string, 0, totalNodes)
	expectedAlive := make(map[string]bool, totalNodes)

	for i := 0; i < totalNodes; i++ {
		tag := fmt.Sprintf("proxy-%03d", i)
		tags = append(tags, tag)
		switch {
		case i == totalNodes-1:
			// Deliberately invalid protocol settings on one outbound to verify fault isolation:
			// the other 499 healthy/dead outbounds must still probe cleanly.
			outbounds = append(outbounds, map[string]any{
				"tag":      tag,
				"protocol": "vless",
				"settings": map[string]any{"vnext": []any{}},
			})
			expectedAlive[tag] = false
		case i%5 == 0:
			// Dead TCP outbound (100 of 500) — verifies fail-fast under load.
			outbounds = append(outbounds, map[string]any{
				"tag":      tag,
				"protocol": "vless",
				"settings": map[string]any{
					"vnext": []any{map[string]any{
						"address": "127.0.0.1",
						"port":    deadPort,
						"users":   []any{map[string]any{"id": vlessUUID, "encryption": "none"}},
					}},
				},
			})
			expectedAlive[tag] = false
		case i%10 == 3:
			// Working fragmented outbound (50 of 500).
			outbounds = append(outbounds, map[string]any{
				"tag":      tag,
				"protocol": "vless",
				"settings": map[string]any{
					"vnext": []any{map[string]any{
						"address": "127.0.0.1",
						"port":    vlessPort,
						"users":   []any{map[string]any{"id": vlessUUID, "encryption": "none"}},
					}},
				},
				"streamSettings": map[string]any{
					"sockopt": map[string]any{"dialerProxy": "fragment"},
				},
			})
			expectedAlive[tag] = true
		default:
			// Working direct TCP VLESS outbound (349 of 500).
			outbounds = append(outbounds, map[string]any{
				"tag":      tag,
				"protocol": "vless",
				"settings": map[string]any{
					"vnext": []any{map[string]any{
						"address": "127.0.0.1",
						"port":    vlessPort,
						"users":   []any{map[string]any{"id": vlessUUID, "encryption": "none"}},
					}},
				},
			})
			expectedAlive[tag] = true
		}
	}
	outbounds = append(outbounds,
		map[string]any{
			"tag":      "fragment",
			"protocol": "freedom",
			"settings": map[string]any{
				"domainStrategy": "AsIs",
				"fragment":       map[string]any{"packets": "1-3", "length": "10-20", "interval": "1-2"},
			},
		},
		map[string]any{
			"tag":      "direct",
			"protocol": "freedom",
			"settings": map[string]any{"domainStrategy": "AsIs"},
		},
	)

	probeBytes, err := json.Marshal(map[string]any{"outbounds": outbounds})
	if err != nil {
		t.Fatalf("marshal 500-node probe config: %v", err)
	}

	rec := &probeCallbackRecorder{
		results: make(map[string]int, totalNodes),
		ch:      make(chan string, totalNodes),
	}
	start := time.Now()
	sess, err := StartProbe(string(probeBytes), strings.Join(tags, " "), probeURL, 3000, 48, rec)
	if err != nil {
		t.Fatalf("StartProbe(500): %v", err)
	}
	sess.Await()
	elapsed := time.Since(start)

	got := rec.snapshot()
	if len(got) != totalNodes {
		t.Fatalf("expected %d results, got %d", totalNodes, len(got))
	}
	for tag, wantAlive := range expectedAlive {
		delay, ok := got[tag]
		if !ok {
			t.Fatalf("missing result for %s", tag)
		}
		if wantAlive && delay <= 0 {
			t.Fatalf("expected %s > 0 ms, got %d", tag, delay)
		}
		if !wantAlive && delay != -1 {
			t.Fatalf("expected %s = -1, got %d", tag, delay)
		}
	}
	if peak := maxInflight.Load(); peak <= 32 {
		t.Fatalf("expected concurrency 48 to exceed old 32 cap, peak in-flight was %d", peak)
	}
	if elapsed > 6*time.Second {
		t.Fatalf("500-node sweep took too long: %v (peak inflight=%d)", elapsed, maxInflight.Load())
	}
	t.Logf("500-outbound sweep (399 alive + 100 dead + 1 malformed) finished in %v (peak inflight=%d)", elapsed, maxInflight.Load())
}

func BenchmarkStartProbe500Outbounds(b *testing.B) {
	_ = Stop()

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()
	probeURL := srv.URL + "/generate_204"

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		b.Fatalf("listen: %v", err)
	}
	vlessPort := ln.Addr().(*net.TCPAddr).Port
	_ = ln.Close()

	vlessUUID := "55555555-6666-7777-8888-999999999999"
	serverCfg := fmt.Sprintf(`{
		"log": {"loglevel": "none"},
		"inbounds": [{
			"tag": "in-vless",
			"listen": "127.0.0.1",
			"port": %d,
			"protocol": "vless",
			"settings": {
				"clients": [{"id": "%s"}],
				"decryption": "none"
			}
		}],
		"outbounds": [{
			"tag": "direct",
			"protocol": "freedom",
			"settings": {"finalRules": [{"action": "allow", "ip": ["127.0.0.1/32"]}]}
		}]
	}`, vlessPort, vlessUUID)
	cfg, err := serial.LoadJSONConfig(strings.NewReader(serverCfg))
	if err != nil {
		b.Fatalf("LoadJSONConfig: %v", err)
	}
	inst, err := core.New(cfg)
	if err != nil {
		b.Fatalf("core.New: %v", err)
	}
	if err := inst.Start(); err != nil {
		_ = inst.Close()
		b.Fatalf("inst.Start: %v", err)
	}
	defer inst.Close()

	const totalNodes = 500
	outbounds := make([]any, 0, totalNodes)
	tags := make([]string, 0, totalNodes)
	for i := 0; i < totalNodes; i++ {
		tag := fmt.Sprintf("proxy-%03d", i)
		tags = append(tags, tag)
		outbounds = append(outbounds, map[string]any{
			"tag":      tag,
			"protocol": "vless",
			"settings": map[string]any{
				"vnext": []any{map[string]any{
					"address": "127.0.0.1",
					"port":    vlessPort,
					"users":   []any{map[string]any{"id": vlessUUID, "encryption": "none"}},
				}},
			},
		})
	}
	probeBytes, err := json.Marshal(map[string]any{"outbounds": outbounds})
	if err != nil {
		b.Fatalf("marshal: %v", err)
	}
	probeJSON := string(probeBytes)
	joinedTags := strings.Join(tags, " ")

	noopCb := &noopProbeCallback{}
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		sess, err := StartProbe(probeJSON, joinedTags, probeURL, 3000, 48, noopCb)
		if err != nil {
			b.Fatalf("StartProbe: %v", err)
		}
		sess.Await()
	}
}

type noopProbeCallback struct{}

func (*noopProbeCallback) OnResult(string, int) {}

func TestStartProbeIsolatesMalformedStreamSettings(t *testing.T) {
	_ = Stop()

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()
	probeURL := srv.URL + "/generate_204"

	vlessPort := freeTCPPort(t)
	vlessUUID := "66666666-7777-8888-9999-aaaaaaaaaaaa"
	serverCfg := fmt.Sprintf(`{
		"log": {"loglevel": "none"},
		"inbounds": [{
			"tag": "in-vless",
			"listen": "127.0.0.1",
			"port": %d,
			"protocol": "vless",
			"settings": {
				"clients": [{"id": "%s"}],
				"decryption": "none"
			}
		}],
		"outbounds": [{
			"tag": "direct",
			"protocol": "freedom",
			"settings": {"finalRules": [{"action": "allow", "ip": ["127.0.0.1/32"]}]}
		}]
	}`, vlessPort, vlessUUID)
	startXrayTestServer(t, serverCfg)

	validOutbound := func(tag string) map[string]any {
		return map[string]any{
			"tag":      tag,
			"protocol": "vless",
			"settings": map[string]any{
				"vnext": []any{map[string]any{
					"address": "127.0.0.1",
					"port":    vlessPort,
					"users":   []any{map[string]any{"id": vlessUUID, "encryption": "none"}},
				}},
			},
		}
	}

	probeDoc := map[string]any{
		"outbounds": []any{
			validOutbound("proxy-ok-1"),
			// Invalid streamSettings JSON type (security must be string): previously broke
			// json.Unmarshal of the entire outbounds slice before any worker started.
			map[string]any{
				"tag":      "proxy-bad-stream-json",
				"protocol": "vless",
				"settings": map[string]any{
					"vnext": []any{map[string]any{
						"address": "127.0.0.1",
						"port":    vlessPort,
						"users":   []any{map[string]any{"id": vlessUUID, "encryption": "none"}},
					}},
				},
				"streamSettings": map[string]any{
					"security": 12345,
				},
			},
			// Invalid xhttp extra field type that fails Build().
			map[string]any{
				"tag":      "proxy-bad-xhttp-extra",
				"protocol": "vless",
				"settings": map[string]any{
					"vnext": []any{map[string]any{
						"address": "127.0.0.1",
						"port":    vlessPort,
						"users":   []any{map[string]any{"id": vlessUUID, "encryption": "none"}},
					}},
				},
				"streamSettings": map[string]any{
					"network": "xhttp",
					"xhttpSettings": map[string]any{
						"path": "/x",
						"extra": map[string]any{
							"noGRPCHeader": "not-a-bool",
						},
					},
				},
			},
			validOutbound("proxy-ok-2"),
			// Malformed unused support outbound must also be skipped without failing the sweep.
			map[string]any{
				"tag":            "bad-support",
				"protocol":       "freedom",
				"streamSettings": map[string]any{"security": 999},
			},
		},
	}
	probeBytes, err := json.Marshal(probeDoc)
	if err != nil {
		t.Fatalf("marshal probeDoc: %v", err)
	}

	rec := newProbeCallbackRecorder()
	sess, err := StartProbe(
		string(probeBytes),
		"proxy-ok-1 proxy-bad-stream-json proxy-bad-xhttp-extra proxy-ok-2",
		probeURL,
		2000,
		4,
		rec,
	)
	if err != nil {
		t.Fatalf("StartProbe should isolate malformed outbounds, got error: %v", err)
	}
	sess.Await()

	got := rec.snapshot()
	if got["proxy-ok-1"] <= 0 {
		t.Fatalf("expected proxy-ok-1 > 0 ms, got %v", got)
	}
	if got["proxy-ok-2"] <= 0 {
		t.Fatalf("expected proxy-ok-2 > 0 ms, got %v", got)
	}
	if got["proxy-bad-stream-json"] != -1 {
		t.Fatalf("expected proxy-bad-stream-json = -1, got %v", got)
	}
	if got["proxy-bad-xhttp-extra"] != -1 {
		t.Fatalf("expected proxy-bad-xhttp-extra = -1, got %v", got)
	}

	// Verify JSONC comment fallback still parses cleanly.
	jsonc := fmt.Sprintf(`{
		// comment forces serial.DecodeJSONConfig fallback
		"outbounds": [{
			"tag": "proxy-jsonc",
			"protocol": "vless",
			"settings": {
				"vnext": [{
					"address": "127.0.0.1",
					"port": %d,
					"users": [{"id": "%s", "encryption": "none"}]
				}]
			}
		}]
	}`, vlessPort, vlessUUID)
	recJSONC := newProbeCallbackRecorder()
	sessJSONC, err := StartProbe(jsonc, "proxy-jsonc", probeURL, 2000, 1, recJSONC)
	if err != nil {
		t.Fatalf("StartProbe(JSONC): %v", err)
	}
	sessJSONC.Await()
	if gotJSONC := recJSONC.snapshot(); gotJSONC["proxy-jsonc"] <= 0 {
		t.Fatalf("expected proxy-jsonc > 0 ms, got %v", gotJSONC)
	}
}

type serializedCallbackChecker struct {
	active        atomic.Int32
	maxConcurrent atomic.Int32
	count         atomic.Int32
	cancelOnFirst bool
	sessReady     chan struct{}
	sess          *ProbeSession
}

func (c *serializedCallbackChecker) setSession(s *ProbeSession) {
	c.sess = s
	if c.sessReady != nil {
		close(c.sessReady)
	}
}

func (c *serializedCallbackChecker) OnResult(_ string, _ int) {
	cur := c.active.Add(1)
	for {
		prev := c.maxConcurrent.Load()
		if cur <= prev || c.maxConcurrent.CompareAndSwap(prev, cur) {
			break
		}
	}
	time.Sleep(2 * time.Millisecond)
	if c.cancelOnFirst {
		if c.count.Add(1) == 1 {
			if c.sessReady != nil {
				<-c.sessReady
			}
			if c.sess != nil {
				c.sess.Cancel()
			}
		}
	} else {
		c.count.Add(1)
	}
	c.active.Add(-1)
}

func TestStartProbeSerializesCallbacksAndAllowsCancelInsideCallback(t *testing.T) {
	_ = Stop()

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()
	probeURL := srv.URL + "/generate_204"

	vlessPort := freeTCPPort(t)
	vlessUUID := "77777777-8888-9999-aaaa-bbbbbbbbbbbb"
	serverCfg := fmt.Sprintf(`{
		"log": {"loglevel": "none"},
		"inbounds": [{
			"tag": "in-vless",
			"listen": "127.0.0.1",
			"port": %d,
			"protocol": "vless",
			"settings": {
				"clients": [{"id": "%s"}],
				"decryption": "none"
			}
		}],
		"outbounds": [{
			"tag": "direct",
			"protocol": "freedom",
			"settings": {"finalRules": [{"action": "allow", "ip": ["127.0.0.1/32"]}]}
		}]
	}`, vlessPort, vlessUUID)
	startXrayTestServer(t, serverCfg)

	const total = 24
	outbounds := make([]any, 0, total)
	tags := make([]string, 0, total)
	for i := 0; i < total; i++ {
		tag := fmt.Sprintf("proxy-ser-%02d", i)
		tags = append(tags, tag)
		outbounds = append(outbounds, map[string]any{
			"tag":      tag,
			"protocol": "vless",
			"settings": map[string]any{
				"vnext": []any{map[string]any{
					"address": "127.0.0.1",
					"port":    vlessPort,
					"users":   []any{map[string]any{"id": vlessUUID, "encryption": "none"}},
				}},
			},
		})
	}
	probeBytes, err := json.Marshal(map[string]any{"outbounds": outbounds})
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}

	// 1. All 24 concurrent workers must serialize through emitMu (maxConcurrent == 1).
	checker := &serializedCallbackChecker{}
	sess, err := StartProbe(string(probeBytes), strings.Join(tags, " "), probeURL, 3000, total, checker)
	if err != nil {
		t.Fatalf("StartProbe(serialize): %v", err)
	}
	sess.Await()
	if got := checker.count.Load(); got != total {
		t.Fatalf("expected %d callbacks, got %d", total, got)
	}
	if peak := checker.maxConcurrent.Load(); peak != 1 {
		t.Fatalf("expected strictly serialized OnResult callbacks (maxConcurrent=1), got %d", peak)
	}

	// 2. Calling sess.Cancel() synchronously inside OnResult must not deadlock and must suppress tail callbacks.
	cancelChecker := &serializedCallbackChecker{
		cancelOnFirst: true,
		sessReady:     make(chan struct{}),
	}
	sess2, err := StartProbe(string(probeBytes), strings.Join(tags, " "), probeURL, 3000, total, cancelChecker)
	if err != nil {
		t.Fatalf("StartProbe(cancel-in-cb): %v", err)
	}
	cancelChecker.setSession(sess2)

	awaited := make(chan struct{})
	go func() {
		sess2.Await()
		close(awaited)
	}()
	select {
	case <-awaited:
	case <-time.After(3 * time.Second):
		t.Fatal("Cancel() inside OnResult deadlocked or stalled Await()")
	}
	if peak := cancelChecker.maxConcurrent.Load(); peak != 1 {
		t.Fatalf("expected serialized OnResult under cancel-in-callback (maxConcurrent=1), got %d", peak)
	}
	if got := cancelChecker.count.Load(); got != 1 {
		t.Fatalf("expected Cancel() inside first OnResult to suppress all subsequent callbacks, got %d", got)
	}
}
