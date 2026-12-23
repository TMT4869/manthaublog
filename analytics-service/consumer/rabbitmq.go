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
	EventID    string    `json:"eventId"`
	PostID     string    `json:"postId"`
	AuthorID   string    `json:"authorId"`
	ViewerID   *string   `json:"viewerId"`
	IPHash     *string   `json:"ipHash"`
	Referrer   *string   `json:"referrer"`
	OccurredAt time.Time `json:"occurredAt"`
}

func (e PostViewEvent) complete() bool {
	return e.EventID != "" && e.PostID != "" && e.AuthorID != "" && !e.OccurredAt.IsZero()
}

type Consumer struct {
	ch     *amqp.Channel
	views  *buffer.Views
	logger *zap.Logger
}

func New(ch *amqp.Channel, views *buffer.Views, logger *zap.Logger) *Consumer {
	return &Consumer{ch: ch, views: views, logger: logger}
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
		if err := json.Unmarshal(msg.Body, &event); err != nil || !event.complete() {
			c.logger.Warn("invalid post.view.tracked event", zap.Error(err), zap.ByteString("body", msg.Body))
			msg.Nack(false, false)
			continue
		}

		if err := c.views.Append(buffer.View{
			EventID:  event.EventID,
			PostID:   event.PostID,
			AuthorID: event.AuthorID,
			ViewerID: event.ViewerID,
			IPHash:   event.IPHash,
			Referrer: event.Referrer,
			ViewedAt: event.OccurredAt,
		}); err != nil {
			c.logger.Error("track view failed", zap.Error(err))
			time.Sleep(time.Second) // Redis is down: the broker redelivers at once, do not spin
			msg.Nack(false, true)
			continue
		}

		msg.Ack(false)
	}
}
