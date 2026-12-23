package config

import (
	"os"
	"strings"

	"github.com/joho/godotenv"
)

type Config struct {
	Port                   string
	JWKSURI                string
	RedisAddr              string
	AuthServiceURL         string
	UserServiceURL         string
	PostServiceURL         string
	SearchServiceURL       string
	NotificationServiceURL string
	AnalyticsServiceURL    string
	MediaServiceURL        string
	// TrustedProxies are the addresses (IP or CIDR) whose X-Forwarded-For header is believed.
	TrustedProxies []string
}

// Loopback and private networks: the frontend server and a reverse proxy on the same host or network.
const defaultTrustedProxies = "127.0.0.0/8,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,fc00::/7"

func Load() *Config {
	_ = godotenv.Load(".env.local")
	return &Config{
		Port:                   getEnv("PORT", "8080"),
		JWKSURI:                getEnv("JWT_JWKS_URI", "http://localhost:8081/.well-known/jwks.json"),
		RedisAddr:              getEnv("REDIS_ADDR", "localhost:6379"),
		AuthServiceURL:         getEnv("AUTH_SERVICE_URL", "http://localhost:8081"),
		UserServiceURL:         getEnv("USER_SERVICE_URL", "http://localhost:8082"),
		PostServiceURL:         getEnv("POST_SERVICE_URL", "http://localhost:8083"),
		SearchServiceURL:       getEnv("SEARCH_SERVICE_URL", "http://localhost:8085"),
		NotificationServiceURL: getEnv("NOTIFICATION_SERVICE_URL", "http://localhost:8086"),
		AnalyticsServiceURL:    getEnv("ANALYTICS_SERVICE_URL", "http://localhost:8087"),
		MediaServiceURL:        getEnv("MEDIA_SERVICE_URL", "http://localhost:8088"),
		TrustedProxies:         splitList(getEnv("TRUSTED_PROXIES", defaultTrustedProxies)),
	}
}

func splitList(value string) []string {
	var items []string
	for item := range strings.SplitSeq(value, ",") {
		if item = strings.TrimSpace(item); item != "" {
			items = append(items, item)
		}
	}
	return items
}

func getEnv(key, defaultVal string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return defaultVal
}
