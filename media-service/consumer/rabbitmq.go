package consumer

import (
	"encoding/json"
	"errors"

	"media-service/mq"
	"media-service/processor"
	"media-service/publisher"

	amqp "github.com/rabbitmq/amqp091-go"
	"go.uber.org/zap"
)

// Processor turns an original into its variants.
type Processor interface {
	Process(userID, filename string) error
}

type Consumer struct {
	ch        *amqp.Channel
	processor Processor
	settler   *mq.Settler
	logger    *zap.Logger
}

func New(ch *amqp.Channel, pub mq.Publisher, proc Processor, logger *zap.Logger) *Consumer {
	if err := publisher.DeclareQueues(ch); err != nil {
		logger.Fatal("media.process queue declare failed", zap.Error(err))
	}
	// One image at a time; do not hold back jobs another worker could take.
	if err := ch.Qos(1, 0, false); err != nil {
		logger.Warn("qos failed", zap.Error(err))
	}
	return &Consumer{
		ch:        ch,
		processor: proc,
		settler:   mq.NewSettler(pub, mq.DefaultMaxRetries, logger),
		logger:    logger,
	}
}

func (c *Consumer) ConsumeMediaProcess() {
	msgs, err := c.ch.Consume(publisher.QueueMediaProcess, "", false, false, false, false, nil)
	if err != nil {
		c.logger.Fatal("media.process consume failed", zap.Error(err))
	}
	for msg := range msgs {
		c.handle(msg)
	}
}

// handle finishes every delivery with exactly one Ack or Nack (see mq.Settler):
//   - success, or the original was deleted: ack;
//   - malformed event or undecodable image: dead-letter;
//   - transient error: delayed retry, dead-letter once the retries are used up.
func (c *Consumer) handle(msg amqp.Delivery) {
	var event publisher.MediaProcessEvent
	if err := json.Unmarshal(msg.Body, &event); err != nil || event.UserID == "" || event.Filename == "" {
		c.settler.Settle(publisher.QueueMediaProcess, msg, errors.Join(errors.New("invalid media.process event"), err), true)
		return
	}
	fields := []zap.Field{zap.String("userID", event.UserID), zap.String("filename", event.Filename),
		zap.String("traceId", event.TraceID)}

	err := c.processor.Process(event.UserID, event.Filename)
	if errors.Is(err, processor.ErrSourceGone) {
		c.logger.Info("original deleted, media.process job finished", fields...)
		err = nil
	}
	c.settler.Settle(publisher.QueueMediaProcess, msg, err, errors.Is(err, processor.ErrUndecodable), fields...)
}
