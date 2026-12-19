package publisher

import (
	"analytics-service/mq"
	"context"
	"encoding/json"

	amqp "github.com/rabbitmq/amqp091-go"
)

// Contract: exchange "analytics.events" (topic, owned by analytics-service),
// routing key "view.count.updated", camelCase JSON. Consumed by post-service.
const (
	exchange       = "analytics.events"
	keyViewCount   = "view.count.updated"
	queueViewCount = "post-service.view.count.updated"
)

type ViewCountUpdatedEvent struct {
	PostID    string `json:"postId"`
	ViewCount int64  `json:"viewCount"`
}

type Publisher struct {
	pub *mq.Confirmed
}

// New declares the exchange and the queue that must receive the totals, even if post-service has
// not started yet; otherwise every publish would be unroutable.
func New(conn *amqp.Connection) (*Publisher, error) {
	ch, err := conn.Channel()
	if err != nil {
		return nil, err
	}
	defer ch.Close()
	if err := ch.ExchangeDeclare(exchange, "topic", true, false, false, false, nil); err != nil {
		return nil, err
	}
	if _, err := ch.QueueDeclare(queueViewCount, true, false, false, false, nil); err != nil {
		return nil, err
	}
	if err := ch.QueueBind(queueViewCount, keyViewCount, exchange, false, nil); err != nil {
		return nil, err
	}
	return &Publisher{pub: mq.NewConfirmed(conn)}, nil
}

// PublishViewCountUpdated returns nil only after the broker confirmed and routed the total.
func (p *Publisher) PublishViewCountUpdated(ctx context.Context, event ViewCountUpdatedEvent) error {
	body, err := json.Marshal(event)
	if err != nil {
		return err
	}
	return p.pub.Publish(ctx, exchange, keyViewCount, amqp.Publishing{
		ContentType: "application/json",
		Body:        body,
	})
}
