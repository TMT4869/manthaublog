// Package mq holds the delivery guarantees shared by this service's publishers and consumers.
package mq

import (
	"context"
	"errors"
	"fmt"
	"sync"
	"time"

	amqp "github.com/rabbitmq/amqp091-go"
)

// ErrUnroutable: the broker accepted the message but no queue is bound for it.
var ErrUnroutable = errors.New("unroutable message")

const confirmTimeout = 10 * time.Second

// Confirmed publishes one message at a time and returns only after the broker confirmed it and
// routed it to a queue. Safe for concurrent use. Never share its channel with a consumer.
type Confirmed struct {
	conn *amqp.Connection

	mu      sync.Mutex
	ch      *amqp.Channel
	returns chan amqp.Return
}

func NewConfirmed(conn *amqp.Connection) *Confirmed { return &Confirmed{conn: conn} }

// Publish returns nil only when the message is safely in a queue. On any error it may or may not
// have arrived, so callers publish it again and consumers deduplicate.
func (p *Confirmed) Publish(ctx context.Context, exchange, key string, msg amqp.Publishing) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	if err := p.open(); err != nil {
		return err
	}
	err := p.publish(ctx, exchange, key, msg)
	if err != nil && !errors.Is(err, ErrUnroutable) {
		// Closed by the broker, or a late confirm could be mistaken for the next message's.
		_ = p.ch.Close()
		p.ch = nil
	}
	return err
}

func (p *Confirmed) open() error {
	if p.ch != nil && !p.ch.IsClosed() {
		return nil
	}
	ch, err := p.conn.Channel()
	if err != nil {
		return fmt.Errorf("open publish channel: %w", err)
	}
	if err := ch.Confirm(false); err != nil {
		_ = ch.Close()
		return fmt.Errorf("enable confirms: %w", err)
	}
	p.ch, p.returns = ch, ch.NotifyReturn(make(chan amqp.Return, 1))
	return nil
}

func (p *Confirmed) publish(ctx context.Context, exchange, key string, msg amqp.Publishing) error {
	ctx, cancel := context.WithTimeout(ctx, confirmTimeout)
	defer cancel()
	msg.DeliveryMode = amqp.Persistent
	confirm, err := p.ch.PublishWithDeferredConfirmWithContext(ctx, exchange, key, true, false, msg)
	if err != nil {
		return err
	}
	acked, err := confirm.WaitContext(ctx)
	if err != nil {
		return fmt.Errorf("waiting for confirm: %w", err)
	}
	if !acked {
		return errors.New("broker did not accept the message")
	}
	// The broker sends basic.return before the confirm, so it is already here if there is one.
	select {
	case r := <-p.returns:
		return fmt.Errorf("%w: exchange %q key %q: %s", ErrUnroutable, exchange, key, r.ReplyText)
	default:
		return nil
	}
}
