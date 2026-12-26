// Package tunnel runs WireGuard entirely in userspace and exposes it to the app as an
// authenticated HTTP CONNECT proxy on the loopback interface.
package tunnel

import (
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"net"
	"net/netip"
	"slices"
	"strconv"
	"strings"
)

const defaultMTU = 1280 // The IPv6 minimum, which works on every mobile network.

// protonAddress is the same in every configuration of Proton.
var protonAddress = netip.MustParseAddr("10.2.0.2")

// defaultDNS is only ever queried through the tunnel.
var defaultDNS = netip.MustParseAddr("1.1.1.1")

type peer struct {
	publicKey, presharedKey string // Hex, as the WireGuard UAPI expects.
	endpoint                string
	allowedIPs              []netip.Prefix
}

// Config is a parsed wg-quick configuration.
type Config struct {
	privateKey string
	addresses  []netip.Addr
	dns        []netip.Addr
	mtu        int
	peers      []*peer
}

// Parse reads a wg-quick .conf file. Keys that only matter to system wide VPNs are ignored.
// Errors never contain key material.
func Parse(text string) (*Config, error) {
	c := &Config{mtu: defaultMTU}
	section := ""
	var p *peer

	text = strings.TrimPrefix(text, "\ufeff")
	for i, line := range strings.Split(text, "\n") {
		if at := strings.IndexAny(line, "#;"); at >= 0 {
			line = line[:at]
		}
		line = strings.TrimSpace(line)
		if line == "" {
			continue
		}
		fail := func(what string) error { return fmt.Errorf("line %d: %s", i+1, what) }

		if strings.HasPrefix(line, "[") {
			section = strings.ToLower(line)
			switch section {
			case "[interface]":
			case "[peer]":
				p = &peer{}
				c.peers = append(c.peers, p)
			default:
				return nil, fail("unknown section")
			}
			continue
		}

		key, value, ok := strings.Cut(line, "=")
		if !ok {
			return nil, fail("expected key = value")
		}
		key, value = strings.ToLower(strings.TrimSpace(key)), strings.TrimSpace(value)

		var err error
		switch section + key {
		case "[interface]privatekey":
			c.privateKey, err = hexKey(value)
		case "[interface]address":
			for _, item := range list(value) {
				var prefix netip.Prefix
				if prefix, err = parsePrefix(item); err != nil {
					break
				}
				c.addresses = append(c.addresses, prefix.Addr())
			}
		case "[interface]dns":
			for _, item := range list(value) {
				// Other entries are search domains, which are not needed here.
				if addr, dnsErr := netip.ParseAddr(item); dnsErr == nil {
					c.dns = append(c.dns, addr)
				}
			}
		case "[interface]mtu":
			c.mtu, err = strconv.Atoi(value)
			if err == nil && (c.mtu < 576 || c.mtu > 65535) {
				err = fmt.Errorf("out of range")
			}
		case "[peer]publickey":
			p.publicKey, err = hexKey(value)
		case "[peer]presharedkey":
			p.presharedKey, err = hexKey(value)
		case "[peer]endpoint":
			var host, port string
			if host, port, err = net.SplitHostPort(value); err == nil {
				n, portErr := strconv.Atoi(port)
				if host == "" || portErr != nil || n < 1 || n > 65535 {
					err = fmt.Errorf("invalid")
				}
			}
			p.endpoint = value
		case "[peer]allowedips":
			for _, item := range list(value) {
				var prefix netip.Prefix
				if prefix, err = parsePrefix(item); err != nil {
					break
				}
				p.allowedIPs = append(p.allowedIPs, prefix)
			}
		case "[peer]persistentkeepalive":
			if strings.EqualFold(value, "off") {
				break
			}
			var seconds int
			if seconds, err = strconv.Atoi(value); err == nil && (seconds < 0 || seconds > 65535) {
				err = fmt.Errorf("out of range")
			}
		default:
			if section == "" {
				return nil, fail("not a WireGuard configuration")
			}
		}
		if err != nil {
			return nil, fail("invalid " + key)
		}
	}

	switch {
	case c.privateKey == "":
		return nil, fmt.Errorf("PrivateKey is missing")
	case len(c.addresses) == 0:
		return nil, fmt.Errorf("Address is missing")
	case len(c.peers) == 0:
		return nil, fmt.Errorf("[Peer] is missing")
	}
	for _, p := range c.peers {
		if p.publicKey == "" {
			return nil, fmt.Errorf("PublicKey is missing")
		}
		if p.endpoint == "" {
			return nil, fmt.Errorf("Endpoint is missing")
		}
		if len(p.allowedIPs) == 0 {
			return nil, fmt.Errorf("AllowedIPs is missing")
		}
	}
	if len(c.dns) == 0 {
		c.dns = []netip.Addr{defaultDNS}
	}
	return c, nil
}

// Server is the host or address of the server, without the port.
func (c *Config) Server() string {
	host, _, _ := net.SplitHostPort(c.peers[0].endpoint)
	return host
}

// Some networks block the usual WireGuard port. Proton answers on these too.
var protonPorts = []string{"51820", "443", "51820", "1224"}

// endpointFor returns the endpoint for an attempt to connect.
func (c *Config) endpointFor(attempt int, endpoint string) string {
	host, port, err := net.SplitHostPort(endpoint)
	if err != nil || port != protonPorts[0] || !slices.Contains(c.addresses, protonAddress) {
		return endpoint
	}
	return net.JoinHostPort(host, protonPorts[attempt%len(protonPorts)])
}

// same tells if both use the same key with the same server. One key can be used with several.
func (c *Config) same(other *Config) bool {
	return other != nil && c.privateKey == other.privateKey && c.peers[0].endpoint == other.peers[0].endpoint
}

// uapi builds the device configuration. resolve turns a host:port into an ip:port.
func (c *Config) uapi(resolve func(string) (string, error)) (string, error) {
	var b strings.Builder
	fmt.Fprintf(&b, "private_key=%s\n", c.privateKey)
	for _, p := range c.peers {
		endpoint, err := resolve(p.endpoint)
		if err != nil {
			return "", err
		}
		fmt.Fprintf(&b, "public_key=%s\n", p.publicKey)
		if p.presharedKey != "" {
			fmt.Fprintf(&b, "preshared_key=%s\n", p.presharedKey)
		}
		// PersistentKeepalive is left out on purpose. It is for reaching a device from outside, and
		// would wake up the radio of the phone every 25 seconds, even without music.
		fmt.Fprintf(&b, "endpoint=%s\n", endpoint)
		for _, prefix := range p.allowedIPs {
			fmt.Fprintf(&b, "allowed_ip=%s\n", prefix)
		}
	}
	return b.String(), nil
}

func hexKey(value string) (string, error) {
	raw, err := base64.StdEncoding.DecodeString(value)
	if err != nil || len(raw) != 32 {
		return "", fmt.Errorf("invalid key")
	}
	return hex.EncodeToString(raw), nil
}

func parsePrefix(value string) (netip.Prefix, error) {
	if strings.Contains(value, "/") {
		return netip.ParsePrefix(value)
	}
	addr, err := netip.ParseAddr(value)
	if err != nil {
		return netip.Prefix{}, err
	}
	return netip.PrefixFrom(addr, addr.BitLen()), nil
}

func list(value string) (items []string) {
	for _, item := range strings.Split(value, ",") {
		if item = strings.TrimSpace(item); item != "" {
			items = append(items, item)
		}
	}
	return
}
