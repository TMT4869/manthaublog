package config

import (
	"fmt"
	"os"
	"time"

	"media-service/storage"

	"github.com/joho/godotenv"
)

type Config struct {
	Port        string
	StoragePath string // used by LocalStorage fallback + static file route
	RabbitMQURL string

	S3 storage.S3Config
}

func Load() (*Config, error) {
	_ = godotenv.Load(".env.local")
	timeout, err := time.ParseDuration(getEnv("S3_TIMEOUT", "30s"))
	if err != nil {
		return nil, fmt.Errorf("S3_TIMEOUT: %w", err)
	}
	s3cfg := storage.S3Config{
		ClientConfig: storage.ClientConfig{
			Endpoint:  getEnv("S3_ENDPOINT", "http://rustfs:9000"),
			Region:    getEnv("S3_REGION", "us-east-1"),
			AccessKey: os.Getenv("S3_ACCESS_KEY"),
			SecretKey: os.Getenv("S3_SECRET_KEY"),
		},
		Bucket:        getEnv("S3_BUCKET", "media"),
		PublicBaseURL: getEnv("MEDIA_PUBLIC_BASE_URL", "http://localhost:9000/media"),
		Timeout:       timeout,
	}
	if err := s3cfg.Validate(); err != nil {
		return nil, err
	}
	return &Config{
		Port:        getEnv("SERVER_PORT", "8088"),
		StoragePath: getEnv("STORAGE_PATH", "/app/storage"),
		RabbitMQURL: buildRabbitMQURL(),

		S3: s3cfg,
	}, nil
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
