// libbox/dns.go

package libcore

import (
	"context"
	"errors"
	"net/netip"
	"strings"
	"sync"
	"syscall"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"

	mDNS "github.com/miekg/dns"
)

var rawQueryFunc func(ctx context.Context, networkHandle int64, request []byte) ([]byte, error)

type LocalDNSTransport interface {
	Raw() bool
	NetworkHandle() int64
	Lookup(ctx *ExchangeContext, network string, domain string) error
	Exchange(ctx *ExchangeContext, message []byte) error
}

var gLocalDNSTransport *platformLocalDNSTransport = nil

type platformLocalDNSTransport struct {
	dns.TransportAdapter
	iif LocalDNSTransport
	raw bool
}

func newPlatformTransport(iif LocalDNSTransport, tag string, options option.LocalDNSServerOptions) *platformLocalDNSTransport {
	return &platformLocalDNSTransport{
		TransportAdapter: dns.NewTransportAdapterWithLocalOptions(constant.DNSTypeLocal, tag, options),
		iif:              iif,
		raw:              iif.Raw(),
	}
}

func (p *platformLocalDNSTransport) Start(adapter.StartStage, *adapter.Scope) error {
	return nil
}

func (p *platformLocalDNSTransport) Reset() {}

func (p *platformLocalDNSTransport) ExchangeAsync(ctx context.Context, message *mDNS.Msg, callback func(*mDNS.Msg, error)) {
	go func() {
		response, err := p.Exchange(ctx, message)
		callback(response, err)
	}()
}

func (p *platformLocalDNSTransport) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	if len(message.Question) == 0 {
		return dns.FixedResponseStatus(message, mDNS.RcodeFormatError), nil
	}
	if p.raw && rawQueryFunc != nil {
		handle := p.iif.NetworkHandle()
		if handle < 0 {
			return nil, syscall.ENETUNREACH
		}
		payload, err := message.Pack()
		if err != nil {
			return nil, err
		}
		raw, err := rawQueryFunc(ctx, handle, payload)
		if err != nil {
			return nil, err
		}
		response := new(mDNS.Msg)
		if err := response.Unpack(raw); err != nil {
			return nil, err
		}
		return response, nil
	}

	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	done := make(chan struct{})
	response := &ExchangeContext{context: ctx, done: sync.OnceFunc(func() { close(done) })}
	question := message.Question[0]
	if p.raw {
		payload, err := message.Pack()
		if err != nil {
			return nil, err
		}
		if err := p.iif.Exchange(response, payload); err != nil {
			return nil, err
		}
	} else {
		var network string
		switch question.Qtype {
		case mDNS.TypeA:
			network = "ip4"
		case mDNS.TypeAAAA:
			network = "ip6"
		default:
			return dns.FixedResponseStatus(message, mDNS.RcodeNotImplemented), nil
		}
		if err := p.iif.Lookup(response, network, strings.TrimSuffix(question.Name, ".")); err != nil {
			return nil, err
		}
	}
	select {
	case <-done:
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	var rcode dns.RcodeError
	if errors.As(response.error, &rcode) {
		return dns.FixedResponseStatus(message, int(rcode)), nil
	}
	if response.error != nil {
		return nil, response.error
	}
	if p.raw {
		return &response.message, nil
	}
	return dns.FixedResponse(message.Id, question, response.addresses, constant.DefaultDNSTTL), nil
}

type Func interface {
	Invoke() error
}

type ExchangeContext struct {
	context   context.Context
	message   mDNS.Msg
	addresses []netip.Addr
	error     error
	done      func()
}

func (c *ExchangeContext) OnCancel(callback Func) {
	go func() {
		<-c.context.Done()
		callback.Invoke()
	}()
}

func (c *ExchangeContext) Success(result string) {
	c.addresses = common.Map(common.Filter(strings.Split(result, "\n"), func(it string) bool {
		return !common.IsEmpty(it)
	}), func(it string) netip.Addr {
		return M.ParseSocksaddrHostPort(it, 0).Unwrap().Addr
	})
	c.done()
}

func (c *ExchangeContext) RawSuccess(result []byte) {
	err := c.message.Unpack(result)
	if err != nil {
		c.error = E.Cause(err, "parse response")
	}
	c.done()
}

func (c *ExchangeContext) ErrorCode(code int32) {
	c.error = dns.RcodeError(code)
	c.done()
}

func (c *ExchangeContext) ErrnoCode(code int32) {
	c.error = syscall.Errno(code)
	c.done()
}
