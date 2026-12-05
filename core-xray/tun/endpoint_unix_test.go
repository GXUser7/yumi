//go:build android || linux

package tun

import (
	"os"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

type noopNetworkDispatcher struct {
	delivered atomic.Int32
}

func (d *noopNetworkDispatcher) DeliverNetworkPacket(tcpip.NetworkProtocolNumber, *stack.PacketBuffer) {
	d.delivered.Add(1)
}

func (d *noopNetworkDispatcher) DeliverLinkPacket(tcpip.NetworkProtocolNumber, *stack.PacketBuffer) {}

func countOpenFDs(t *testing.T) int {
	t.Helper()
	entries, err := os.ReadDir("/proc/self/fd")
	if err != nil {
		t.Skipf("/proc/self/fd unavailable: %v", err)
	}
	return len(entries)
}

func TestTunFDEndpoint_NoStopFDLeakAndCallerFDPreserved(t *testing.T) {
	pair, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_DGRAM, 0)
	if err != nil {
		t.Fatalf("unix.Socketpair failed: %v", err)
	}
	defer unix.Close(pair[0])
	defer unix.Close(pair[1])

	baseFDs := countOpenFDs(t)
	for i := 0; i < 20; i++ {
		ep, err := newEndpointFromFD(pair[0], 1500, nil)
		if err != nil {
			t.Fatalf("cycle %d newEndpointFromFD failed: %v", i, err)
		}
		disp := &noopNetworkDispatcher{}
		ep.Attach(disp)
		ep.Attach(nil)
		ep.Close()
		// Repeated Close must remain idempotent.
		ep.Close()
	}

	if afterFDs := countOpenFDs(t); afterFDs > baseFDs+1 {
		t.Fatalf("eventfd stopFD leaked across 20 cycles: before=%d after=%d", baseFDs, afterFDs)
	}

	// Caller-owned fd must remain open and usable after endpoint.Close().
	if _, err := unix.FcntlInt(uintptr(pair[0]), unix.F_GETFL, 0); err != nil {
		t.Fatalf("caller-owned tunFD was unexpectedly closed: %v", err)
	}
}

func TestTunFDEndpoint_DeliversIPv4AndInvokesClosedFuncOnPeerClose(t *testing.T) {
	pair, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_SEQPACKET, 0)
	if err != nil {
		t.Fatalf("unix.Socketpair failed: %v", err)
	}
	defer unix.Close(pair[0])

	closedCh := make(chan error, 1)
	ep, err := newEndpointFromFD(pair[0], 1500, func(err error) {
		closedCh <- err
	})
	if err != nil {
		_ = unix.Close(pair[1])
		t.Fatalf("newEndpointFromFD failed: %v", err)
	}
	defer ep.Close()

	disp := &noopNetworkDispatcher{}
	ep.Attach(disp)

	pkt := make([]byte, header.IPv4MinimumSize)
	pkt[0] = 0x45 // IPv4, IHL=5
	if _, err := unix.Write(pair[1], pkt); err != nil {
		_ = unix.Close(pair[1])
		t.Fatalf("write packet failed: %v", err)
	}

	deadline := time.Now().Add(time.Second)
	for disp.delivered.Load() == 0 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if disp.delivered.Load() != 1 {
		_ = unix.Close(pair[1])
		t.Fatalf("expected 1 delivered IPv4 packet, got %d", disp.delivered.Load())
	}

	_ = unix.Close(pair[1])
	select {
	case cerr := <-closedCh:
		if cerr == nil {
			t.Fatal("expected non-nil error in closedFunc when peer closes")
		}
	case <-time.After(time.Second):
		t.Fatal("expected closedFunc to fire on unexpected peer closure")
	}
}
