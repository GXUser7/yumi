package yumi

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/xtls/xray-core/app/dispatcher"
	"github.com/xtls/xray-core/app/proxyman"
	"github.com/xtls/xray-core/common"
	xerrors "github.com/xtls/xray-core/common/errors"
	v2net "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/net/cnc"
	cserial "github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/outbound"
	"github.com/xtls/xray-core/infra/conf"
	"github.com/xtls/xray-core/infra/conf/serial"
	"github.com/xtls/xray-core/proxy"
	"github.com/xtls/xray-core/transport"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/stat"
	"github.com/xtls/xray-core/transport/pipe"
)

const (
	defaultProbeURL         = "http://cp.cloudflare.com/generate_204"
	defaultProbeTimeout     = 5 * time.Second
	minProbeTimeout         = 500 * time.Millisecond
	defaultProbeConcurrency = 32
	// Android's baseline RLIMIT_NOFILE is 1024; capping probe workers at 64 keeps transient
	// sockets well below the FD limit (including alongside an active VPN tunnel) while avoiding
	// mobile CGNAT SYN drops and CPU handshake contention that would skew measured RTT.
	maxProbeConcurrencyLimit = 64
)

// yumiCompositeObm routes internet.DialSystem dialerProxy lookups for both active probe runs
// and the live VPN tunnel without letting either overwrite the other in xray-core's global obm.
type yumiCompositeObm struct {
	mu    sync.RWMutex
	live  outbound.Manager
	probe map[string]outbound.Handler
}

var (
	compositeObm = &yumiCompositeObm{
		probe: make(map[string]outbound.Handler),
	}
	probeHost   atomic.Pointer[core.Instance]
	probeRunSeq atomic.Uint64
)

func (m *yumiCompositeObm) Type() interface{} { return outbound.ManagerType() }
func (m *yumiCompositeObm) Start() error      { return nil }
func (m *yumiCompositeObm) Close() error      { return nil }

func (m *yumiCompositeObm) GetHandler(tag string) outbound.Handler {
	m.mu.RLock()
	if h := m.probe[tag]; h != nil {
		m.mu.RUnlock()
		return h
	}
	live := m.live
	m.mu.RUnlock()
	if live != nil {
		return live.GetHandler(tag)
	}
	return nil
}

func (m *yumiCompositeObm) GetDefaultHandler() outbound.Handler {
	m.mu.RLock()
	live := m.live
	m.mu.RUnlock()
	if live != nil {
		return live.GetDefaultHandler()
	}
	return nil
}

func (m *yumiCompositeObm) AddHandler(ctx context.Context, handler outbound.Handler) error {
	m.mu.RLock()
	live := m.live
	m.mu.RUnlock()
	if live != nil {
		return live.AddHandler(ctx, handler)
	}
	return nil
}

func (m *yumiCompositeObm) RemoveHandler(ctx context.Context, tag string) error {
	m.mu.RLock()
	live := m.live
	m.mu.RUnlock()
	if live != nil {
		return live.RemoveHandler(ctx, tag)
	}
	return nil
}

func (m *yumiCompositeObm) ListHandlers(ctx context.Context) []outbound.Handler {
	m.mu.RLock()
	live := m.live
	out := make([]outbound.Handler, 0, len(m.probe))
	for _, h := range m.probe {
		out = append(out, h)
	}
	m.mu.RUnlock()
	if live != nil {
		out = append(out, live.ListHandlers(ctx)...)
	}
	return out
}

func (m *yumiCompositeObm) Select(selectors []string) []string {
	m.mu.RLock()
	live := m.live
	m.mu.RUnlock()
	if sel, ok := live.(outbound.HandlerSelector); ok {
		return sel.Select(selectors)
	}
	return nil
}

func (m *yumiCompositeObm) setLive(live outbound.Manager) {
	m.mu.Lock()
	m.live = live
	m.mu.Unlock()
}

func (m *yumiCompositeObm) addProbe(tag string, h outbound.Handler) {
	m.mu.Lock()
	m.probe[tag] = h
	m.mu.Unlock()
}

func (m *yumiCompositeObm) removeProbe(tag string) {
	m.mu.Lock()
	delete(m.probe, tag)
	m.mu.Unlock()
}

// ensureProbeHostLocked creates the minimal persistent Xray host instance used solely to construct
// temporary outbound handlers. Deliberately omits app/log so global xlog handlers are never touched.
// Must be called with [mu] held.
func ensureProbeHostLocked() (*core.Instance, error) {
	if h := probeHost.Load(); h != nil {
		return h, nil
	}
	systemDialerOnce.Do(installSystemDialer)

	cfg := &core.Config{
		App: []*cserial.TypedMessage{
			cserial.ToTypedMessage(&dispatcher.Config{}),
			cserial.ToTypedMessage(&proxyman.InboundConfig{}),
			cserial.ToTypedMessage(&proxyman.OutboundConfig{}),
		},
	}
	h, err := core.New(cfg)
	if err != nil {
		return nil, err
	}
	if err := h.Start(); err != nil {
		_ = h.Close()
		return nil, err
	}
	internet.InitSystemDialer(compositeDns, compositeObm)
	probeHost.Store(h)
	return h, nil
}

func ensureProbeHost() (*core.Instance, error) {
	if h := probeHost.Load(); h != nil {
		return h, nil
	}
	mu.Lock()
	defer mu.Unlock()
	return ensureProbeHostLocked()
}

// ProbeCallback delivers per-outbound delay results as each probe finishes.
type ProbeCallback interface {
	OnResult(tag string, delay int)
}

// ProbeSession controls a running StartProbe sweep.
type ProbeSession struct {
	cancelOnce sync.Once
	cancelFn   func()
	done       chan struct{}
}

// Cancel stops an in-flight probe sweep and suppresses further callbacks.
func (s *ProbeSession) Cancel() {
	if s == nil {
		return
	}
	s.cancelOnce.Do(func() {
		if s.cancelFn != nil {
			s.cancelFn()
		}
	})
}

// Await blocks until all active probe workers and cleanup finish.
func (s *ProbeSession) Await() {
	if s != nil && s.done != nil {
		<-s.done
	}
}

type supportProbeHandler struct {
	tag     string
	handler outbound.Handler
}

type probeRawDocument struct {
	Outbounds []json.RawMessage `json:"outbounds"`
}

type probeTagHeader struct {
	Tag string `json:"tag"`
}

type probeRawOutbound struct {
	tag    string
	raw    json.RawMessage
	parsed *conf.OutboundDetourConfig
}

func (p *probeRawOutbound) decode() (*conf.OutboundDetourConfig, error) {
	if p == nil {
		return nil, errors.New("missing outbound config")
	}
	if p.parsed != nil {
		return p.parsed, nil
	}
	var cfg conf.OutboundDetourConfig
	if err := json.Unmarshal(p.raw, &cfg); err != nil {
		return nil, err
	}
	return &cfg, nil
}

// parseProbeOutbounds slices only the top-level "outbounds" array into raw JSON entries using
// standard RFC 8259 JSON so individual target outbounds are decoded lazily inside workers.
// Isolating per-outbound JSON decoding ensures one malformed streamSettings/mux block cannot
// abort an entire 500-server sweep and avoids unmarshaling unprobed tail nodes when a sweep is
// cancelled early. Falls back to Xray's permissive decoder for JSONC/JSON5 inputs with comments.
func parseProbeOutbounds(configJSON string) ([]probeRawOutbound, error) {
	var doc probeRawDocument
	if err := json.Unmarshal([]byte(configJSON), &doc); err == nil {
		out := make([]probeRawOutbound, 0, len(doc.Outbounds))
		for _, elem := range doc.Outbounds {
			var hdr probeTagHeader
			if err := json.Unmarshal(elem, &hdr); err != nil || hdr.Tag == "" {
				continue
			}
			out = append(out, probeRawOutbound{
				tag: hdr.Tag,
				raw: elem,
			})
		}
		return out, nil
	}
	jsonCfg, err := serial.DecodeJSONConfig(strings.NewReader(configJSON))
	if err != nil {
		return nil, err
	}
	out := make([]probeRawOutbound, 0, len(jsonCfg.OutboundConfigs))
	for i := range jsonCfg.OutboundConfigs {
		ob := jsonCfg.OutboundConfigs[i]
		if ob.Tag == "" {
			continue
		}
		out = append(out, probeRawOutbound{
			tag:    ob.Tag,
			parsed: &ob,
		})
	}
	return out, nil
}

// StartProbe measures each requested outbound tag inside configJSON using ephemeral handlers on an
// isolated host instance, streaming results to cb as probes complete without affecting any running
// VPN tunnel.
func StartProbe(
	configJSON string,
	tags string,
	probeURL string,
	timeoutMillis int,
	concurrency int,
	cb ProbeCallback,
) (*ProbeSession, error) {
	host, err := ensureProbeHost()
	if err != nil {
		return nil, err
	}

	rawOutbounds, err := parseProbeOutbounds(configJSON)
	if err != nil {
		return nil, err
	}

	rawFields := strings.Fields(tags)
	wanted := make([]string, 0, len(rawFields))
	wantedSet := make(map[string]bool, len(rawFields))
	for _, tag := range rawFields {
		if tag != "" && !wantedSet[tag] {
			wantedSet[tag] = true
			wanted = append(wanted, tag)
		}
	}

	if len(wanted) == 0 {
		done := make(chan struct{})
		close(done)
		return &ProbeSession{done: done}, nil
	}

	probeURL = strings.TrimSpace(probeURL)
	if probeURL == "" {
		probeURL = defaultProbeURL
	}
	reqTemplate, _ := http.NewRequest(http.MethodGet, probeURL, nil)
	if reqTemplate != nil {
		reqTemplate.Header.Set("User-Agent", "Yumi")
		reqTemplate.Header.Set("Connection", "close")
	}

	timeout := time.Duration(timeoutMillis) * time.Millisecond
	if timeout <= 0 {
		timeout = defaultProbeTimeout
	} else if timeout < minProbeTimeout {
		timeout = minProbeTimeout
	}

	if concurrency <= 0 {
		concurrency = defaultProbeConcurrency
	} else if concurrency > maxProbeConcurrencyLimit {
		concurrency = maxProbeConcurrencyLimit
	}
	if concurrency > len(wanted) {
		concurrency = len(wanted)
	}

	runPrefix := fmt.Sprintf("probe-%d-", probeRunSeq.Add(1))
	targetConfigs := make(map[string]*probeRawOutbound, len(wanted))
	supportConfigs := make([]*probeRawOutbound, 0, 4)

	for i := range rawOutbounds {
		ob := &rawOutbounds[i]
		origTag := ob.tag
		if origTag != "" && wantedSet[origTag] {
			if _, exists := targetConfigs[origTag]; !exists {
				targetConfigs[origTag] = ob
			}
		} else if origTag != "" {
			supportConfigs = append(supportConfigs, ob)
		}
	}

	supportTagMap := make(map[string]string, len(supportConfigs))
	supportHandlers := make([]supportProbeHandler, 0, len(supportConfigs))
	for _, rawEntry := range supportConfigs {
		rawOb, err := rawEntry.decode()
		if err != nil {
			continue
		}
		origTag := rawOb.Tag
		pbOb, err := rawOb.Build()
		if err != nil {
			continue
		}
		if err := prepareProbeOutboundConfig(pbOb, nil); err != nil {
			continue
		}
		prefixedTag := runPrefix + origTag
		pbOb.Tag = prefixedTag
		rawObj, err := core.CreateObject(host, pbOb)
		if err != nil {
			continue
		}
		h, ok := rawObj.(outbound.Handler)
		if !ok {
			continue
		}
		if err := h.Start(); err != nil {
			_ = h.Close()
			continue
		}
		supportTagMap[origTag] = prefixedTag
		compositeObm.addProbe(prefixedTag, h)
		supportHandlers = append(supportHandlers, supportProbeHandler{
			tag:     prefixedTag,
			handler: h,
		})
	}

	probeCtx, probeCancel := context.WithCancel(context.Background())
	done := make(chan struct{})

	jobs := make(chan string, len(wanted))
	for _, tag := range wanted {
		jobs <- tag
	}
	close(jobs)

	// Serialize callback delivery so JNI callers never observe concurrent OnResult invocations
	// and cancelled sweeps suppress late emissions without deadlocking if OnResult calls Cancel().
	var emitMu sync.Mutex
	emit := func(tag string, delay int) {
		if cb == nil || probeCtx.Err() != nil {
			return
		}
		emitMu.Lock()
		if probeCtx.Err() == nil {
			cb.OnResult(tag, delay)
		}
		emitMu.Unlock()
	}

	var wg sync.WaitGroup
	for i := 0; i < concurrency; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for tag := range jobs {
				if probeCtx.Err() != nil {
					return
				}
				rawEntry := targetConfigs[tag]
				if rawEntry == nil {
					emit(tag, -1)
					continue
				}

				// Decode and build each target outbound lazily inside its worker so probing
				// begins immediately on 500+ node configs, malformed streamSettings stay
				// isolated to one tag, and cancelled sweeps skip unprobed tail nodes.
				rawCfg, err := rawEntry.decode()
				if err != nil {
					emit(tag, -1)
					continue
				}
				obCfg, err := rawCfg.Build()
				if err != nil {
					emit(tag, -1)
					continue
				}
				if needsProbeSenderRewrite(rawCfg, supportTagMap) {
					if err := prepareProbeOutboundConfig(obCfg, supportTagMap); err != nil {
						emit(tag, -1)
						continue
					}
				}
				if probeCtx.Err() != nil {
					return
				}

				rawObj, err := core.CreateObject(host, obCfg)
				if err != nil {
					emit(tag, -1)
					continue
				}
				h, ok := rawObj.(outbound.Handler)
				if !ok {
					emit(tag, -1)
					continue
				}
				isWireGuard := strings.EqualFold(rawCfg.Protocol, "wireguard")
				if err := h.Start(); err != nil {
					closeProbeHandler(h, isWireGuard, probeCtx.Err() != nil)
					emit(tag, -1)
					continue
				}
				if probeCtx.Err() != nil {
					closeProbeHandler(h, isWireGuard, true)
					return
				}

				muxEnabled := rawCfg.MuxSettings != nil && rawCfg.MuxSettings.Enabled
				delay := measureHandler(probeCtx, h, tag, reqTemplate, timeout, muxEnabled)
				closeProbeHandler(h, isWireGuard, probeCtx.Err() != nil)

				emit(tag, int(delay))
			}
		}()
	}

	go func() {
		wg.Wait()
		for _, s := range supportHandlers {
			compositeObm.removeProbe(s.tag)
			_ = s.handler.Close()
		}
		closeGrpcConnsForGenCtx(probeCtx)
		probeCancel()
		close(done)
	}()

	return &ProbeSession{
		cancelFn: func() {
			probeCancel()
			// Tear down in-flight gRPC probe ClientConns immediately rather than waiting for
			// workers to unwind; Await() still performs a final sweep after wg.Wait().
			go closeGrpcConnsForGenCtx(probeCtx)
		},
		done: done,
	}, nil
}

func closeProbeHandler(h outbound.Handler, isWireGuard bool, cancelled bool) {
	if h == nil {
		return
	}
	// WireGuard's Handler.Close acquires h.mu, which h.init holds during an un-cancellable
	// localdns lookup. Close asynchronously on cancellation so Await() returns promptly while
	// still closing synchronously during normal sweeps to bound gVisor netstack memory.
	if cancelled && isWireGuard {
		go func() { _ = h.Close() }()
		return
	}
	_ = h.Close()
}

func isTransportName(p *conf.TransportProtocol, name string) bool {
	return p != nil && strings.EqualFold(string(*p), name)
}

func needsProbeSenderRewrite(raw *conf.OutboundDetourConfig, supportTagMap map[string]string) bool {
	if raw == nil {
		return false
	}
	if strings.EqualFold(raw.Protocol, "hysteria") {
		return true
	}
	if len(supportTagMap) > 0 && raw.ProxySettings != nil && raw.ProxySettings.Tag != "" {
		return true
	}
	ss := raw.StreamSetting
	if ss == nil {
		return false
	}
	if ss.GRPCSettings != nil || ss.HysteriaSettings != nil {
		return true
	}
	if isTransportName(ss.Network, "grpc") || isTransportName(ss.Method, "grpc") ||
		isTransportName(ss.Network, "hysteria") || isTransportName(ss.Method, "hysteria") {
		return true
	}
	if len(supportTagMap) > 0 && ss.SocketSettings != nil && ss.SocketSettings.DialerProxy != "" {
		return true
	}
	return false
}

// prepareProbeOutboundConfig rewrites gRPC, Hysteria2, and dialerProxy references in a single
// SenderSettings protobuf round-trip instead of three separate passes.
func prepareProbeOutboundConfig(ob *core.OutboundHandlerConfig, supportTagMap map[string]string) error {
	if ob == nil || ob.SenderSettings == nil {
		return nil
	}
	msg, err := ob.SenderSettings.GetInstance()
	if err != nil {
		return err
	}
	senderCfg, ok := msg.(*proxyman.SenderConfig)
	if !ok || senderCfg == nil || senderCfg.StreamSettings == nil {
		return nil
	}
	changed := false
	switch senderCfg.StreamSettings.ProtocolName {
	case "grpc":
		senderCfg.StreamSettings.ProtocolName = yumiGrpcProtocolName
		changed = true
	case "hysteria":
		senderCfg.StreamSettings.ProtocolName = yumiHysteriaProbeProtocolName
		changed = true
	}
	for _, ts := range senderCfg.StreamSettings.TransportSettings {
		if ts == nil {
			continue
		}
		switch ts.ProtocolName {
		case "grpc":
			ts.ProtocolName = yumiGrpcProtocolName
			changed = true
		case "hysteria":
			ts.ProtocolName = yumiHysteriaProbeProtocolName
			changed = true
		}
	}
	if len(supportTagMap) > 0 && senderCfg.StreamSettings.SocketSettings != nil {
		dp := senderCfg.StreamSettings.SocketSettings.DialerProxy
		if mapped, found := supportTagMap[dp]; found {
			senderCfg.StreamSettings.SocketSettings.DialerProxy = mapped
			changed = true
		}
	}
	if changed {
		ob.SenderSettings = cserial.ToTypedMessage(senderCfg)
	}
	return nil
}

// failFastProbeDialer aborts a probe after the first outbound dial failure instead of letting
// Xray's uncancellable retry.ExponentialBackoff(5, 200) sleep 2.0s (or 1.0s) per dead server.
type failFastProbeDialer struct {
	internet.Dialer
	ps     *probeCallState
	failed atomic.Bool
}

func (d *failFastProbeDialer) Dial(ctx context.Context, dest v2net.Destination) (stat.Connection, error) {
	if d.failed.Load() {
		return nil, context.Canceled
	}
	if err := d.ps.err(); err != nil {
		d.failed.Store(true)
		return nil, err
	}
	conn, err := d.Dialer.Dial(ctx, dest)
	if err != nil {
		if d.failed.CompareAndSwap(false, true) {
			d.ps.failFast()
		}
		return nil, err
	}
	return conn, nil
}

func dispatchProbeHandler(
	ctx context.Context,
	handler outbound.Handler,
	link *transport.Link,
	ps *probeCallState,
	muxEnabled bool,
) {
	if !muxEnabled {
		if getter, ok := handler.(proxy.GetOutbound); ok {
			if dialer, ok := handler.(internet.Dialer); ok {
				if out := getter.GetOutbound(); out != nil {
					ff := &failFastProbeDialer{
						Dialer: dialer,
						ps:     ps,
					}
					err := out.Process(ctx, link, ff)
					var errC error
					if err != nil {
						errC = xerrors.Cause(err)
						if errors.Is(errC, io.EOF) || errors.Is(errC, io.ErrClosedPipe) || errors.Is(errC, context.Canceled) {
							err = nil
						}
					}
					if err != nil {
						common.Interrupt(link.Writer)
					} else if errC != nil && errors.Is(errC, io.ErrClosedPipe) {
						common.Interrupt(link.Writer)
					} else {
						common.Close(link.Writer)
					}
					common.Interrupt(link.Reader)
					return
				}
			}
		}
	}
	handler.Dispatch(ctx, link)
}

func measureHandler(
	probeCtx context.Context,
	handler outbound.Handler,
	tag string,
	reqTemplate *http.Request,
	timeout time.Duration,
	muxEnabled bool,
) int64 {
	if reqTemplate == nil || probeCtx.Err() != nil {
		return -1
	}
	reqCtx, cancel := context.WithTimeout(probeCtx, timeout)
	ps := newProbeCallState(reqCtx, cancel)
	stopClose := context.AfterFunc(reqCtx, ps.closeAll)
	defer func() {
		stopClose()
		ps.closeAll()
	}()

	client := &http.Client{
		Transport: &http.Transport{
			Proxy: func(*http.Request) (*url.URL, error) { return nil, nil },
			DialContext: func(_ context.Context, network, addr string) (net.Conn, error) {
				if err := ps.err(); err != nil {
					return nil, err
				}
				dest, err := v2net.ParseDestination(network + ":" + addr)
				if err != nil {
					return nil, err
				}
				connCtx, connCancel := context.WithCancel(reqCtx)
				content := &session.Content{SkipDNSResolve: true}
				dispatchCtx := session.ContextWithContent(connCtx, content)
				dispatchCtx = withMeasureProbeCtx(dispatchCtx)
				dispatchCtx = withProbeCallState(dispatchCtx, ps)
				dispatchCtx = withGenCtxValue(dispatchCtx, probeCtx)
				dispatchCtx = session.ContextWithOutbounds(dispatchCtx, []*session.Outbound{{
					Target:         dest,
					OriginalTarget: dest,
					Tag:            tag,
				}})

				opts := pipe.OptionsFromContext(dispatchCtx)
				ur, uw := pipe.New(opts...)
				dr, dw := pipe.New(opts...)
				go dispatchProbeHandler(dispatchCtx, handler, &transport.Link{Reader: ur, Writer: dw}, ps, muxEnabled)
				raw := cnc.NewConnection(
					cnc.ConnectionInputMulti(uw),
					cnc.ConnectionOutputMulti(dr),
					cnc.ConnectionOnClose(common.ChainedClosable{uw, dw}),
				)
				dc := newDeadlineConn(raw, connCancel, timeout, timeout)
				if !ps.trackCloser(dc) {
					_ = dc.Close()
					if err := ps.err(); err != nil {
						return nil, err
					}
					return nil, context.Canceled
				}
				return dc, nil
			},
			TLSHandshakeTimeout:   timeout,
			ResponseHeaderTimeout: timeout,
			DisableKeepAlives:     true,
			DisableCompression:    true,
			MaxIdleConns:          -1,
			ReadBufferSize:        2048,
			WriteBufferSize:       1024,
		},
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
		Timeout:       timeout,
	}
	defer client.CloseIdleConnections()

	req := reqTemplate.Clone(reqCtx)

	started := time.Now()
	resp, err := client.Do(req)
	if err != nil {
		return -1
	}
	elapsed := time.Since(started).Milliseconds()
	if resp.Body != nil {
		if resp.StatusCode != http.StatusNoContent && resp.ContentLength != 0 {
			_, _ = io.CopyN(io.Discard, resp.Body, 8192)
		}
		_ = resp.Body.Close()
	}
	if elapsed <= 0 {
		elapsed = 1
	}
	return elapsed
}
