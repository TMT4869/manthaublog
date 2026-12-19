package consumer

import (
	"notification-service/mq"

	amqp "github.com/rabbitmq/amqp091-go"
)

// Topology per docs/14-event-contract.md and ops/rabbitmq/definitions.json. Producers own their
// exchanges; we declare them too (same arguments as the producers) so bindings succeed whichever
// service starts first. Queues are owned by this service and named notification.<event>.
const dlxExchange = "dlx.exchange"

type binding struct {
	queue      string
	exchange   string
	routingKey string
}

var (
	qPostSubmitted  = binding{"notification.post.submitted", "post.submitted", "#"}
	qPostApproved   = binding{"notification.post.approved", "post.approved", "#"}
	qPostRejected   = binding{"notification.post.rejected", "post.rejected", "#"}
	qUserFollowed   = binding{"notification.user.followed", "user.exchange", "user.followed"}
	qCommentCreated = binding{"notification.comment.created", "comment.created", "#"}
)

func declareBinding(ch *amqp.Channel, b binding) error {
	if err := mq.DeclareRetry(ch, b.queue); err != nil {
		return err
	}
	if err := ch.ExchangeDeclare(b.exchange, "topic", true, false, false, false, nil); err != nil {
		return err
	}
	if _, err := ch.QueueDeclare(b.queue, true, false, false, false,
		amqp.Table{"x-dead-letter-exchange": dlxExchange}); err != nil {
		return err
	}
	return ch.QueueBind(b.queue, b.routingKey, b.exchange, false, nil)
}

// declarePlain is for queues addressed by name. They exist without arguments on running brokers,
// and arguments of an existing queue cannot change, so dead-lettering is left to the Settler.
func declarePlain(queue string) func(*amqp.Channel) error {
	return func(ch *amqp.Channel) error {
		if err := mq.DeclareRetry(ch, queue); err != nil {
			return err
		}
		_, err := ch.QueueDeclare(queue, true, false, false, false, nil)
		return err
	}
}
