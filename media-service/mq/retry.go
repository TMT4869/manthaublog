package mq

import (
	"context"
	"strconv"
	"strings"
	"time"

	amqp "github.com/rabbitmq/amqp091-go"
	"go.uber.org/zap"
)

const (
	dlxExchange = "dlx.exchange"
	dlqQueue    = "dlq.messages"

	// HeaderRetryCount counts the delayed retries a message already had.
	HeaderRetryCount    = "x-retry-count"
	headerOriginalQueue = "x-original-queue"
	headerError         = "x-error"

	// DefaultMaxRetries: attempts after the first one, roughly one minute in total.
	DefaultMaxRetries = 5
)

// RetryQueue holds messages of queue until their delay expires; the broker then moves them back.
func RetryQueue(queue string) string { return queue + ".retry" }

// DeclareRetry declares the retry queue of queue and the dead-letter target.
func DeclareRetry(ch *amqp.Channel, queue string) error {
	if err := ch.ExchangeDeclare(dlxExchange, "fanout", true, false, false, false, nil); err != nil {
		return err
	}
	if _, err := ch.QueueDeclare(dlqQueue, true, false, false, false, nil); err != nil {
		return err
	}
	if err := ch.QueueBind(dlqQueue, "", dlxExchange, false, nil); err != nil {
		return err
	}
	_, err := ch.QueueDeclare(RetryQueue(queue), true, false, false, false, amqp.Table{
		"x-dead-letter-exchange":    "", // default exchange: straight back to the work queue
		"x-dead-letter-routing-key": queue,
	})
	return err
}

// Publisher is implemented by *Confirmed.
type Publisher interface {
	Publish(ctx context.Context, exchange, key string, msg amqp.Publishing) error
}

// Settler finishes every delivery exactly once. The original is acked only after its copy is
// confirmed in the retry queue or the DLQ, so no step can lose the message. A crash in between
// leaves both; handlers are idempotent.
type Settler struct {
	Pub        Publisher
	MaxRetries int
	Delay      func(attempt int) time.Duration
	// Pause is the wait before giving a message back when the broker refuses the copy.
	Pause  func()
	Logger *zap.Logger
}

func NewSettler(pub Publisher, maxRetries int, logger *zap.Logger) *Settler {
	return &Settler{
		Pub:        pub,
		MaxRetries: maxRetries,
		Delay:      backoff,
		Pause:      func() { time.Sleep(5 * time.Second) },
		Logger:     logger,
	}
}

// 2s, 4s, 8s, 16s, 32s. Within one queue a shorter delay waits behind a longer one, at most 32s.
func backoff(attempt int) time.Duration {
	return min(time.Second<<attempt, 32*time.Second)
}

// Settle acks on success, schedules a delayed retry on a transient error, and dead-letters on a
// permanent error or when the retries are used up.
func (s *Settler) Settle(queue string, msg amqp.Delivery, err error, permanent bool, fields ...zap.Field) {
	if err == nil {
		_ = msg.Ack(false)
		return
	}
	attempt := retryCount(msg.Headers) + 1
	fields = append(fields, zap.String("queue", queue), zap.Int("attempt", attempt), zap.Error(err))

	out := copyOf(msg)
	exchange, key := "", RetryQueue(queue)
	if permanent || attempt > s.MaxRetries {
		exchange, key = dlxExchange, queue
		out.Headers[headerOriginalQueue] = queue
		out.Headers[headerError] = truncate(err.Error(), 500)
		s.Logger.Error("message failed for good, dead-lettering", append(fields, zap.Bool("permanent", permanent))...)
	} else {
		delay := s.Delay(attempt)
		out.Headers[HeaderRetryCount] = int32(attempt)
		out.Expiration = strconv.FormatInt(delay.Milliseconds(), 10)
		s.Logger.Warn("message failed, retrying later", append(fields, zap.Duration("delay", delay))...)
	}

	if pubErr := s.Pub.Publish(context.Background(), exchange, key, out); pubErr != nil {
		s.Logger.Error("could not hand the message over, giving it back to the broker",
			append(fields, zap.NamedError("publish_error", pubErr))...)
		s.Pause() // the broker redelivers at once; do not spin while it is in trouble
		_ = msg.Nack(false, true)
		return
	}
	_ = msg.Ack(false)
}

func copyOf(msg amqp.Delivery) amqp.Publishing {
	headers := amqp.Table{}
	for k, v := range msg.Headers {
		// x-death and friends are the broker's own bookkeeping of the previous round.
		if !strings.HasPrefix(k, "x-death") && !strings.HasPrefix(k, "x-first-death") && !strings.HasPrefix(k, "x-last-death") {
			headers[k] = v
		}
	}
	return amqp.Publishing{
		Headers:         headers,
		ContentType:     msg.ContentType,
		ContentEncoding: msg.ContentEncoding,
		MessageId:       msg.MessageId,
		Type:            msg.Type,
		Timestamp:       msg.Timestamp,
		Body:            msg.Body,
	}
}

func retryCount(h amqp.Table) int {
	switch v := h[HeaderRetryCount].(type) {
	case int:
		return v
	case int8:
		return int(v)
	case int16:
		return int(v)
	case int32:
		return int(v)
	case int64:
		return int(v)
	case uint8:
		return int(v)
	case uint16:
		return int(v)
	case uint32:
		return int(v)
	default:
		return 0
	}
}

func truncate(s string, n int) string {
	if len(s) <= n {
		return s
	}
	return strings.ToValidUTF8(s[:n], "")
}
