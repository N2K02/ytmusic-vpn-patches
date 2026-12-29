/* SPDX-License-Identifier: MIT
 *
 * Copyright (C) 2017-2025 WireGuard LLC. All Rights Reserved.
 */

// Package netstack connects WireGuard to a TCP/IP stack inside the app.
//
// It is based on golang.zx2c4.com/wireguard/tun/netstack. That one hands packets over through a channel
// that Close closes, so a packet that is written in the same moment panics with "send on closed channel".
// Nobody can recover from that, so it takes the whole app down. Here WireGuard reads the queue of the
// stack directly, which cannot fail like that, and also saves waking up two goroutines for every packet.
package netstack

import (
	"context"
	"fmt"
	"net"
	"net/netip"
	"os"
	"sync"
	"syscall"
	"time"

	"golang.zx2c4.com/wireguard/tun"

	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/log"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/icmp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
)

const (
	nic         = 1
	queueLength = 1024 // Packets. TCP repeats what does not fit, as on a real network.
)

// The stack would write addresses of connections to the standard error output.
type silent struct{}

func (silent) Emit(int, log.Level, time.Time, string, ...any) {}

func init() { log.SetTarget(silent{}) }

// device is what WireGuard sees as the TUN device.
type device struct {
	link   *channel.Endpoint
	stack  *stack.Stack
	events chan tun.Event
	mtu    int
	closed context.Context
	stop   context.CancelFunc
	once   sync.Once
}

// Net is the network inside the tunnel.
type Net struct {
	stack        *stack.Stack
	dnsServers   []netip.Addr
	hasV4, hasV6 bool
}

// CreateNetTUN returns the two ends of a new network: one for WireGuard and one for the app.
func CreateNetTUN(localAddresses, dnsServers []netip.Addr, mtu int) (tun.Device, *Net, error) {
	s := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol, icmp.NewProtocol6, icmp.NewProtocol4},
		HandleLocal:        true,
	})
	d := &device{
		link:   channel.New(queueLength, uint32(mtu), ""),
		stack:  s,
		events: make(chan tun.Event, 1),
		mtu:    mtu,
	}
	d.closed, d.stop = context.WithCancel(context.Background())
	n := &Net{stack: s, dnsServers: dnsServers}
	if err := n.configure(d.link, localAddresses); err != nil {
		_ = d.Close()
		return nil, nil, err
	}
	d.events <- tun.EventUp
	return d, n, nil
}

func (n *Net) configure(link stack.LinkEndpoint, addresses []netip.Addr) error {
	sack := tcpip.TCPSACKEnabled(true) // Off by default.
	if err := n.stack.SetTransportProtocolOption(tcp.ProtocolNumber, &sack); err != nil {
		return fmt.Errorf("could not enable TCP SACK: %v", err)
	}
	if err := n.stack.CreateNIC(nic, link); err != nil {
		return fmt.Errorf("CreateNIC: %v", err)
	}
	for _, address := range addresses {
		address = address.Unmap()
		err := n.stack.AddProtocolAddress(nic, tcpip.ProtocolAddress{
			Protocol:          protocol(address),
			AddressWithPrefix: tcpip.AddrFromSlice(address.AsSlice()).WithPrefix(),
		}, stack.AddressProperties{})
		if err != nil {
			return fmt.Errorf("AddProtocolAddress: %v", err)
		}
		if address.Is4() {
			n.hasV4 = true
		} else {
			n.hasV6 = true
		}
	}
	if n.hasV4 {
		n.stack.AddRoute(tcpip.Route{Destination: header.IPv4EmptySubnet, NIC: nic})
	}
	if n.hasV6 {
		n.stack.AddRoute(tcpip.Route{Destination: header.IPv6EmptySubnet, NIC: nic})
	}
	return nil
}

func (d *device) Name() (string, error)    { return "go", nil }
func (d *device) File() *os.File           { return nil }
func (d *device) Events() <-chan tun.Event { return d.events }
func (d *device) MTU() (int, error)        { return d.mtu, nil }
func (d *device) BatchSize() int           { return 1 } // WireGuard uses the larger one of its socket.

// Read waits for a packet of the app, and also returns the ones that are ready behind it.
func (d *device) Read(buffers [][]byte, sizes []int, offset int) (count int, err error) {
	packet := d.link.ReadContext(d.closed)
	for packet != nil {
		view := packet.ToView()
		packet.DecRef()
		sizes[count], err = view.Read(buffers[count][offset:])
		view.Release()
		if err != nil {
			return count, err
		}
		if count++; count == len(buffers) {
			return count, nil
		}
		packet = d.link.Read()
	}
	if count == 0 {
		return 0, os.ErrClosed
	}
	return count, nil
}

// Write delivers packets that came through the VPN. After Close they are dropped.
func (d *device) Write(buffers [][]byte, offset int) (int, error) {
	for _, b := range buffers {
		data := b[offset:]
		if len(data) == 0 {
			continue
		}
		var number tcpip.NetworkProtocolNumber
		switch data[0] >> 4 {
		case 4:
			number = ipv4.ProtocolNumber
		case 6:
			number = ipv6.ProtocolNumber
		default:
			return 0, syscall.EAFNOSUPPORT
		}
		packet := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(data)})
		d.link.InjectInbound(number, packet)
		packet.DecRef()
	}
	return len(buffers), nil
}

// Close ends all connections. Everything else can still be called at the same time, and afterwards.
func (d *device) Close() error {
	d.once.Do(func() {
		d.stop()
		d.stack.RemoveNIC(nic)
		d.stack.Close()
		d.link.Close()
		close(d.events) // Only written to before anybody has the device.
	})
	return nil
}

func protocol(address netip.Addr) tcpip.NetworkProtocolNumber {
	if address.Is4() {
		return ipv4.ProtocolNumber
	}
	return ipv6.ProtocolNumber
}

func fullAddress(address netip.AddrPort) (tcpip.FullAddress, tcpip.NetworkProtocolNumber) {
	ip := address.Addr().Unmap()
	return tcpip.FullAddress{NIC: nic, Addr: tcpip.AddrFromSlice(ip.AsSlice()), Port: address.Port()}, protocol(ip)
}

// DialContextTCPAddrPort connects through the VPN. The connection is nil if there is an error.
func (n *Net) DialContextTCPAddrPort(ctx context.Context, address netip.AddrPort) (net.Conn, error) {
	to, number := fullAddress(address)
	c, err := gonet.DialContextTCP(ctx, n.stack, to, number)
	if err != nil {
		return nil, err // Not c, which would be a nil pointer in an interface that is not nil.
	}
	return c, nil
}

// DialUDPAddrPort sends and receives datagrams of one address through the VPN.
func (n *Net) DialUDPAddrPort(address netip.AddrPort) (net.Conn, error) {
	to, number := fullAddress(address)
	c, err := gonet.DialUDP(n.stack, nil, &to, number)
	if err != nil {
		return nil, err
	}
	return c, nil
}

// ListenTCP accepts connections from the other side of the VPN.
func (n *Net) ListenTCP(address netip.AddrPort) (net.Listener, error) {
	at, number := fullAddress(address)
	l, err := gonet.ListenTCP(n.stack, at, number)
	if err != nil {
		return nil, err
	}
	return l, nil
}

// ListenUDP receives datagrams from the other side of the VPN.
func (n *Net) ListenUDP(address netip.AddrPort) (net.PacketConn, error) {
	at, number := fullAddress(address)
	c, err := gonet.DialUDP(n.stack, &at, nil, number)
	if err != nil {
		return nil, err
	}
	return c, nil
}
