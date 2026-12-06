package yumi_test

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	yumi "github.com/GXUser7/yumi/core-xray"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/infra/conf/serial"
)

func vlessXhttpOutbound(tag string, xhttpSettings map[string]any) map[string]any {
	return map[string]any{
		"tag":      tag,
		"protocol": "vless",
		"settings": map[string]any{
			"vnext": []any{
				map[string]any{
					"address": "203.0.113.10",
					"port":    443,
					"users": []any{
						map[string]any{
							"id":         "11111111-2222-3333-4444-555555555555",
							"encryption": "none",
						},
					},
				},
			},
		},
		"streamSettings": map[string]any{
			"network":  "xhttp",
			"security": "tls",
			"tlsSettings": map[string]any{
				"serverName": "example.com",
			},
			"xhttpSettings": xhttpSettings,
		},
	}
}

func TestXhttpUnsanitizedConfigsRejectedByRealXrayCore(t *testing.T) {
	cases := []struct {
		name         string
		xhttp        map[string]any
		wantErrSubstr string
	}{
		{
			name: "header placement in auto mode (GXUser7/yumi#11)",
			xhttp: map[string]any{
				"path": "/x",
				"host": "cdn.example.com",
				"extra": map[string]any{
					"uplinkDataPlacement": "header",
				},
			},
			wantErrSubstr: "UplinkDataPlacement can be header only in packet-up mode",
		},
		{
			name: "cookie placement in stream-one mode",
			xhttp: map[string]any{
				"path": "/x",
				"mode": "stream-one",
				"extra": map[string]any{
					"uplinkDataPlacement": "cookie",
				},
			},
			wantErrSubstr: "UplinkDataPlacement can be cookie only in packet-up mode",
		},
		{
			name: "header placement in stream-up mode",
			xhttp: map[string]any{
				"path": "/x",
				"mode": "stream-up",
				"extra": map[string]any{
					"uplinkDataPlacement": "header",
				},
			},
			wantErrSubstr: "UplinkDataPlacement can be header only in packet-up mode",
		},
		{
			name: "GET uplinkHTTPMethod outside packet-up",
			xhttp: map[string]any{
				"path": "/x",
				"mode": "stream-up",
				"extra": map[string]any{
					"uplinkHTTPMethod": "GET",
				},
			},
			wantErrSubstr: "uplinkHTTPMethod can be GET only in packet-up mode",
		},
		{
			name: "downloadSettings in stream-one mode",
			xhttp: map[string]any{
				"path": "/x",
				"mode": "stream-one",
				"extra": map[string]any{
					"downloadSettings": map[string]any{
						"address": "dl.example.com",
						"port":    443,
						"network": "xhttp",
					},
				},
			},
			wantErrSubstr: `Can not use "downloadSettings" in "stream-one" mode.`,
		},
		{
			name: "unknown mode",
			xhttp: map[string]any{
				"path": "/x",
				"mode": "bogus-mode",
			},
			wantErrSubstr: "unsupported mode",
		},
		{
			name: "xPaddingBytes zero lower bound",
			xhttp: map[string]any{
				"path": "/x",
				"extra": map[string]any{
					"xPaddingBytes": "0-100",
				},
			},
			wantErrSubstr: "xPaddingBytes cannot be disabled",
		},
		{
			name: "xmux maxConnections and maxConcurrency simultaneously",
			xhttp: map[string]any{
				"path": "/x",
				"extra": map[string]any{
					"xmux": map[string]any{
						"maxConnections": "1-4",
						"maxConcurrency": "16-32",
					},
				},
			},
			wantErrSubstr: "maxConnections cannot be specified together with maxConcurrency",
		},
		{
			name: "sessionIDTable with too small room",
			xhttp: map[string]any{
				"path": "/x",
				"extra": map[string]any{
					"sessionIDTable":  "hex",
					"sessionIDLength": "4-6",
				},
			},
			wantErrSubstr: "sessionIDTable or sessionIDLength is too small",
		},
		{
			name: "negative serverMaxHeaderBytes",
			xhttp: map[string]any{
				"path": "/x",
				"extra": map[string]any{
					"serverMaxHeaderBytes": -1,
				},
			},
			wantErrSubstr: "invalid negative value of maxHeaderBytes",
		},
		{
			name: "wrong JSON type in extra",
			xhttp: map[string]any{
				"path": "/x",
				"extra": map[string]any{
					"noGRPCHeader": "true",
				},
			},
			wantErrSubstr: `Failed to unmarshal "extra".`,
		},
		{
			name: "nested downloadSettings xhttpSettings with header in stream-up",
			xhttp: map[string]any{
				"path": "/x",
				"extra": map[string]any{
					"downloadSettings": map[string]any{
						"address":  "dl.example.com",
						"port":     443,
						"network":  "xhttp",
						"security": "tls",
						"xhttpSettings": map[string]any{
							"host":                "dl.example.com",
							"path":                "/dl",
							"mode":                "stream-up",
							"uplinkDataPlacement": "header",
						},
					},
				},
			},
			wantErrSubstr: "UplinkDataPlacement can be header only in packet-up mode",
		},
		{
			name: "downloadSettings reality with invalid publicKey",
			xhttp: map[string]any{
				"path": "/x",
				"extra": map[string]any{
					"downloadSettings": map[string]any{
						"address":  "dl.example.com",
						"port":     443,
						"network":  "xhttp",
						"security": "reality",
						"realitySettings": map[string]any{
							"serverName":  "dl.example.com",
							"fingerprint": "chrome",
							"publicKey":   "not-32-bytes",
						},
					},
				},
			},
			wantErrSubstr: `invalid "password"`,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			cfgJSON, err := buildProductionShapedConfig(false, []map[string]any{
				vlessXhttpOutbound(yumi.NodeTagPrefix+"bad", tc.xhttp),
			}, true)
			if err != nil {
				t.Fatalf("buildProductionShapedConfig: %v", err)
			}
			_, err = serial.LoadJSONConfig(strings.NewReader(cfgJSON))
			if err == nil {
				t.Fatalf("expected Xray-core to reject %q, but it succeeded", tc.name)
			}
			if !strings.Contains(err.Error(), tc.wantErrSubstr) {
				t.Fatalf("expected error containing %q, got %v", tc.wantErrSubstr, err)
			}
		})
	}
}

func TestXhttpSanitizedConfigsAcceptedByRealXrayCore(t *testing.T) {
	sanitizedOutbounds := []map[string]any{
		// Healthy non-XHTTP primary node (selected server when failover is ON).
		{
			"tag":      yumi.NodeTagPrefix + "selected-primary",
			"protocol": "vless",
			"settings": map[string]any{
				"vnext": []any{
					map[string]any{
						"address": "203.0.113.1",
						"port":    443,
						"users": []any{
							map[string]any{
								"id":         "11111111-2222-3333-4444-555555555555",
								"encryption": "none",
							},
						},
					},
				},
			},
			"streamSettings": map[string]any{
				"security": "tls",
				"tlsSettings": map[string]any{
					"serverName": "primary.example.com",
				},
			},
		},
		// Sanitized auto mode where header placement & GET were dropped (omitting empty extra).
		vlessXhttpOutbound(yumi.NodeTagPrefix+"sanitized-auto", map[string]any{
			"path": "/x",
			"host": "cdn.example.com",
			"headers": map[string]any{
				"X-Outer": "keep",
			},
		}),
		// Sanitized stream-one mode with downloadSettings/header/GET dropped, valid padding kept.
		vlessXhttpOutbound(yumi.NodeTagPrefix+"sanitized-stream-one", map[string]any{
			"path": "/x",
			"host": "cdn.example.com",
			"mode": "stream-one",
			"extra": map[string]any{
				"xPaddingBytes": "100-400",
			},
		}),
		// Sanitized stream-up mode with body placement, valid xmux (maxConnections kept), and sanitized nested downloadSettings.
		vlessXhttpOutbound(yumi.NodeTagPrefix+"sanitized-stream-up", map[string]any{
			"path": "/x",
			"host": "cdn.example.com",
			"mode": "stream-up",
			"extra": map[string]any{
				"uplinkDataPlacement": "body",
				"uplinkHTTPMethod":    "POST",
				"xmux": map[string]any{
					"maxConnections":   "1-4",
					"hMaxRequestTimes": "600-900",
				},
				"downloadSettings": map[string]any{
					"address":  "dl.example.com",
					"port":     443,
					"network":  "xhttp",
					"security": "tls",
					"tlsSettings": map[string]any{
						"serverName":  "dl.example.com",
						"fingerprint": "chrome",
					},
					"xhttpSettings": map[string]any{
						"host": "dl.example.com",
						"path": "/dl",
						"mode": "stream-up",
						"extra": map[string]any{
							"xPaddingBytes": "100-200",
						},
					},
				},
			},
		}),
		// Valid packet-up mode keeping header placement, key, chunk size, GET, sessionIDTable, and maxConnections=0 + maxConcurrency.
		vlessXhttpOutbound(yumi.NodeTagPrefix+"packet-up-header", map[string]any{
			"path": "/p",
			"host": "cdn.example.com",
			"mode": "packet-up",
			"extra": map[string]any{
				"uplinkDataPlacement":  "header",
				"uplinkDataKey":        "X-Data",
				"uplinkChunkSize":      "2048-3072",
				"uplinkHTTPMethod":     "GET",
				"xPaddingBytes":        "100-500",
				"xPaddingObfsMode":     true,
				"xPaddingPlacement":    "cookie",
				"xPaddingMethod":       "tokenish",
				"sessionIDPlacement":   "header",
				"seqPlacement":         "query",
				"sessionIDTable":       "hex",
				"sessionIDLength":      "8-12",
				"serverMaxHeaderBytes": 8192,
				"xmux": map[string]any{
					"maxConnections":   0,
					"maxConcurrency":   "8-16",
					"hKeepAlivePeriod": 60,
				},
			},
		}),
		// Valid packet-up mode keeping cookie placement.
		vlessXhttpOutbound(yumi.NodeTagPrefix+"packet-up-cookie", map[string]any{
			"path": "/p",
			"mode": "packet-up",
			"extra": map[string]any{
				"uplinkDataPlacement": "cookie",
				"uplinkDataKey":       "x_pkt",
				"uplinkChunkSize":     2048,
				"uplinkHTTPMethod":    "GET",
			},
		}),
	}

	cfgJSON, err := buildProductionShapedConfig(false, sanitizedOutbounds, true)
	if err != nil {
		t.Fatalf("buildProductionShapedConfig: %v", err)
	}
	cfg, err := serial.LoadJSONConfig(strings.NewReader(cfgJSON))
	if err != nil {
		t.Fatalf("serial.LoadJSONConfig rejected sanitized failover XHTTP config: %v", err)
	}
	inst, err := core.New(cfg)
	if err != nil {
		t.Fatalf("core.New failed for sanitized failover XHTTP config: %v", err)
	}
	_ = inst.Close()
}

// TestKotlinDumpedXhttpConfigsAcceptedByRealXrayCore validates the exact JSON files generated by
// Kotlin's XrayConfigDumpTest whenever shared/build/xray-configs is present locally.
func TestKotlinDumpedXhttpConfigsAcceptedByRealXrayCore(t *testing.T) {
	dumpDir := filepath.Join("..", "shared", "build", "xray-configs")
	matches, err := filepath.Glob(filepath.Join(dumpDir, "vless-xhttp*.json"))
	if err != nil || len(matches) == 0 {
		t.Skip("shared/build/xray-configs/vless-xhttp*.json not generated; run :shared:testDebugUnitTest --tests '*XrayConfigDumpTest*' first")
	}
	allNodes := filepath.Join(dumpDir, "all-nodes-balanced.json")
	if _, statErr := os.Stat(allNodes); statErr == nil {
		matches = append(matches, allNodes)
	}
	for _, path := range matches {
		path := path
		t.Run(filepath.Base(path), func(t *testing.T) {
			raw, err := os.ReadFile(path)
			if err != nil {
				t.Fatalf("read %s: %v", path, err)
			}
			if _, err := serial.LoadJSONConfig(strings.NewReader(string(raw))); err != nil {
				t.Fatalf("real Xray-core rejected Kotlin-generated %s: %v", filepath.Base(path), err)
			}
		})
	}
}
