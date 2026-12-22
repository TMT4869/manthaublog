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
	AuthServiceURL   string // source of admin ids (auth owns roles)
	UserServiceURL   string // source of follower ids and display names
	PostServiceURL   string // post lookup for comment notifications
	SMTPHost         string
	SMTPPort         string
	SMTPUser         string
	SMTPPassword     string
}

func Load() *Config {
	_ = godotenv.Load(".env.local")
	return &Config{
		InternalAPIToken: getEnv("INTERNAL_API_TOKEN", ""),
		Port:             getEnv("SERVER_PORT", "8086"),
		DatabaseURL:      getEnv("DATABASE_URL", "mongodb://mongo:27017"),
		RedisAddr:        getEnv("REDIS_HOST", "redis") + ":" + getEnv("REDIS_PORT", "6379"),
		RedisPassword:    getEnv("REDIS_PASSWORD", ""),
		RabbitMQURL:      buildRabbitMQURL(),
		AuthServiceURL:   getEnv("AUTH_SERVICE_URL", "http://auth-service:8081"),
		UserServiceURL:   getEnv("USER_SERVICE_URL", "http://user-service:8082"),
		PostServiceURL:   getEnv("POST_SERVICE_URL", "http://post-service:8083"),
		SMTPHost:         getEnv("SMTP_HOST", "smtp.gmail.com"),
		SMTPPort:         getEnv("SMTP_PORT", "587"),
		SMTPUser:         getEnv("SMTP_USER", ""),
		SMTPPassword:     getEnv("SMTP_PASSWORD", ""),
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
