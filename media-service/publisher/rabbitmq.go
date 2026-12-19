package publisher

import (
	"context"
	"encoding/json"

	"media-service/mq"

	amqp "github.com/rabbitmq/amqp091-go"
)

const QueueMediaProcess = "media.process"

type MediaProcessEvent struct {
	UserID   string `json:"userId"`
	Filename string `json:"filename"`
	TraceID  string `json:"traceId,omitempty"`
}

// DeclareQueues declares the job queue with its retry queue and the DLQ. media.process itself
// exists without arguments on running brokers, so it must keep being declared without any.
func DeclareQueues(ch *amqp.Channel) error {
	if err := mq.DeclareRetry(ch, QueueMediaProcess); err != nil {
		return err
	}
	_, err := ch.QueueDeclare(QueueMediaProcess, true, false, false, false, nil)
	return err
}

type Publisher struct {
	pub mq.Publisher
}

func New(pub mq.Publisher) *Publisher { return &Publisher{pub: pub} }

// PublishMediaProcess returns nil once the job is safely queued.
func (p *Publisher) PublishMediaProcess(event MediaProcessEvent) error {
	body, err := json.Marshal(event)
	if err != nil {
		return err
	}
	return p.pub.Publish(context.Background(), "", QueueMediaProcess, amqp.Publishing{
		ContentType: "application/json",
		Body:        body,
	})
}
