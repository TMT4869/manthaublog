package consumer

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/smtp"
	"time"

	"notification-service/config"
	"notification-service/mq"

	amqp "github.com/rabbitmq/amqp091-go"
	"go.uber.org/zap"
)

const (
	maxEmailRetries = 3
	queueEmailSend  = "email.send"
	queueNewsletter = "newsletter.send"
)

// Consumer wires queues to handlers. Each queue gets its own AMQP channel; retries and
// dead-letters go through one confirming publisher.
type Consumer struct {
	conn     *amqp.Connection
	pub      *mq.Confirmed
	handlers *Handlers
	cfg      *config.Config
	logger   *zap.Logger
}

func New(conn *amqp.Connection, handlers *Handlers, cfg *config.Config, logger *zap.Logger) *Consumer {
	return &Consumer{conn: conn, pub: mq.NewConfirmed(conn), handlers: handlers, cfg: cfg, logger: logger}
}

// HandlerFunc processes one message body. Return nil to ack, a permanent error to dead-letter,
// any other error to retry later (bounded).
type HandlerFunc func(ctx context.Context, body []byte) error

// Start launches one goroutine per queue.
func (c *Consumer) Start() {
	for _, q := range []struct {
		b      binding
		handle HandlerFunc
	}{
		{qPostSubmitted, c.handlers.PostSubmitted},
		{qPostApproved, c.handlers.PostApproved},
		{qPostRejected, c.handlers.PostRejected},
		{qUserFollowed, c.handlers.UserFollowed},
		{qCommentCreated, c.handlers.CommentCreated},
	} {
		go c.consume(q.b.queue, func(ch *amqp.Channel) error { return declareBinding(ch, q.b) }, q.handle, mq.DefaultMaxRetries)
	}
	go c.consume(queueEmailSend, declarePlain(queueEmailSend), c.emailSend, maxEmailRetries)
	go c.consume(queueNewsletter, declarePlain(queueNewsletter), c.newsletter, maxEmailRetries)
}

func (c *Consumer) consume(queue string, declare func(*amqp.Channel) error, handle HandlerFunc, maxRetries int) {
	ch, err := c.conn.Channel()
	if err != nil {
		c.logger.Fatal("channel open failed", zap.String("queue", queue), zap.Error(err))
	}
	if err := declare(ch); err != nil {
		c.logger.Fatal("topology declare failed", zap.String("queue", queue), zap.Error(err))
	}
	if err := ch.Qos(10, 0, false); err != nil {
		c.logger.Warn("qos failed", zap.Error(err))
	}
	msgs, err := ch.Consume(queue, "", false, false, false, false, nil)
	if err != nil {
		c.logger.Fatal("consume failed", zap.String("queue", queue), zap.Error(err))
	}
	settler := mq.NewSettler(c.pub, maxRetries, c.logger)
	for msg := range msgs {
		trace := traceFields(msg)
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
		err := handle(ctx, msg.Body)
		cancel()
		if err == nil {
			c.logger.Info("event handled", append(trace, zap.String("queue", queue))...)
		}
		settler.Settle(queue, msg, err, isPermanent(err), trace...)
	}
	c.logger.Warn("delivery channel closed", zap.String("queue", queue))
}

// traceFields links log lines to the request that caused the event (docs/14-event-contract.md).
func traceFields(msg amqp.Delivery) []zap.Field {
	var e struct {
		EventID string `json:"eventId"`
		TraceID string `json:"traceId"`
	}
	_ = json.Unmarshal(msg.Body, &e) // malformed bodies are reported by the handler
	return []zap.Field{zap.String("eventId", e.EventID), zap.String("traceId", e.TraceID)}
}

// ---- email ----

func (c *Consumer) sendEmail(to, subject, body string) error {
	auth := smtp.PlainAuth("", c.cfg.SMTPUser, c.cfg.SMTPPassword, c.cfg.SMTPHost)
	msg := fmt.Sprintf("To: %s\r\nSubject: %s\r\n\r\n%s", to, subject, body)
	return smtp.SendMail(c.cfg.SMTPHost+":"+c.cfg.SMTPPort, auth, c.cfg.SMTPUser, []string{to}, []byte(msg))
}

// emailSend sends one transactional email. A crash after sending may send it twice.
func (c *Consumer) emailSend(_ context.Context, body []byte) error {
	var event EmailSendEvent
	if err := json.Unmarshal(body, &event); err != nil {
		return permanent(fmt.Errorf("decode email.send: %w", err))
	}
	if event.To == "" {
		return permanent(errors.New("email.send: missing recipient"))
	}
	return c.sendEmail(event.To, event.Subject, event.Body)
}

// newsletter sends to every subscriber once; a failed recipient is logged, not retried, because a
// retry would send the newsletter to everyone again.
func (c *Consumer) newsletter(_ context.Context, body []byte) error {
	var event NewsletterEvent
	if err := json.Unmarshal(body, &event); err != nil {
		return permanent(fmt.Errorf("decode newsletter.send: %w", err))
	}
	for _, to := range event.Subscribers {
		if err := c.sendEmail(to, event.Subject, event.Body); err != nil {
			c.logger.Error("newsletter send failed", zap.Error(err))
		}
	}
	return nil
}
