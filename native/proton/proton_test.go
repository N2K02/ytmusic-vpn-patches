package proton

import (
	"crypto/ecdh"
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"math/big"
	"slices"
	"strings"
	"testing"
)

var peerKey = base64.StdEncoding.EncodeToString(make([]byte, 32))

func entry(name string, tier, features int, score float64, status int, ip, serverStatus, key string) string {
	return fmt.Sprintf(`{"Name":%q,"Tier":%d,"Features":%d,"Score":%g,"Status":%d,"Load":3,"Servers":[{"EntryIP":%q,"Label":"1","Status":%s,"X25519PublicKey":%q}]}`,
		name, tier, features, score, status, ip, serverStatus, key)
}

func servers(entries ...string) string {
	return `{"Code":1000,"LogicalServers":[` + strings.Join(entries, ",") + `]}`
}

func names(plans []Plan) (result []string) {
	for _, p := range plans {
		result = append(result, p.Name)
	}
	return
}

const freeAccount = `{"Code":1000,"VPN":{"MaxTier":0,"PlanName":"vpnfree"}}`

func TestPicksTheBestServersOfThePlan(t *testing.T) {
	list := servers(
		entry("NL-FREE#9", 0, 0, 5, 1, "192.0.2.9", "1", peerKey),
		entry("CH#1", 2, 0, 0.1, 1, "192.0.2.1", "1", peerKey),
		entry("US-FREE#2", 0, 0, 1.5, 1, "192.0.2.2", "true", peerKey),
		entry("DOWN-FREE#1", 0, 0, 0.2, 0, "192.0.2.3", "1", peerKey),
		entry("DOWN-FREE#2", 0, 0, 0.2, 1, "192.0.2.4", "0", peerKey),
		entry("SC-FREE#1", 0, 1, 0.2, 1, "192.0.2.5", "1", peerKey),
		entry("TOR-FREE#1", 0, 2, 0.2, 1, "192.0.2.6", "1", peerKey),
		entry("NOKEY-FREE#1", 0, 0, 0.2, 1, "192.0.2.7", "1", ""),
		entry("US-FREE#3", 0, 0, 2, 1, "192.0.2.2", "1", peerKey), // The same machine.
		entry("JP-FREE#1", 0, 0, 3, 1, "192.0.2.8", "1", peerKey),
		entry("RO-FREE#1", 0, 0, 9, 1, "192.0.2.10", "1", peerKey),
	)
	free, err := Prepare(freeAccount, list)
	if want := []string{"Proton US-FREE#2", "Proton JP-FREE#1", "Proton NL-FREE#9"}; err != nil || !slices.Equal(names(free), want) {
		t.Fatalf("%v %v", names(free), err)
	}
	paid, err := Prepare(`{"VPN":{"MaxTier":2}}`, list)
	if err != nil || paid[0].Name != "Proton CH#1" {
		t.Fatalf("%v %v", names(paid), err)
	}
}

func TestRegistersOnlyThePublicKeyThatBelongsToTheConfig(t *testing.T) {
	plans, err := Prepare(freeAccount, servers(entry("NL-FREE#1", 0, 0, 1, 1, "192.0.2.9", "1", peerKey)))
	if err != nil {
		t.Fatal(err)
	}
	var body struct {
		ClientPublicKey, Mode, DeviceName string
		Features                          map[string]any
	}
	if err = json.Unmarshal([]byte(plans[0].Body), &body); err != nil {
		t.Fatal(err)
	}
	if body.Mode != "persistent" || body.DeviceName != deviceName || body.Features["peerIp"] != "192.0.2.9" ||
		body.Features["SplitTCP"] != true || body.Features["Bouncing"] != "1" {
		t.Fatalf("%+v", body)
	}
	_, rest, _ := strings.Cut(plans[0].Config, "PrivateKey = ")
	private, _, _ := strings.Cut(rest, "\n")
	if strings.Contains(plans[0].Body, private) {
		t.Fatal("the private key would be sent")
	}
	if !strings.Contains(plans[0].Config, "Endpoint = 192.0.2.9:51820\n") {
		t.Fatal(plans[0].Config)
	}

	// Proton converts the registered Ed25519 key to X25519: u = (1 + y) / (1 - y).
	raw, _ := base64.StdEncoding.DecodeString(body.ClientPublicKey)
	if len(raw) != ed25519.PublicKeySize {
		t.Fatal(len(raw))
	}
	scalar, _ := base64.StdEncoding.DecodeString(private)
	key, err := ecdh.X25519().NewPrivateKey(scalar)
	if err != nil {
		t.Fatal(err)
	}
	if got := montgomery(raw); !slices.Equal(got, key.PublicKey().Bytes()) {
		t.Fatal("the keys do not belong together")
	}
}

func montgomery(ed []byte) []byte {
	p := new(big.Int).Sub(new(big.Int).Lsh(big.NewInt(1), 255), big.NewInt(19))
	little := slices.Clone(ed)
	little[31] &= 0x7f
	slices.Reverse(little)
	y := new(big.Int).SetBytes(little)
	one := big.NewInt(1)
	inverse := new(big.Int).ModInverse(new(big.Int).Mod(new(big.Int).Sub(one, y), p), p)
	u := new(big.Int).Mul(new(big.Int).Add(one, y), inverse)
	out := u.Mod(u, p).FillBytes(make([]byte, 32))
	slices.Reverse(out)
	return out
}

func TestRejectsUnexpectedAnswers(t *testing.T) {
	good := servers(entry("NL-FREE#1", 0, 0, 1, 1, "192.0.2.9", "1", peerKey))
	for name, c := range map[string][2]string{
		"signed out":   {`{"Code":401,"Error":"Invalid access token"}`, good},
		"not json":     {"<html>", good},
		"bad list":     {freeAccount, "<html>"},
		"empty list":   {freeAccount, `{"LogicalServers":[]}`},
		"bad address":  {freeAccount, servers(entry("X", 0, 0, 1, 1, "1.1.1.1\nPrivateKey=x", "1", peerKey))},
		"bad peer key": {freeAccount, servers(entry("X", 0, 0, 1, 1, "192.0.2.9", "1", "x\n[Peer]"))},
	} {
		if plans, err := Prepare(c[0], c[1]); err == nil {
			t.Errorf("%s: accepted %v", name, plans)
		}
	}
}

func TestReplacesOnlyWhatCannotBeUsed(t *testing.T) {
	list := servers(
		entry("JP-FREE#1", 0, 0, 5, 1, "192.0.2.1", "1", peerKey),
		entry("US-FREE#1", 0, 0, 3, 1, "192.0.2.2", "1", peerKey), // Did not respond.
		entry("NL-FREE#1", 0, 0, 1, 0, "192.0.2.3", "1", peerKey), // Turned off.
		entry("NL-FREE#2", 0, 0, 1, 1, "192.0.2.4", "1", peerKey),
		entry("US-FREE#2", 0, 0, 4, 1, "192.0.2.5", "1", peerKey),
		entry("CH#1", 2, 0, 0.1, 1, "192.0.2.6", "1", peerKey), // Not in the plan.
		entry("RO-FREE#1", 0, 0, 6, 1, "192.0.2.7", "1", peerKey),
	)
	held := []Held{
		{Name: "Proton JP-FREE#1", IP: "192.0.2.1"},
		{Name: "Proton US-FREE#1", IP: "192.0.2.2", Failed: true},
		{Name: "Proton NL-FREE#1", IP: "192.0.2.3"},
		{Name: "Proton CH#1", IP: "192.0.2.6"},
	}
	got, err := Refresh(freeAccount, list, held)
	if err != nil {
		t.Fatal(err)
	}
	var text []string
	for _, r := range got {
		text = append(text, r.Old+" > "+r.Name)
	}
	want := []string{"Proton US-FREE#1 > Proton US-FREE#2", "Proton NL-FREE#1 > Proton NL-FREE#2", "Proton CH#1 > Proton RO-FREE#1"}
	if !slices.Equal(text, want) {
		t.Fatalf("%q", text)
	}
	if got, err = Refresh(freeAccount, list, held[:1]); err != nil || len(got) != 0 {
		t.Fatalf("%v %v", got, err)
	}
	// The same name on another machine needs a new key.
	if got, _ = Refresh(freeAccount, list, []Held{{Name: "Proton JP-FREE#1", IP: "198.51.100.1"}}); len(got) != 1 {
		t.Fatalf("%v", got)
	}
	// Without a replacement, the old one is kept.
	only := servers(entry("US-FREE#1", 0, 0, 3, 1, "192.0.2.2", "1", peerKey))
	if got, err = Refresh(freeAccount, only, held[1:2]); err != nil || len(got) != 0 {
		t.Fatalf("%v %v", got, err)
	}
	if _, err = Refresh(`{"Code":401}`, list, held); err == nil {
		t.Fatal("accepted a signed out account")
	}
}

func TestCountries(t *testing.T) {
	list := servers(
		entry("US-FREE#1", 0, 0, 3, 1, "192.0.2.2", "1", peerKey),
		entry("JP-FREE#1", 0, 0, 5, 1, "192.0.2.1", "1", peerKey),
		entry("US-FREE#2", 0, 0, 2, 1, "192.0.2.5", "1", peerKey),
		entry("CH#1", 2, 0, 0.1, 1, "192.0.2.6", "1", peerKey),
	)
	codes, err := Countries(freeAccount, list)
	if err != nil || !slices.Equal(codes, []string{"JP", "US"}) {
		t.Fatalf("%v %v", codes, err)
	}
	held := []Held{{Name: "Proton US-FREE#2", IP: "192.0.2.5"}}
	plan, err := Add(freeAccount, list, "US", held)
	if err != nil || plan.Name != "Proton US-FREE#1" {
		t.Fatalf("%v %v", plan.Name, err)
	}
	if _, err = Add(freeAccount, list, "CH", nil); err == nil {
		t.Fatal("offered a server that is not in the plan")
	}
	if _, err = Add(freeAccount, list, "JP", []Held{{Name: "Proton JP-FREE#1", IP: "192.0.2.1"}}); err == nil {
		t.Fatal("offered the same server again")
	}
}
