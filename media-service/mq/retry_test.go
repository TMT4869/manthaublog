package mq

import (
	"context"
	"errors"
	"testing"
	"time"

	amqp "github.com/rabbitmq/amqp091-go"
	"go.uber.org/zap"
)

type ackRecord struct{ acks, nacks, requeues int }

func (a *ackRecord) Ack(uint64, bool) error { a.acks++; return nil }
func (a *ackRecord) Nack(_ uint64, _ bool, requeue bool) error {
	a.nacks++
	if requeue {
		a.requeues++
	}
	return nil
}
func (a *ackRecord) Reject(_ uint64, requeue bool) error { return a.Nack(0, false, requeue) }

type sent struct {
	exchange, key string
	msg           amqp.Publishing
}

type fakePub struct {
	err  error
	sent []sent
}

func (p *fakePub) Publish(_ context.Context, exchange, key string, msg amqp.Publishing) error {
	if p.err != nil {
		return p.err
	}
	p.sent = append(p.sent, sent{exchange, key, msg})
	return nil
}

func TestSettle(t *testing.T) {
	boom := errors.New("boom")
	cases := []struct {
		name         string
		err          error
		permanent    bool
		headers      amqp.Table
		wantExchange string
		wantKey      string // "" = nothing published
		wantRetry    any
	}{
		{name: "success"},
		{name: "first transient failure", err: boom, wantKey: "q.retry", wantRetry: int32(1)},
		{name: "later transient failure", err: boom, headers: amqp.Table{HeaderRetryCount: int64(2)}, wantKey: "q.retry", wantRetry: int32(3)},
		{name: "retries used up", err: boom, headers: amqp.Table{HeaderRetryCount: int32(5)}, wantExchange: "dlx.exchange", wantKey: "q", wantRetry: int32(5)},
		{name: "permanent", err: boom, permanent: true, wantExchange: "dlx.exchange", wantKey: "q"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			pub, ack := &fakePub{}, &ackRecord{}
			s := NewSettler(pub, DefaultMaxRetries, zap.NewNop())
			s.Pause = func() { t.Fatal("must not pause") }
			s.Settle("q", amqp.Delivery{Acknowledger: ack, MessageId: "m1", Body: []byte("b"), Headers: tc.headers}, tc.err, tc.permanent)

			if ack.acks != 1 || ack.nacks != 0 {
				t.Fatalf("want exactly one ack, got %+v", ack)
			}
			if tc.wantKey == "" {
				if len(pub.sent) != 0 {
					t.Fatalf("unexpected publish %+v", pub.sent)
				}
				return
			}
			if len(pub.sent) != 1 || pub.sent[0].exchange != tc.wantExchange || pub.sent[0].key != tc.wantKey {
				t.Fatalf("published %+v", pub.sent)
			}
			m := pub.sent[0].msg
			if m.Headers[HeaderRetryCount] != tc.wantRetry || m.MessageId != "m1" || string(m.Body) != "b" {
				t.Fatalf("message %+v", m)
			}
			if (m.Expiration != "") != (tc.wantExchange == "") {
				t.Fatalf("only retries expire, got %q", m.Expiration)
			}
		})
	}
}

// Broker refuses the copy: wait, then give the original back instead of losing it or spinning.
func TestSettlePausesAndRequeuesWhenPublishFails(t *testing.T) {
	for _, permanent := range []bool{false, true} {
		pauses, ack := 0, &ackRecord{}
		s := NewSettler(&fakePub{err: errors.New("channel closed")}, DefaultMaxRetries, zap.NewNop())
		s.Pause = func() { pauses++ }
		s.Settle("q", amqp.Delivery{Acknowledger: ack}, errors.New("x"), permanent)
		if pauses != 1 || ack.acks != 0 || ack.requeues != 1 {
			t.Fatalf("pauses=%d %+v", pauses, ack)
		}
	}
}

func TestBackoffIsBounded(t *testing.T) {
	if backoff(1) != 2*time.Second || backoff(5) != 32*time.Second || backoff(9) != 32*time.Second {
		t.Fatal(backoff(1), backoff(5), backoff(9))
	}
}
