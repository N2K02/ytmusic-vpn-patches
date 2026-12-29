package netstack

import (
	"context"
	"errors"
	"net/netip"
	"os"
	"sync"
	"testing"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/header"
)

var (
	inside  = netip.MustParseAddr("10.9.0.2")
	outside = netip.MustParseAddr("10.9.0.1")
)

// segment is TCP data for a connection that does not exist (any more), which is answered with a reset.
func segment() []byte {
	packet := make([]byte, header.IPv4MinimumSize+header.TCPMinimumSize)
	from, to := tcpip.AddrFrom4(outside.As4()), tcpip.AddrFrom4(inside.As4())
	ip := header.IPv4(packet)
	ip.Encode(&header.IPv4Fields{TotalLength: uint16(len(packet)), TTL: 64,
		Protocol: uint8(header.TCPProtocolNumber), SrcAddr: from, DstAddr: to})
	ip.SetChecksum(^ip.CalculateChecksum())
	tcp := header.TCP(packet[header.IPv4MinimumSize:])
	tcp.Encode(&header.TCPFields{SrcPort: 443, DstPort: 40000, SeqNum: 1, AckNum: 1,
		DataOffset: header.TCPMinimumSize, Flags: header.TCPFlagAck, WindowSize: 1000})
	tcp.SetChecksum(^tcp.CalculateChecksum(
		header.PseudoHeaderChecksum(header.TCPProtocolNumber, from, to, header.TCPMinimumSize)))
	return packet
}

// The reason why this package exists: in the original, this ends the process with
// "panic: send on closed channel".
func TestClosingWhilePacketsArrive(t *testing.T) {
	packet := segment()
	for range 200 {
		device, _, err := CreateNetTUN([]netip.Addr{inside}, nil, 1280)
		if err != nil {
			t.Fatal(err)
		}
		var wait sync.WaitGroup
		wait.Go(func() {
			buffers, sizes := [][]byte{make([]byte, 1500)}, make([]int, 1)
			for {
				if _, err := device.Read(buffers, sizes, 0); err != nil {
					if !errors.Is(err, os.ErrClosed) {
						t.Error(err)
					}
					return
				}
			}
		})
		answered := make(chan struct{})
		for i := range 4 {
			wait.Go(func() {
				for n := range 60 {
					if _, err := device.Write([][]byte{packet}, 0); err != nil {
						t.Error(err)
					}
					if i == 0 && n == 20 {
						close(answered)
					}
				}
			})
		}
		<-answered
		if err := device.Close(); err != nil {
			t.Error(err)
		}
		wait.Wait()
	}
}

func TestReadReturnsAllWaitingPackets(t *testing.T) {
	device, _, err := CreateNetTUN([]netip.Addr{inside}, nil, 1280)
	if err != nil {
		t.Fatal(err)
	}
	defer device.Close()
	for range 5 {
		if _, err := device.Write([][]byte{segment()}, 0); err != nil {
			t.Fatal(err)
		}
	}
	const offset = 16
	buffers, sizes := make([][]byte, 3), make([]int, 3)
	for i := range buffers {
		buffers[i] = make([]byte, 1500)
	}
	for _, want := range []int{3, 2} {
		count, err := device.Read(buffers, sizes, offset)
		if err != nil || count != want {
			t.Fatalf("got %d, %v, want %d", count, err, want)
		}
		for i := range count {
			answer := header.IPv4(buffers[i][offset : offset+sizes[i]])
			if !answer.IsValid(sizes[i]) || answer.DestinationAddress().As4() != outside.As4() {
				t.Fatalf("packet %d is wrong", i)
			}
		}
	}
}

func TestEverythingEndsAfterClose(t *testing.T) {
	device, network, err := CreateNetTUN([]netip.Addr{inside}, []netip.Addr{outside}, 1280)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	dialed := make(chan error, 1)
	go func() {
		c, err := network.DialContextTCPAddrPort(ctx, netip.AddrPortFrom(outside, 443))
		if c != nil {
			t.Error("a failed connection has to be nil")
		}
		dialed <- err
	}()
	time.Sleep(50 * time.Millisecond)
	for range 2 { // Twice, as closing again must be harmless.
		if err := device.Close(); err != nil {
			t.Fatal(err)
		}
	}
	select {
	case err := <-dialed:
		if err == nil || ctx.Err() != nil {
			t.Fatalf("err %v, context %v", err, ctx.Err())
		}
	case <-time.After(10 * time.Second):
		t.Fatal("still connecting")
	}
	if _, err := network.DialUDPAddrPort(netip.AddrPortFrom(outside, 53)); err == nil {
		t.Error("connected after the end")
	}
	if _, err := network.LookupContextHost(ctx, "example.com"); err == nil {
		t.Error("found a name after the end")
	}
	if _, err := device.Write([][]byte{segment()}, 0); err != nil {
		t.Error(err)
	}
	if _, err := device.Read([][]byte{make([]byte, 1500)}, make([]int, 1), 0); !errors.Is(err, os.ErrClosed) {
		t.Error(err)
	}
	for range device.Events() {
	}
}

func TestRejectsWhatIsNoPacket(t *testing.T) {
	device, _, err := CreateNetTUN([]netip.Addr{inside, netip.MustParseAddr("fd00::2")}, nil, 1280)
	if err != nil {
		t.Fatal(err)
	}
	defer device.Close()
	if _, err := device.Write([][]byte{{0xff, 1, 2}}, 0); err == nil {
		t.Error("accepted")
	}
	if n, err := device.Write([][]byte{{}}, 0); err != nil || n != 1 {
		t.Errorf("%d %v", n, err)
	}
}
