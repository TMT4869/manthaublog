package config

import (
	"os"

	"github.com/joho/godotenv"
)

type Config struct {
	InternalAPIToken string // shared secret for service-to-service calls
	Port             string
	DatabaseURL      string
	RedisAddr        string
	RedisPassword    string
	RabbitMQURL      string
}

func Load() *Config {
	_ = godotenv.Load(".env.local")
	return &Config{
		InternalAPIToken: getEnv("INTERNAL_API_TOKEN", ""),
		Port:             getEnv("SERVER_PORT", "8087"),
		DatabaseURL:      getEnv("DATABASE_URL", "postgres://postgres:secret@postgres:5432/analytics_db"),
		RedisAddr:        getEnv("REDIS_HOST", "redis") + ":" + getEnv("REDIS_PORT", "6379"),
		RedisPassword:    getEnv("REDIS_PASSWORD", ""),
		RabbitMQURL:      buildRabbitMQURL(),
	}
}

func buildRabbitMQURL() string {
	user := getEnv("RABBITMQ_USERNAME", "admin")
	pass := getEnv("RABBITMQ_PASSWORD", "secret")
	host := getEnv("RABBITMQ_HOST", "rabbitmq")
	port := getEnv("RABBITMQ_PORT", "5672")
	return "amqp://" + user + ":" + pass + "@" + host + ":" + port + "/"
}

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}
