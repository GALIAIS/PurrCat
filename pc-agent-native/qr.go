package main

import (
	"encoding/json"
	"os"
)

// buildPairingJSON returns the exact paste-ready pairing JSON for Galiais mobile app,
// automatically adapting to relay / public / lan / usb + TLS fingerprint modes.
func buildPairingJSON(cfg *AgentConfig, tlsFP string) string {
	host, _ := os.Hostname()
	nets := collectNetworks()
	lanIP := "127.0.0.1"
	mac := ""
	if len(nets) > 0 {
		lanIP = nets[0].Address
		mac = nets[0].MAC
	}

	m := map[string]any{
		"action":          "add",
		"id":              sanitizeHostID(host),
		"pairId":          cfg.PairID,
		"name":            host,
		"port":            cfg.Port,
		"permissionLevel": cfg.PermissionLevel,
		"token":           cfg.Token,
		"mac":             mac,
	}
	if cfg.RelayURL != "" {
		m["transport"] = "relay"
		m["relayUrl"] = cfg.RelayURL
		if cfg.RelaySecret != "" {
			m["relaySecret"] = cfg.RelaySecret
		}
	} else if cfg.Host == "127.0.0.1" || cfg.Host == "localhost" {
		m["transport"] = "usb"
		m["address"] = "127.0.0.1"
	} else {
		m["transport"] = "lan"
		m["address"] = lanIP
	}
	if cfg.TLS && cfg.RelayURL == "" {
		m["tls"] = true
		if tlsFP != "" {
			m["tlsFingerprint"] = tlsFP
		}
	}
	b, _ := json.Marshal(m)
	return string(b)
}
