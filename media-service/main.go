package main

import (
	"media-service/config"
	"media-service/consumer"
	"media-service/handler"
	"media-service/mq"
	"media-service/processor"
	"media-service/publisher"
	"media-service/router"
	"media-service/storage"

	amqp "github.com/rabbitmq/amqp091-go"
	"go.uber.org/zap"
)

func main() {
	logger, _ := zap.NewProduction()
	defer func() { _ = logger.Sync() }()

	cfg, err := config.Load()
	if err != nil {
		logger.Fatal("invalid configuration", zap.Error(err))
	}

	store, err := storage.NewS3(cfg.S3)
	if err != nil {
		logger.Fatal("S3 storage initialization failed", zap.Error(err))
	}

	conn, err := amqp.Dial(cfg.RabbitMQURL)
	if err != nil {
		logger.Fatal("RabbitMQ connect failed", zap.Error(err))
	}
	defer func(conn *amqp.Connection) {
		err := conn.Close()
		if err != nil {
			logger.Error("RabbitMQ close failed", zap.Error(err))
		}
	}(conn)
	// No in-process reconnect: on broker connection loss exit, so the container restarts
	// (restart: unless-stopped), re-declares its topology and re-subscribes. Unacked
	// messages stay in their queues and are redelivered.
	go func() {
		if amqpErr := <-conn.NotifyClose(make(chan *amqp.Error, 1)); amqpErr != nil {
			logger.Fatal("RabbitMQ connection lost, exiting for restart", zap.Error(amqpErr))
		}
	}()

	consCh, err := conn.Channel()
	if err != nil {
		logger.Fatal("RabbitMQ consumer channel failed", zap.Error(err))
	}
	defer func(consCh *amqp.Channel) {
		err := consCh.Close()
		if err != nil {
			logger.Error("RabbitMQ consumer channel close failed", zap.Error(err))
		}
	}(consCh)

	proc := processor.New(store)
	confirmed := mq.NewConfirmed(conn)
	cons := consumer.New(consCh, confirmed, proc, logger)
	h := handler.New(store, publisher.New(confirmed), logger)

	go cons.ConsumeMediaProcess()

	r := router.Setup(h, cfg.StoragePath)

	logger.Info("media service listening", zap.String("port", cfg.Port))
	if err := r.Run(":" + cfg.Port); err != nil {
		logger.Fatal("server failed", zap.Error(err))
	}
}
