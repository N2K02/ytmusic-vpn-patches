// Package proton prepares WireGuard configurations for a signed in Proton VPN account, in the way
// the downloads page of the Proton VPN website does. The requests themselves are made by the app.
// https://github.com/ProtonMail/WebClients/tree/main/packages/vpn/src/components/WireGuardConfigurationSection
package proton

import (
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha512"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net/netip"
	"sort"
	"strings"

	"github.com/N2K02/ytmusic-vpn-patches/native/tunnel"
)

const (
	// Count is how many servers are set up, so that there is another one when the first is down.
	Count      = 3
	deviceName = "YouTube Music"

	featureSecureCore = 1
	featureTor        = 2
)

// Plan is one key to register at Proton, and the configuration that works once it is registered.
type Plan struct {
	Name   string
	Body   string // The JSON to post to vpn/v1/certificate. Holds only the public key.
	Config string
}

// flag accepts the numbers and booleans that the API uses. A missing value counts as true.
type flag struct{ off bool }

func (f *flag) UnmarshalJSON(data []byte) error {
	f.off = string(data) == "0" || string(data) == "false"
	return nil
}

type server struct {
	EntryIP         string
	Label           string
	Status          flag
	X25519PublicKey string
}

type logical struct {
	Name     string
	Tier     int
	Features int
	Score    float64
	Status   flag
	Servers  []server
}

// Prepare picks the best servers that the plan of the account includes.
// account is the answer of vpn/v2, and logicals the answer of vpn/v1/logicals.
func Prepare(account, logicals string) ([]Plan, error) {
	var user struct{ VPN *struct{ MaxTier int } }
	if err := json.Unmarshal([]byte(account), &user); err != nil || user.VPN == nil {
		return nil, errors.New("unexpected account information")
	}
	var list struct{ LogicalServers []logical }
	if err := json.Unmarshal([]byte(logicals), &list); err != nil {
		return nil, errors.New("unexpected server list")
	}
	// Proton gives the lowest score to the best server for this user.
	sort.SliceStable(list.LogicalServers, func(i, j int) bool {
		return list.LogicalServers[i].Score < list.LogicalServers[j].Score
	})

	var plans []Plan
	used := map[string]bool{}
	for _, l := range list.LogicalServers {
		if len(plans) == Count {
			break
		}
		if l.Tier > user.VPN.MaxTier || l.Status.off || l.Features&(featureSecureCore|featureTor) != 0 {
			continue
		}
		for _, s := range l.Servers {
			ip, err := netip.ParseAddr(s.EntryIP)
			if err != nil || s.Status.off || used[s.EntryIP] || s.X25519PublicKey == "" {
				continue
			}
			plan, err := prepare(ascii(l.Name), ip, s)
			if err != nil {
				continue
			}
			used[s.EntryIP] = true
			plans = append(plans, plan)
			break
		}
	}
	if len(plans) == 0 {
		return nil, errors.New("no server is available for this account")
	}
	return plans, nil
}

func prepare(name string, ip netip.Addr, s server) (Plan, error) {
	public, private, err := newKey()
	if err != nil {
		return Plan{}, err
	}
	// The defaults of the website for every plan.
	features := map[string]any{
		"SplitTCP":      true, // VPN Accelerator
		"peerName":      name,
		"peerIp":        ip.String(),
		"peerPublicKey": s.X25519PublicKey,
		"platform":      "Android",
	}
	if s.Label != "" {
		features["Bouncing"] = s.Label
	}
	body, err := json.Marshal(map[string]any{
		"ClientPublicKey": public,
		"Mode":            "persistent",
		"DeviceName":      deviceName,
		"Features":        features,
	})
	if err != nil {
		return Plan{}, err
	}
	config := fmt.Sprintf("[Interface]\nPrivateKey = %s\nAddress = 10.2.0.2/32\nDNS = 10.2.0.1\n\n"+
		"[Peer]\nPublicKey = %s\nAllowedIPs = 0.0.0.0/0, ::/0\nEndpoint = %s\nPersistentKeepalive = 25\n",
		private, s.X25519PublicKey, netip.AddrPortFrom(ip, 51820))
	if _, err = tunnel.Parse(config); err != nil {
		return Plan{}, err
	}
	return Plan{Name: "Proton " + name, Body: string(body), Config: config}, nil
}

// newKey returns the Ed25519 public key that Proton registers, and the WireGuard private key that
// belongs to it.
func newKey() (public, private string, err error) {
	pub, key, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return "", "", err
	}
	return base64.StdEncoding.EncodeToString(pub), wireGuardKey(key.Seed()), nil
}

func wireGuardKey(seed []byte) string {
	hash := sha512.Sum512(seed)
	hash[0] &= 0xf8
	hash[31] &= 0x7f
	hash[31] |= 0x40
	return base64.StdEncoding.EncodeToString(hash[:32])
}

func ascii(text string) string {
	return strings.Map(func(r rune) rune {
		if r < ' ' || r > '~' {
			return -1
		}
		return r
	}, text)
}
