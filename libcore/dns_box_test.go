package libcore

import (
	"context"
	"net"
	"testing"

	"github.com/miekg/dns"
	"github.com/sagernet/sing-box/option"
)

type lookupTransportStub struct {
	network string
}

func (*lookupTransportStub) Raw() bool            { return false }
func (*lookupTransportStub) NetworkHandle() int64 { return -1 }

func (s *lookupTransportStub) Lookup(result *ExchangeContext, network, domain string) error {
	s.network = network
	if domain == "missing.test" {
		result.ErrorCode(dns.RcodeNameError)
	} else if network == "ip4" {
		result.Success("192.0.2.42")
	} else {
		result.Success("2001:db8::42")
	}
	return nil
}

func (*lookupTransportStub) Exchange(*ExchangeContext, []byte) error {
	panic("unexpected raw query on legacy transport")
}

func TestAndroidLegacyDNSResponse(t *testing.T) {
	stub := new(lookupTransportStub)
	resolver := newPlatformTransport(stub, "test", option.LocalDNSServerOptions{})
	ctx := context.Background()

	for _, test := range []struct {
		name    string
		qtype   uint16
		network string
		rcode   int
		wantIP  net.IP
	}{
		{"example.test.", dns.TypeA, "ip4", dns.RcodeSuccess, net.IPv4(192, 0, 2, 42)},
		{"example.test.", dns.TypeAAAA, "ip6", dns.RcodeSuccess, net.ParseIP("2001:db8::42")},
		{"missing.test.", dns.TypeA, "ip4", dns.RcodeNameError, nil},
		{"example.test.", dns.TypeTXT, "", dns.RcodeNotImplemented, nil},
	} {
		stub.network = ""
		query := new(dns.Msg).SetQuestion(test.name, test.qtype)
		response, err := resolver.Exchange(ctx, query)
		if err != nil {
			t.Fatal(err)
		}
		if response.Rcode != test.rcode || response.Id != query.Id || stub.network != test.network {
			t.Fatalf("unexpected response: %v (network %s)", response, stub.network)
		}
		if test.wantIP != nil {
			if len(response.Answer) != 1 {
				t.Fatalf("unexpected answers: %v", response.Answer)
			}
			var ip net.IP
			switch record := response.Answer[0].(type) {
			case *dns.A:
				ip = record.A
			case *dns.AAAA:
				ip = record.AAAA
			}
			if !test.wantIP.Equal(ip) {
				t.Fatalf("got %v, want %v", ip, test.wantIP)
			}
		}
	}
}
