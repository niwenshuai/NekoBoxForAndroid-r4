package libcore

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"libcore/procfs"
	"net/netip"
	"slices"
	"strings"
	"sync"
	"syscall"

	"github.com/sagernet/sing-box/adapter"
	sblog "github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	tun "github.com/sagernet/sing-tun"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
	N "github.com/sagernet/sing/common/network"
)

type boxPlatformInterfaceWrapper struct {
	tunAccess   sync.RWMutex
	tunPrefixes []netip.Prefix
}

func (w *boxPlatformInterfaceWrapper) ReadWIFIState(_ context.Context) adapter.WIFIState {
	ssid, bssid, _ := strings.Cut(intfBox.WIFIState(), ",")
	return adapter.WIFIState{
		SSID:  ssid,
		BSSID: bssid,
	}
}

func (w *boxPlatformInterfaceWrapper) Initialize(adapter.NetworkManager) error {
	return nil
}

func (w *boxPlatformInterfaceWrapper) UsePlatformAutoDetectInterfaceControl() bool {
	return true
}

func (w *boxPlatformInterfaceWrapper) AutoDetectInterfaceControl(fd int) error {
	// call protect_path
	if !isBgProcess {
		_ = sendFdToProtect(fd, "protect_path")
		return nil
	}
	// bg process call VPNService
	return intfBox.AutoDetectInterfaceControl(int32(fd))
}

func (w *boxPlatformInterfaceWrapper) OpenInterface(options *tun.Options, platformOptions option.TunPlatformOptions) (tun.Tun, error) {
	if len(options.IncludeUID) > 0 || len(options.ExcludeUID) > 0 {
		return nil, E.New("android: unsupported uid options")
	}
	if len(options.IncludeAndroidUser) > 0 {
		return nil, E.New("android: unsupported android_user option")
	}
	payload := struct {
		MTU                      uint32
		DNSMode                  string
		DNSAddress               []netip.Addr
		Inet4Address             []netip.Prefix
		Inet6Address             []netip.Prefix
		Inet4RouteAddress        []netip.Prefix
		Inet6RouteAddress        []netip.Prefix
		Inet4RouteExcludeAddress []netip.Prefix
		Inet6RouteExcludeAddress []netip.Prefix
		IncludePackage           []string
		ExcludePackage           []string
	}{
		uint32(options.MTU), options.DNSMode, options.DNSAddress,
		options.Inet4Address, options.Inet6Address, options.Inet4RouteAddress, options.Inet6RouteAddress,
		options.Inet4RouteExcludeAddress, options.Inet6RouteExcludeAddress, options.IncludePackage, options.ExcludePackage,
	}
	if payload.DNSMode != tun.DNSModeDisabled && len(payload.DNSAddress) == 0 {
		addresses, err := options.DNSServerAddress()
		if err != nil {
			return nil, err
		}
		payload.DNSAddress = addresses
	}
	a, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}
	b, err := json.Marshal(platformOptions)
	if err != nil {
		return nil, err
	}
	tunFd, err := intfBox.OpenTun(string(a), string(b))
	if err != nil {
		return nil, fmt.Errorf("intfBox.OpenTun: %v", err)
	}
	// Do you want to close it?
	tunFd, err = syscall.Dup(tunFd)
	if err != nil {
		return nil, fmt.Errorf("syscall.Dup: %v", err)
	}
	//
	options.FileDescriptor = tunFd
	device, err := tun.New(*options)
	if err != nil {
		syscall.Close(tunFd)
		return nil, err
	}
	name, err := device.Name()
	if err != nil {
		device.Close()
		return nil, fmt.Errorf("read Android TUN name: %w", err)
	}
	options.Name = name
	if monitor := options.InterfaceMonitor; monitor != nil {
		monitor.RegisterMyInterface(name)
	}
	w.tunAccess.Lock()
	w.tunPrefixes = append(w.tunPrefixes, options.Inet4Address...)
	w.tunPrefixes = append(w.tunPrefixes, options.Inet6Address...)
	w.tunAccess.Unlock()
	return device, nil
}

func (w *boxPlatformInterfaceWrapper) UsePlatformInterface() bool { return true }
func (w *boxPlatformInterfaceWrapper) ProcessPlatformOptions(option.TunPlatformOptions) error {
	return nil
}
func (w *boxPlatformInterfaceWrapper) MyInterfaceAddress() []netip.Addr {
	prefixes := w.MyInterfacePrefixes()
	addresses := make([]netip.Addr, 0, len(prefixes))
	for _, prefix := range prefixes {
		addresses = append(addresses, prefix.Addr())
	}
	return addresses
}

// MyInterfacePrefixes supplies the Android VPN ranges without a privileged netlink query.
func (w *boxPlatformInterfaceWrapper) MyInterfacePrefixes() []netip.Prefix {
	w.tunAccess.RLock()
	defer w.tunAccess.RUnlock()
	return slices.Clone(w.tunPrefixes)
}

func (w *boxPlatformInterfaceWrapper) UsePlatformDefaultInterfaceMonitor() bool { return true }
func (w *boxPlatformInterfaceWrapper) CreateDefaultInterfaceMonitor(logger.Logger) tun.DefaultInterfaceMonitor {
	return &interfaceMonitorStub{}
}
func (w *boxPlatformInterfaceWrapper) UsePlatformNetworkInterfaces() bool { return false }
func (w *boxPlatformInterfaceWrapper) NetworkInterfaces() ([]adapter.NetworkInterface, error) {
	return nil, errors.ErrUnsupported
}
func (w *boxPlatformInterfaceWrapper) NetworkExtensionIncludeAllNetworks() bool { return false }
func (w *boxPlatformInterfaceWrapper) UnderNetworkExtension() bool              { return false }
func (w *boxPlatformInterfaceWrapper) ClearDNSCache()                           {}
func (w *boxPlatformInterfaceWrapper) RequestPermissionForWIFIState() error     { return nil }
func (w *boxPlatformInterfaceWrapper) UsePlatformWIFIMonitor() bool             { return true }
func (w *boxPlatformInterfaceWrapper) UsePlatformNotification() bool            { return false }
func (w *boxPlatformInterfaceWrapper) SendNotification(*adapter.Notification) error {
	return errors.ErrUnsupported
}
func (w *boxPlatformInterfaceWrapper) CancelNotification(string, int32) error {
	return errors.ErrUnsupported
}
func (w *boxPlatformInterfaceWrapper) UsePlatformNeighborResolver() bool { return false }
func (w *boxPlatformInterfaceWrapper) StartNeighborMonitor(adapter.NeighborUpdateListener) error {
	return errors.ErrUnsupported
}
func (w *boxPlatformInterfaceWrapper) CloseNeighborMonitor(adapter.NeighborUpdateListener) error {
	return errors.ErrUnsupported
}
func (w *boxPlatformInterfaceWrapper) UsePlatformShell() bool    { return false }
func (w *boxPlatformInterfaceWrapper) CheckPlatformShell() error { return errors.ErrUnsupported }
func (w *boxPlatformInterfaceWrapper) OpenShellSession(*adapter.PlatformUser, string, []string, string, int32, int32) (adapter.ShellSession, error) {
	return nil, errors.ErrUnsupported
}
func (w *boxPlatformInterfaceWrapper) LookupUser(string) (*adapter.PlatformUser, error) {
	return nil, errors.ErrUnsupported
}
func (w *boxPlatformInterfaceWrapper) LookupSFTPServer() (string, error) {
	return "", errors.ErrUnsupported
}
func (w *boxPlatformInterfaceWrapper) ReadSystemSSHHostKey() ([]byte, error) {
	return nil, errors.ErrUnsupported
}
func (w *boxPlatformInterfaceWrapper) TailscaleHostname() string { return "" }
func (w *boxPlatformInterfaceWrapper) UsePlatformBridge() bool   { return false }
func (w *boxPlatformInterfaceWrapper) CreateBridge(adapter.BridgeOptions) (adapter.BridgeSession, error) {
	return nil, errors.ErrUnsupported
}

func (w *boxPlatformInterfaceWrapper) UsePlatformConnectionOwnerFinder() bool { return true }
func (w *boxPlatformInterfaceWrapper) FindConnectionOwner(request *adapter.FindConnectionOwnerRequest) (*adapter.ConnectionOwner, error) {
	var uid int32
	if useProcfs {
		source, err := netip.ParseAddr(request.SourceAddress)
		if err != nil {
			return nil, err
		}
		destination, err := netip.ParseAddr(request.DestinationAddress)
		if err != nil {
			return nil, err
		}
		network := N.NetworkTCP
		if request.IpProtocol == syscall.IPPROTO_UDP {
			network = N.NetworkUDP
		}
		uid = procfs.ResolveSocketByProcSearch(network, netip.AddrPortFrom(source, uint16(request.SourcePort)), netip.AddrPortFrom(destination, uint16(request.DestinationPort)))
		if uid == -1 {
			return nil, E.New("procfs: not found")
		}
	} else {
		var err error
		uid, err = intfBox.FindConnectionOwner(request.IpProtocol, request.SourceAddress, request.SourcePort, request.DestinationAddress, request.DestinationPort)
		if err != nil {
			return nil, err
		}
	}
	owner := &adapter.ConnectionOwner{UserId: uid}
	if name, err := intfBox.PackageNameByUid(uid); err == nil && name != "" {
		owner.AndroidPackageNames = []string{name}
	}
	return owner, nil
}

// 日志

type boxPlatformLogWriterWrapper struct {
	level sblog.Level
}

func (w *boxPlatformLogWriterWrapper) DisableColors() bool { return true }

func (w *boxPlatformLogWriterWrapper) WriteMessage(level uint8, message string) {
	if level > w.level || appLog == nil {
		return
	}
	if !strings.HasSuffix(message, "\n") {
		message += "\n"
	}
	_, _ = appLog.Write([]byte(message))
}
