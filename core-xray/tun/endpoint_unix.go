//go:build android || linux

package tun

import (
	"context"
	"errors"
	"io"
	"sync"

	xerrors "github.com/xtls/xray-core/common/errors"
	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

var errEndpointStopped = errors.New("tun endpoint stopped")

// NewEndpointFromFD wraps an OS-owned TUN file descriptor into a gVisor LinkEndpoint.
// Caller retains ownership of tunFD; this endpoint never closes tunFD on error or Close().
//
// Unlike gVisor's stock fdbased.New:
//  1. Its internal stop eventfd is explicitly closed on Close() (preventing 1 leaked FD per restart).
//  2. Both read and poll loops retry unix.EINTR cleanly and report unexpected reader termination
//     through closedFunc instead of silently exiting.
//  3. Attach(nil) waits synchronously (wg.Wait) for packet delivery to finish before returning,
//     avoiding races between unwaited processor goroutines and stack teardown.
func NewEndpointFromFD(tunFD int, mtu uint32) (stack.LinkEndpoint, error) {
	return newEndpointFromFD(tunFD, mtu, func(err error) {
		if err != nil {
			xerrors.LogWarning(context.Background(), "[tun] fd reader terminated: ", err)
		}
	})
}

func newEndpointFromFD(tunFD int, mtu uint32, closedFunc func(error)) (*tunFDEndpoint, error) {
	if tunFD <= 0 {
		return nil, errors.New("invalid tun file descriptor")
	}
	if mtu == 0 {
		mtu = 1500
	}
	if err := unix.SetNonblock(tunFD, true); err != nil {
		return nil, err
	}
	stopFD, err := unix.Eventfd(0, unix.EFD_NONBLOCK|unix.EFD_CLOEXEC)
	if err != nil {
		return nil, err
	}
	return &tunFDEndpoint{
		fd:         tunFD,
		stopFD:     stopFD,
		mtu:        mtu,
		closedFunc: closedFunc,
	}, nil
}

type tunFDEndpoint struct {
	fd         int
	stopFD     int
	closedFunc func(error)

	mu         sync.RWMutex
	mtu        uint32
	addr       tcpip.LinkAddress
	dispatcher stack.NetworkDispatcher
	stopped    bool
	onClose    func()

	stopOnce  sync.Once
	closeOnce sync.Once
	wg        sync.WaitGroup
}

var _ stack.LinkEndpoint = (*tunFDEndpoint)(nil)

func (e *tunFDEndpoint) signalStop() {
	e.stopOnce.Do(func() {
		if e.stopFD < 0 {
			return
		}
		var one [8]byte
		one[0] = 1
		for {
			_, err := unix.Write(e.stopFD, one[:])
			if err == unix.EINTR {
				continue
			}
			return
		}
	})
}

func (e *tunFDEndpoint) Attach(dispatcher stack.NetworkDispatcher) {
	e.mu.Lock()
	if dispatcher == nil {
		if e.dispatcher == nil {
			e.stopped = true
			e.mu.Unlock()
			e.signalStop()
			e.Wait()
			return
		}
		e.dispatcher = nil
		e.stopped = true
		e.mu.Unlock()
		e.signalStop()
		e.Wait()
		return
	}
	if e.dispatcher == nil && !e.stopped {
		e.dispatcher = dispatcher
		e.wg.Add(1)
		go e.dispatchLoop()
	}
	e.mu.Unlock()
}

func (e *tunFDEndpoint) IsAttached() bool {
	e.mu.RLock()
	attached := e.dispatcher != nil
	e.mu.RUnlock()
	return attached
}

func (e *tunFDEndpoint) Wait() {
	e.wg.Wait()
}

func (e *tunFDEndpoint) Close() {
	e.Attach(nil)

	e.mu.Lock()
	onClose := e.onClose
	e.onClose = nil
	e.mu.Unlock()
	if onClose != nil {
		onClose()
	}

	e.closeOnce.Do(func() {
		if e.stopFD >= 0 {
			_ = unix.Close(e.stopFD)
			e.stopFD = -1
		}
	})
}

func (e *tunFDEndpoint) SetOnCloseAction(fn func()) {
	e.mu.Lock()
	e.onClose = fn
	e.mu.Unlock()
}

func (e *tunFDEndpoint) MTU() uint32 {
	e.mu.RLock()
	mtu := e.mtu
	e.mu.RUnlock()
	return mtu
}

func (e *tunFDEndpoint) SetMTU(mtu uint32) {
	e.mu.Lock()
	e.mtu = mtu
	e.mu.Unlock()
}

func (e *tunFDEndpoint) MaxHeaderLength() uint16 { return 0 }

func (e *tunFDEndpoint) LinkAddress() tcpip.LinkAddress {
	e.mu.RLock()
	addr := e.addr
	e.mu.RUnlock()
	return addr
}

func (e *tunFDEndpoint) SetLinkAddress(addr tcpip.LinkAddress) {
	e.mu.Lock()
	e.addr = addr
	e.mu.Unlock()
}

func (e *tunFDEndpoint) Capabilities() stack.LinkEndpointCapabilities {
	return stack.CapabilityRXChecksumOffload
}

func (e *tunFDEndpoint) ARPHardwareType() header.ARPHardwareType {
	return header.ARPHardwareNone
}

func (e *tunFDEndpoint) AddHeader(*stack.PacketBuffer) {}

func (e *tunFDEndpoint) ParseHeader(*stack.PacketBuffer) bool { return true }

func (e *tunFDEndpoint) WritePackets(pkts stack.PacketBufferList) (int, tcpip.Error) {
	sent := 0
	for _, pkt := range pkts.AsSlice() {
		if err := e.writePacket(pkt); err != nil {
			return sent, err
		}
		sent++
	}
	return sent, nil
}

func (e *tunFDEndpoint) writePacket(pkt *stack.PacketBuffer) tcpip.Error {
	views := pkt.AsSlices()
	var payload []byte
	var owned *buffer.View
	switch len(views) {
	case 0:
		return nil
	case 1:
		payload = views[0]
	default:
		owned = pkt.ToView()
		defer owned.Release()
		payload = owned.AsSlice()
	}
	if len(payload) == 0 {
		return nil
	}
	for {
		_, err := unix.Write(e.fd, payload)
		if err == nil {
			return nil
		}
		if err == unix.EINTR {
			continue
		}
		if err == unix.EAGAIN || err == unix.EWOULDBLOCK {
			// Match fdbased non-blocking semantics: drop rather than stalling qDisc.
			return nil
		}
		if errno, ok := err.(unix.Errno); ok {
			return tcpip.TranslateErrno(errno)
		}
		return &tcpip.ErrInvalidEndpointState{}
	}
}

func (e *tunFDEndpoint) dispatchLoop() {
	defer e.wg.Done()

	bufSize := int(e.MTU()) + 64
	if bufSize < 65536 {
		bufSize = 65536
	}
	buf := make([]byte, bufSize)

	for {
		n, err := e.readPacket(buf)
		if err != nil {
			if !errors.Is(err, errEndpointStopped) && e.closedFunc != nil {
				e.closedFunc(err)
			}
			return
		}
		if n < 1 {
			continue
		}

		var proto tcpip.NetworkProtocolNumber
		switch buf[0] >> 4 {
		case header.IPv4Version:
			proto = header.IPv4ProtocolNumber
		case header.IPv6Version:
			proto = header.IPv6ProtocolNumber
		default:
			continue
		}

		e.mu.RLock()
		d := e.dispatcher
		e.mu.RUnlock()
		if d == nil {
			return
		}

		pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{
			Payload: buffer.MakeWithData(buf[:n]),
		})
		pkt.RXChecksumValidated = true
		d.DeliverNetworkPacket(proto, pkt)
		pkt.DecRef()
	}
}

func (e *tunFDEndpoint) readPacket(buf []byte) (int, error) {
	pollFds := []unix.PollFd{
		{Fd: int32(e.stopFD), Events: unix.POLLIN},
		{Fd: int32(e.fd), Events: unix.POLLIN},
	}

	for {
		e.mu.RLock()
		stopped := e.stopped
		e.mu.RUnlock()
		if stopped {
			return 0, errEndpointStopped
		}

		n, err := unix.Read(e.fd, buf)
		if err == nil {
			if n == 0 {
				return 0, io.EOF
			}
			return n, nil
		}
		if err == unix.EINTR {
			continue
		}
		if err != unix.EAGAIN && err != unix.EWOULDBLOCK {
			return 0, err
		}

		pollFds[0].Revents = 0
		pollFds[1].Revents = 0
		_, pollErr := unix.Poll(pollFds, -1)
		if pollErr == unix.EINTR {
			continue
		}
		if pollErr != nil {
			return 0, pollErr
		}
		if pollFds[0].Revents&(unix.POLLIN|unix.POLLERR|unix.POLLHUP|unix.POLLNVAL) != 0 {
			return 0, errEndpointStopped
		}
		if pollFds[1].Revents&(unix.POLLERR|unix.POLLHUP|unix.POLLNVAL) != 0 &&
			pollFds[1].Revents&unix.POLLIN == 0 {
			return 0, unix.ECONNRESET
		}
	}
}
