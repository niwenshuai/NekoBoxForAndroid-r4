package libcore

import (
	"context"

	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/include"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
)

func nekoBoxContext(ctx context.Context, localTransport LocalDNSTransport) context.Context {
	transports := include.DNSTransportRegistry()
	if localTransport != nil {
		dns.RegisterTransport(transports, "local", func(ctx context.Context, logger log.ContextLogger, tag string, options option.LocalDNSServerOptions) (adapter.DNSTransport, error) {
			return newPlatformTransport(localTransport, tag, options), nil
		})
	}
	return box.Context(ctx, include.InboundRegistry(), include.OutboundRegistry(), include.EndpointRegistry(),
		transports, include.ServiceRegistry(), include.CertificateProviderRegistry())
}
