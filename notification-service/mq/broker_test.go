package mq

import (
	"context"
	"errors"
	"os"
	"testing"
	"time"

	amqp "github.com/rabbitmq/amqp091-go"
	"go.uber.org/zap"
)

// Against a real broker: go test ./mq with TEST_RABBITMQ_URL=amqp://... (a throwaway one).
func dial(t *testing.T) (*amqp.Connection, *amqp.Channel) {
	t.Helper()
	url := os.Getenv("TEST_RABBITMQ_URL")
	if url == "" {
		t.Skip("TEST_RABBITMQ_URL not set")
	}
	conn, err := amqp.Dial(url)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Close() })
	ch, err := conn.Channel()
	if err != nil {
		t.Fatal(err)
	}
	return conn, ch
}

func TestConfirmedReportsUnroutableAndMissingExchangeAndRecovers(t *testing.T) {
	conn, ch := dial(t)
	p := NewConfirmed(conn)
	ctx := context.Background()
	if err := p.Publish(ctx, "", "no-such-queue", amqp.Publishing{}); !errors.Is(err, ErrUnroutable) {
		t.Fatalf("got %v", err)
	}
	if err := p.Publish(ctx, "no-such-exchange", "k", amqp.Publishing{}); err == nil {
		t.Fatal("want error")
	}
	q, err := ch.QueueDeclare("", false, true, true, false, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := p.Publish(ctx, "", q.Name, amqp.Publishing{Body: []byte("x")}); err != nil {
		t.Fatalf("after the broker closed the channel: %v", err)
	}
}

// Fails every time: delayed retries with a growing count, then the DLQ, and nothing is left over.
func TestRetryCycleEndsInDLQ(t *testing.T) {
	conn, ch := dial(t)
	const queue = "test.retry-cycle"
	if err := DeclareRetry(ch, queue); err != nil {
		t.Fatal(err)
	}
	if _, err := ch.QueueDeclare(queue, true, false, false, false, nil); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		_, _ = ch.QueueDelete(queue, false, false, false)
		_, _ = ch.QueueDelete(RetryQueue(queue), false, false, false)
	})
	_, _ = ch.QueuePurge(dlqQueue, false)

	p := NewConfirmed(conn)
	s := NewSettler(p, 3, zap.NewNop())
	s.Delay = func(int) time.Duration { return 300 * time.Millisecond }
	msgs, err := ch.Consume(queue, "", false, false, false, false, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := p.Publish(context.Background(), "", queue, amqp.Publishing{MessageId: "m1", Body: []byte("b")}); err != nil {
		t.Fatal(err)
	}
	last := time.Now()
	for attempt := 0; attempt <= 3; attempt++ {
		select {
		case m := <-msgs:
			if retryCount(m.Headers) != attempt || m.MessageId != "m1" {
				t.Fatalf("attempt %d: %+v", attempt, m.Headers)
			}
			if attempt > 0 && time.Since(last) < 250*time.Millisecond {
				t.Fatalf("retry %d came back after only %v", attempt, time.Since(last))
			}
			last = time.Now()
			s.Settle(queue, m, errors.New("still down"), false)
		case <-time.After(5 * time.Second):
			t.Fatalf("attempt %d never arrived", attempt)
		}
	}
	dead, ok, err := ch.Get(dlqQueue, true)
	if err != nil || !ok || dead.MessageId != "m1" || dead.Headers[headerOriginalQueue] != queue || dead.Headers[headerError] != "still down" {
		t.Fatalf("dlq: ok=%v err=%v %+v", ok, err, dead.Headers)
	}
	select {
	case m := <-msgs:
		t.Fatalf("unexpected extra delivery %+v", m.Headers)
	case <-time.After(time.Second):
	}
}
