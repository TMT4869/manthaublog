package main

import (
	"analytics-service/buffer"
	"analytics-service/config"
	"analytics-service/consumer"
	"analytics-service/db"
	"analytics-service/handler"
	"analytics-service/publisher"
	"analytics-service/scheduler"
	"context"
	"errors"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/jackc/pgx/v5/pgxpool"
	amqp "github.com/rabbitmq/amqp091-go"
	"github.com/redis/go-redis/v9"
	"go.uber.org/zap"
)

func main() {
	logger, _ := zap.NewProduction()
	defer func(logger *zap.Logger) {
		err := logger.Sync()
		if err != nil {
			logger.Error("logger sync failed", zap.Error(err))
		}
	}(logger)

	cfg := config.Load()

	if err := db.RunMigrations(cfg.DatabaseURL); err != nil {
		logger.Fatal("migrate failed", zap.Error(err))
	}

	pool, err := pgxpool.New(context.Background(), cfg.DatabaseURL)
	if err != nil {
		logger.Fatal("postgres connect failed", zap.Error(err))
	}
	defer pool.Close()

	store := db.New(pool)

	rdb := redis.NewClient(&redis.Options{
		Addr:     cfg.RedisAddr,
		Password: cfg.RedisPassword,
	})

	conn, err := amqp.Dial(cfg.RabbitMQURL)
	if err != nil {
		logger.Fatal("RabbitMQ connect failed", zap.Error(err))
	}
	defer func(conn *amqp.Connection) {
		err := conn.Close()
		if err != nil {
			logger.Error("RabbitMQ connection close failed", zap.Error(err))
		}
	}(conn)

	ch, err := conn.Channel()
	if err != nil {
		logger.Fatal("RabbitMQ channel failed", zap.Error(err))
	}
	defer func(ch *amqp.Channel) {
		err := ch.Close()
		if err != nil {
			logger.Error("RabbitMQ channel close failed", zap.Error(err))
		}
	}(ch)

	batches := buffer.NewBatches(rdb)

	pub, err := publisher.New(conn)
	if err != nil {
		logger.Fatal("RabbitMQ topology declare failed", zap.Error(err))
	}
	c := consumer.New(ch, buffer.NewViews(rdb), logger)
	go c.ConsumePostViewTracked()

	s := scheduler.New(batches, store, pub, logger)
	s.Start()

	hdl := handler.New(store, logger)

	r := gin.New()
	r.Use(gin.Recovery())

	r.POST("/api/analytics/read-time", hdl.TrackReadTime)

	// Public: totals only, never who read what.
	r.GET("/api/analytics/authors/ranking", hdl.GetAuthorRanking)
	r.GET("/api/analytics/authors/:id/stats", hdl.GetAuthorStats)

	auth := r.Group("/api/analytics", handler.RequireUserID())
	auth.GET("/posts/:id/stats", hdl.GetStats)
	auth.GET("/posts/:id/daily", hdl.GetDailyStats)

	// Internal (not routed by the gateway): how far view totals lag behind.
	r.GET("/internal/view-sync", handler.RequireInternalToken(cfg.InternalAPIToken), handler.ViewSync(batches))

	srv := &http.Server{Addr: ":" + cfg.Port, Handler: r}
	stopCtx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	go func() {
		logger.Info("analytics service listening", zap.String("port", cfg.Port))
		if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			logger.Fatal("server failed", zap.Error(err))
		}
	}()

	// No in-process reconnect: on broker connection loss run the normal graceful shutdown
	// (final flush) and exit non-zero so the container restarts and re-subscribes.
	amqpLost := conn.NotifyClose(make(chan *amqp.Error, 1))
	exitCode := 0
	select {
	case <-stopCtx.Done():
		logger.Info("shutting down")
	case amqpErr := <-amqpLost:
		logger.Error("RabbitMQ connection lost, shutting down for restart", zap.Error(amqpErr))
		exitCode = 1
	}

	shutdownCtx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	if err := srv.Shutdown(shutdownCtx); err != nil {
		logger.Error("http shutdown failed", zap.Error(err))
	}
	// Final flush of the current batch. Anything not applied stays in Redis for the next start.
	s.Stop(shutdownCtx)
	if exitCode != 0 {
		os.Exit(exitCode)
	}
}
