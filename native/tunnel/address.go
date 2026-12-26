package tunnel

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// AddressURL answers with the address and country that a website sees.
const AddressURL = "https://www.cloudflare.com/cdn-cgi/trace"

// Where Android 14+ keeps the certificates that can be updated.
const androidCertificates = "/apex/com.android.conscrypt/cacerts"

// Address asks through the VPN which address and country websites see. It never asks directly.
func (t *Tunnel) Address(url string) (ip, country string, err error) {
	s := t.current()
	if s == nil {
		return "", "", errors.New("the VPN is not connected")
	}
	dial := func(ctx context.Context, _, target string) (net.Conn, error) { return s.dial(ctx, target) }
	client := &http.Client{
		Timeout: dialTimeout,
		Transport: &http.Transport{
			DialContext:       dial,
			TLSClientConfig:   &tls.Config{RootCAs: certificates()},
			DisableKeepAlives: true,
		},
	}
	ctx, cancel := context.WithTimeout(t.ctx, dialTimeout+time.Second)
	defer cancel()
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return "", "", err
	}
	response, err := client.Do(request)
	if err != nil {
		return "", "", errors.New("the check did not answer")
	}
	defer response.Body.Close()
	body, err := io.ReadAll(io.LimitReader(response.Body, 16<<10))
	if err != nil || response.StatusCode != http.StatusOK {
		return "", "", errors.New("the check did not answer")
	}
	return parseTrace(string(body))
}

func parseTrace(body string) (ip, country string, err error) {
	for _, line := range strings.Split(body, "\n") {
		if value, ok := strings.CutPrefix(line, "ip="); ok {
			ip = strings.TrimSpace(value)
		}
		if value, ok := strings.CutPrefix(line, "loc="); ok {
			country = strings.TrimSpace(value)
		}
	}
	if ip == "" {
		return "", "", errors.New("unexpected answer of the check")
	}
	return ip, country, nil
}

func certificates() *x509.CertPool {
	pool, err := x509.SystemCertPool()
	if err != nil {
		pool = x509.NewCertPool()
	}
	files, _ := filepath.Glob(filepath.Join(androidCertificates, "*"))
	for _, file := range files {
		if pem, err := os.ReadFile(file); err == nil {
			pool.AppendCertsFromPEM(pem)
		}
	}
	return pool
}
