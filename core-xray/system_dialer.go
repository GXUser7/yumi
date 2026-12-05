package yumi

import (
	"context"
	"errors"
	"io"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	v2net "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/transport/internet"
)

const (
	// yumiTCPConnectTimeout caps raw TCP connect dials at 8s instead of upstream Xray's 16s so dead
	// nodes and fragment retry loops fail promptly on Android.
	yumiTCPConnectTimeout = 8 * time.Second
	maxTrackedInstances   = 32
)

// yumiGenCtxKey preserves the owning core generation context across context.WithoutCancel inside
// Xray's dialerProxy redirect().
type yumiGenCtxKey struct{}

// yumiProbeCallKey carries a per-probe lifecycle state across context.WithoutCancel boundaries
// (dialerProxy/fragment redirect, splithttp/XHTTP requests, and gRPC connector dials) so every OS
// socket opened for an ephemeral probe honors that probe's timeout, fail-fast abort, and Cancel().
type yumiProbeCallKey struct{}

type probeCallState struct {
	ctx    context.Context
	cancel context.CancelFunc

	closed  atomic.Bool
	mu      sync.Mutex
	closers []io.Closer
}

func newProbeCallState(ctx context.Context, cancel context.CancelFunc) *probeCallState {
	return &probeCallState{
		ctx:    ctx,
		cancel: cancel,
	}
}

func withProbeCallState(ctx context.Context, ps *probeCallState) context.Context {
	if ps == nil {
		return ctx
	}
	return context.WithValue(ctx, yumiProbeCallKey{}, ps)
}

func probeCallFromContext(ctx context.Context) *probeCallState {
	if ctx == nil {
		return nil
	}
	ps, _ := ctx.Value(yumiProbeCallKey{}).(*probeCallState)
	return ps
}

func (s *probeCallState) err() error {
	if err := s.ctx.Err(); err != nil {
		return err
	}
	if s.closed.Load() {
		return context.Canceled
	}
	return nil
}

func (s *probeCallState) trackCloser(c io.Closer) bool {
	if c == nil {
		return true
	}
	if s.closed.Load() {
		return false
	}
	s.mu.Lock()
	if s.closed.Load() {
		s.mu.Unlock()
		return false
	}
	s.closers = append(s.closers, c)
	s.mu.Unlock()
	return true
}

func (s *probeCallState) failFast() {
	s.closeAll()
}

func (s *probeCallState) closeAll() {
	s.mu.Lock()
	s.closed.Store(true)
	closers := s.closers
	s.closers = nil
	s.mu.Unlock()

	if s.cancel != nil {
		s.cancel()
	}
	for _, c := range closers {
		_ = c.Close()
	}
}

var (
	systemDialerOnce sync.Once

	coreLifecycleMu    sync.RWMutex
	activeCoreCtx      context.Context
	activeCoreCancel   context.CancelFunc
	activeCoreInstance *core.Instance
	activePinnedTag    string
	yumiInstances      = make(map[*core.Instance]context.Context)
	yumiInstanceOrder  []*core.Instance
)

func installSystemDialer() {
	internet.UseAlternativeSystemDialer(&yumiSystemDialer{})
}

func beginCoreLifecycle() (context.Context, context.CancelFunc) {
	ctx, cancel := context.WithCancel(context.Background())
	coreLifecycleMu.Lock()
	if activeCoreCancel != nil {
		activeCoreCancel()
	}
	activeCoreCtx = ctx
	activeCoreCancel = cancel
	activeCoreInstance = nil
	activePinnedTag = ""
	coreLifecycleMu.Unlock()
	return ctx, cancel
}

func bindCoreInstance(inst *core.Instance, genCtx context.Context, pinnedTag string) {
	if inst == nil || genCtx == nil {
		return
	}
	coreLifecycleMu.Lock()
	activeCoreInstance = inst
	activePinnedTag = pinnedTag
	yumiInstances[inst] = genCtx
	yumiInstanceOrder = append(yumiInstanceOrder, inst)
	if len(yumiInstanceOrder) > maxTrackedInstances {
		drop := len(yumiInstanceOrder) - maxTrackedInstances
		for i := 0; i < drop; i++ {
			delete(yumiInstances, yumiInstanceOrder[i])
			yumiInstanceOrder[i] = nil
		}
		yumiInstanceOrder = append([]*core.Instance(nil), yumiInstanceOrder[drop:]...)
	}
	coreLifecycleMu.Unlock()
}

// unbindCoreInstance removes a stopped or failed *core.Instance from yumiInstances and
// yumiInstanceOrder immediately so closed router/geo/DNS tables are eligible for GC instead
// of remaining pinned across Doze wake/handover restarts.
func unbindCoreInstance(inst *core.Instance) {
	if inst == nil {
		return
	}
	coreLifecycleMu.Lock()
	delete(yumiInstances, inst)
	if activeCoreInstance == inst {
		activeCoreInstance = nil
	}
	for i, existing := range yumiInstanceOrder {
		if existing == inst {
			copy(yumiInstanceOrder[i:], yumiInstanceOrder[i+1:])
			yumiInstanceOrder[len(yumiInstanceOrder)-1] = nil
			yumiInstanceOrder = yumiInstanceOrder[:len(yumiInstanceOrder)-1]
			break
		}
	}
	coreLifecycleMu.Unlock()
}

func trackedCoreInstanceCount() int {
	coreLifecycleMu.RLock()
	n := len(yumiInstances)
	coreLifecycleMu.RUnlock()
	return n
}

func setCorePinnedTag(tag string) {
	coreLifecycleMu.Lock()
	activePinnedTag = tag
	coreLifecycleMu.Unlock()
}

func currentPinnedTag() string {
	coreLifecycleMu.RLock()
	tag := activePinnedTag
	coreLifecycleMu.RUnlock()
	return tag
}

func cancelCoreLifecycle() context.Context {
	coreLifecycleMu.Lock()
	ctx := activeCoreCtx
	cancel := activeCoreCancel
	activeCoreCtx = nil
	activeCoreCancel = nil
	activeCoreInstance = nil
	activePinnedTag = ""
	coreLifecycleMu.Unlock()
	if cancel != nil {
		cancel()
	}
	return ctx
}

func isActiveCoreCtx(ctx context.Context) bool {
	if ctx == nil {
		return false
	}
	coreLifecycleMu.RLock()
	active := activeCoreCtx == ctx
	coreLifecycleMu.RUnlock()
	return active
}

func withGenCtxValue(ctx context.Context, genCtx context.Context) context.Context {
	if genCtx == nil {
		return ctx
	}
	return context.WithValue(ctx, yumiGenCtxKey{}, genCtx)
}

func genCtxForDial(ctx context.Context) context.Context {
	if gc, ok := ctx.Value(yumiGenCtxKey{}).(context.Context); ok && gc != nil {
		return gc
	}
	if inst := core.FromContext(ctx); inst != nil {
		coreLifecycleMu.RLock()
		gc := yumiInstances[inst]
		coreLifecycleMu.RUnlock()
		// Instances not started via yumi (e.g. standalone core.New tests) return nil so their
		// lifecycle is untouched.
		return gc
	}
	coreLifecycleMu.RLock()
	gc := activeCoreCtx
	coreLifecycleMu.RUnlock()
	return gc
}

type yumiSystemDialer struct{}

func (*yumiSystemDialer) DestIpAddress() v2net.IP {
	return nil
}

func resolveLocalAddr(network v2net.Network, src v2net.Address) net.Addr {
	if src == nil || !src.Family().IsIP() {
		return nil
	}
	ip := src.IP()
	if len(ip) == 0 || ip.IsUnspecified() {
		return nil
	}
	if network == v2net.Network_TCP {
		return &net.TCPAddr{IP: ip, Port: 0}
	}
	return &net.UDPAddr{IP: ip, Port: 0}
}

func protectControl(network, address string, c syscall.RawConn) error {
	protectorMu.RLock()
	p := protector
	protectorMu.RUnlock()
	isTCP := strings.HasPrefix(network, "tcp")
	if p != nil || isTCP {
		refused := false
		// The fd is only valid inside Control; calling Protect later would target a recycled fd.
		if err := c.Control(func(fd uintptr) {
			if p != nil {
				refused = !p.Protect(int(fd))
			}
			if !refused && isTCP {
				setTcpSynRetries(fd)
			}
		}); err != nil {
			return err
		}
		if refused {
			return errors.New("VpnService.protect refused the socket")
		}
	}

	internet.ControllersLock.Lock()
	var controllers []func(network, address string, c syscall.RawConn) error
	if len(internet.Controllers) > 0 {
		controllers = append([]func(network, address string, c syscall.RawConn) error(nil), internet.Controllers...)
	}
	internet.ControllersLock.Unlock()
	for _, ctl := range controllers {
		if err := ctl(network, address, c); err != nil {
			return err
		}
	}
	return nil
}

func resolveUDPAddrContext(ctx context.Context, dest v2net.Destination) (*net.UDPAddr, error) {
	if dest.Address.Family().IsIP() {
		return &net.UDPAddr{
			IP:   dest.Address.IP(),
			Port: int(dest.Port),
		}, nil
	}
	ips, err := net.DefaultResolver.LookupIPAddr(ctx, dest.Address.Domain())
	if err != nil {
		return nil, err
	}
	if len(ips) == 0 {
		return nil, errors.New("no IP addresses resolved for " + dest.Address.Domain())
	}
	chosen := ips[0]
	for _, ipAddr := range ips {
		if v4 := ipAddr.IP.To4(); v4 != nil {
			chosen = net.IPAddr{IP: v4, Zone: ipAddr.Zone}
			break
		}
	}
	return &net.UDPAddr{
		IP:   chosen.IP,
		Port: int(dest.Port),
		Zone: chosen.Zone,
	}, nil
}

func (*yumiSystemDialer) Dial(
	ctx context.Context,
	src v2net.Address,
	dest v2net.Destination,
	sockopt *internet.SocketConfig,
) (net.Conn, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	dialCtx := ctx
	ps := probeCallFromContext(ctx)
	if ps != nil {
		if err := ps.err(); err != nil {
			return nil, err
		}
		// ps.ctx is a child of probeCtx with this probe's deadline and fail-fast cancellation,
		// surviving context.WithoutCancel in dialerProxy (fragment) and splithttp (XHTTP).
		var cancel context.CancelFunc
		dialCtx, cancel = context.WithCancel(ctx)
		defer cancel()
		stop := context.AfterFunc(ps.ctx, cancel)
		defer stop()
	} else if genCtx := genCtxForDial(ctx); genCtx != nil {
		if err := genCtx.Err(); err != nil {
			return nil, err
		}
		var cancel context.CancelFunc
		dialCtx, cancel = context.WithCancel(ctx)
		defer cancel()
		stop := context.AfterFunc(genCtx, cancel)
		defer stop()
	}

	if dest.Network == v2net.Network_UDP {
		destAddr, err := resolveUDPAddrContext(dialCtx, dest)
		if err != nil {
			return nil, err
		}
		srcAddr := resolveLocalAddr(v2net.Network_UDP, src)
		if srcAddr == nil {
			if destAddr.IP != nil && destAddr.IP.To4() == nil {
				srcAddr = &net.UDPAddr{IP: net.IPv6zero, Port: 0}
			} else {
				srcAddr = &net.UDPAddr{IP: net.IPv4zero, Port: 0}
			}
		}
		lc := net.ListenConfig{Control: protectControl}
		packetConn, err := lc.ListenPacket(dialCtx, srcAddr.Network(), srcAddr.String())
		if err != nil {
			return nil, err
		}
		if ps != nil && !ps.trackCloser(packetConn) {
			_ = packetConn.Close()
			if err := ps.err(); err != nil {
				return nil, err
			}
			return nil, context.Canceled
		}
		return &internet.PacketConnWrapper{
			PacketConn: packetConn,
			Dest:       destAddr,
		}, nil
	}

	keepAliveConfig := net.KeepAliveConfig{
		Enable:   true,
		Idle:     45 * time.Second,
		Interval: 45 * time.Second,
		Count:    -1,
	}
	keepAlive := time.Duration(0)
	if ps != nil {
		// Ephemeral single-request probe sockets never live long enough for TCP keepalives;
		// skipping them avoids three redundant setsockopt syscalls per probed server.
		keepAlive = -1
		keepAliveConfig.Enable = false
	} else if sockopt != nil {
		if sockopt.TcpKeepAliveIdle*sockopt.TcpKeepAliveInterval < 0 {
			return nil, errors.New("invalid TcpKeepAliveIdle or TcpKeepAliveInterval value")
		}
		if sockopt.TcpKeepAliveIdle < 0 || sockopt.TcpKeepAliveInterval < 0 {
			keepAlive = -1
			keepAliveConfig.Enable = false
		}
		if sockopt.TcpKeepAliveIdle > 0 {
			keepAliveConfig.Idle = time.Duration(sockopt.TcpKeepAliveIdle) * time.Second
		}
		if sockopt.TcpKeepAliveInterval > 0 {
			keepAliveConfig.Interval = time.Duration(sockopt.TcpKeepAliveInterval) * time.Second
		}
	}

	dialer := &net.Dialer{
		Timeout:         yumiTCPConnectTimeout,
		LocalAddr:       resolveLocalAddr(dest.Network, src),
		KeepAlive:       keepAlive,
		KeepAliveConfig: keepAliveConfig,
		Control:         protectControl,
	}
	if sockopt != nil && sockopt.TcpMptcp {
		dialer.SetMultipathTCP(true)
	}
	conn, err := dialer.DialContext(dialCtx, dest.Network.SystemString(), dest.NetAddr())
	if err != nil {
		// Fail-fast on non-raced probe TCP dial errors (e.g. ECONNREFUSED/timeout inside a
		// dialerProxy/fragment freedom handler) so Xray's uncancellable retry.ExponentialBackoff
		// does not stall the worker for 1-2s per unreachable server.
		if ps != nil && (sockopt == nil || sockopt.HappyEyeballs == nil || sockopt.HappyEyeballs.TryDelayMs == 0) {
			ps.failFast()
		}
		return nil, err
	}
	if ps != nil && !ps.trackCloser(conn) {
		_ = conn.Close()
		if err := ps.err(); err != nil {
			return nil, err
		}
		return nil, context.Canceled
	}
	return conn, nil
}
