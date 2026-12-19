package consumer

import (
	"analytics-service/buffer"
	"encoding/json"
	"time"

	amqp "github.com/rabbitmq/amqp091-go"
	"go.uber.org/zap"
)

// Contract (docs/14-event-contract.md): exchange "post.view.tracked" (topic, owned by
// post-service), routing key "post.view.tracked", camelCase JSON.
const (
	postViewTrackedExchange = "post.view.tracked"
	postViewTrackedQueue    = "analytics.post-view-tracked"
)

type PostViewEvent struct {
	PostID   string  `json:"postId"`
	ViewerID *string `json:"viewerId"`
	IPHash   *string `json:"ipHash"`
	Referrer *string `json:"referrer"`
}

type Consumer struct {
	ch        *amqp.Channel
	viewBuf   *buffer.ViewBuffer
	detailBuf *buffer.DetailBuffer
	logger    *zap.Logger
}

func New(ch *amqp.Channel, viewBuf *buffer.ViewBuffer, detailBuf *buffer.DetailBuffer, logger *zap.Logger) *Consumer {
	return &Consumer{ch: ch, viewBuf: viewBuf, detailBuf: detailBuf, logger: logger}
}

func (c *Consumer) ConsumePostViewTracked() {
	// Declared with the same arguments as post-service so either side may start first.
	if err := c.ch.ExchangeDeclare(postViewTrackedExchange, "topic", true, false, false, false, nil); err != nil {
		c.logger.Fatal("exchange declare failed", zap.Error(err))
	}

	q, err := c.ch.QueueDeclare(postViewTrackedQueue, true, false, false, false, nil)
	if err != nil {
		c.logger.Fatal("queue declare failed", zap.Error(err))
	}

	if err := c.ch.QueueBind(q.Name, "#", postViewTrackedExchange, false, nil); err != nil {
		c.logger.Fatal("queue bind failed", zap.Error(err))
	}

	msgs, err := c.ch.Consume(q.Name, "", false, false, false, false, nil)
	if err != nil {
		c.logger.Fatal("consume failed", zap.Error(err))
	}

	for msg := range msgs {
		var event PostViewEvent
		if err := json.Unmarshal(msg.Body, &event); err != nil || event.PostID == "" {
			c.logger.Warn("invalid post.view.tracked event", zap.Error(err), zap.ByteString("body", msg.Body))
			msg.Nack(false, false)
			continue
		}

		date := time.Now().Format("2006-01-02")
		if err := c.viewBuf.Track(event.PostID, date); err != nil {
			c.logger.Error("track view failed", zap.Error(err))
			time.Sleep(time.Second) // Redis is down: the broker redelivers at once, do not spin
			msg.Nack(false, true)
			continue
		}

		c.detailBuf.Append(buffer.ViewDetail{
			PostID:   event.PostID,
			ViewerID: event.ViewerID,
			IPHash:   event.IPHash,
			Referrer: event.Referrer,
			ViewedAt: time.Now(),
		})

		msg.Ack(false)
	}
}
