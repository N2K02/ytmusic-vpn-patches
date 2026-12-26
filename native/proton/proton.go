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
	"slices"
	"sort"
	"strings"

	"github.com/N2K02/ytmusic-vpn-patches/native/tunnel"
)

const (
	// Count is how many servers are set up, so that there is another one when the first is down.
	Count      = 3
	deviceName = "YouTube Music"
	prefix     = "Proton " // Of the names in the app.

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

// Held is a server that the app already uses.
type Held struct {
	Name   string // As in Plan.
	IP     string
	Failed bool // Whether it did not respond when it was tested.
}

// Replacement is a new server for one that cannot be used any more.
type Replacement struct {
	Old string // The name of the replaced one.
	Plan
}

// candidate is a server that the plan of the account includes and that is up.
type candidate struct {
	name string
	ip   netip.Addr
	server
}

// country is the code that the names start with, such as in "NL-FREE#1".
func (c candidate) country() string { return country(c.name) }

func country(name string) string {
	if len(name) < 2 {
		return ""
	}
	return name[:2]
}

// candidates returns the best servers first.
// account is the answer of vpn/v2, and logicals the answer of vpn/v1/logicals.
func candidates(account, logicals string) ([]candidate, error) {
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
	var found []candidate
	for _, l := range list.LogicalServers {
		if l.Tier > user.VPN.MaxTier || l.Status.off || l.Features&(featureSecureCore|featureTor) != 0 {
			continue
		}
		for _, s := range l.Servers {
			ip, err := netip.ParseAddr(s.EntryIP)
			if err != nil || s.Status.off || s.X25519PublicKey == "" {
				continue
			}
			found = append(found, candidate{ascii(l.Name), ip, s})
		}
	}
	if len(found) == 0 {
		return nil, errors.New("no server is available for this account")
	}
	return found, nil
}

// picker never picks a machine or a name twice.
type picker struct {
	candidates []candidate
	used       map[string]bool
}

func newPicker(found []candidate, held []Held) *picker {
	p := &picker{found, map[string]bool{}}
	for _, h := range held {
		p.used[h.Name], p.used[h.IP] = true, true
	}
	return p
}

// pick returns a key for the best server that fits.
func (p *picker) pick(fits func(candidate) bool) (Plan, bool) {
	for _, c := range p.candidates {
		if p.used[prefix+c.name] || p.used[c.ip.String()] || !fits(c) {
			continue
		}
		plan, err := prepare(c.name, c.ip, c.server)
		if err != nil {
			continue
		}
		p.used[prefix+c.name], p.used[c.ip.String()] = true, true
		return plan, true
	}
	return Plan{}, false
}

// Prepare picks the first servers of a new user.
func Prepare(account, logicals string) ([]Plan, error) {
	found, err := candidates(account, logicals)
	if err != nil {
		return nil, err
	}
	var plans []Plan
	p := newPicker(found, nil)
	for len(plans) < Count {
		plan, ok := p.pick(func(candidate) bool { return true })
		if !ok {
			break
		}
		plans = append(plans, plan)
	}
	if len(plans) == 0 {
		return nil, errors.New("no server is available for this account")
	}
	return plans, nil
}

// Refresh finds replacements for the servers that Proton removed or turned off, that the account
// may not use any more, or that did not respond. They are in the same country if possible.
// Servers that still work are left alone, so usually there is nothing to replace.
func Refresh(account, logicals string, held []Held) ([]Replacement, error) {
	found, err := candidates(account, logicals)
	if err != nil {
		return nil, err
	}
	available := map[string]bool{}
	for _, c := range found {
		available[prefix+c.name+" "+c.ip.String()] = true
	}
	var replacements []Replacement
	p := newPicker(found, held)
	for _, h := range held {
		if !h.Failed && available[h.Name+" "+h.IP] {
			continue
		}
		wanted := country(strings.TrimPrefix(h.Name, prefix))
		plan, ok := p.pick(func(c candidate) bool { return c.country() == wanted })
		if !ok {
			plan, ok = p.pick(func(candidate) bool { return true })
		}
		if ok {
			replacements = append(replacements, Replacement{h.Name, plan})
		}
	}
	return replacements, nil
}

// Add picks the best server in a country.
func Add(account, logicals, code string, held []Held) (Plan, error) {
	found, err := candidates(account, logicals)
	if err != nil {
		return Plan{}, err
	}
	plan, ok := newPicker(found, held).pick(func(c candidate) bool { return c.country() == code })
	if !ok {
		return Plan{}, errors.New("no other server is available there")
	}
	return plan, nil
}

// Countries returns the codes of the countries that the account can use, sorted.
func Countries(account, logicals string) ([]string, error) {
	found, err := candidates(account, logicals)
	if err != nil {
		return nil, err
	}
	var codes []string
	for _, c := range found {
		codes = append(codes, c.country())
	}
	slices.Sort(codes)
	return slices.Compact(codes), nil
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
	return Plan{Name: prefix + name, Body: string(body), Config: config}, nil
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
