package libcore

import (
	"fmt"
	"strings"

	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
)

// Preserve NekoBox's asset-backed rule sets with upstream inline rule-set options.
func loadLegacyRuleSets(route *option.RouteOptions) error {
	if route == nil {
		return nil
	}
	for index := range route.RuleSet {
		set := &route.RuleSet[index]
		if set.Type != C.RuleSetTypeLocal {
			continue
		}
		kind, name, _ := strings.Cut(set.LocalOptions.Path, ":")
		var rules []option.HeadlessRule
		var err error
		switch kind {
		case "geoip":
			rules, err = loadGeoIPRules(name)
		case "geosite":
			rules, err = loadGeoSiteRules(name)
		default:
			continue
		}
		if err != nil {
			return fmt.Errorf("rule set %q: %w", set.Tag, err)
		}
		set.Type = C.RuleSetTypeInline
		set.InlineOptions.Rules = rules
	}
	return nil
}
