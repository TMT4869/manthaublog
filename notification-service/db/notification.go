package db

import (
	"context"
	"encoding/json"
	"time"

	"go.mongodb.org/mongo-driver/v2/bson"
	"go.mongodb.org/mongo-driver/v2/mongo"
	"go.mongodb.org/mongo-driver/v2/mongo/options"
)

type Notification struct {
	ID string `json:"id,omitempty"`
	// EventID is the source event's id. Together with UserID and Type it identifies a notification,
	// so redelivered events never create a second copy for the same recipient.
	EventID   string    `json:"-"`
	UserID    string    `json:"userId"`
	Type      string    `json:"type"`
	Title     string    `json:"title"`
	Body      string    `json:"body,omitempty"`
	Link      string    `json:"link,omitempty"`
	IsRead    bool      `json:"isRead"`
	CreatedAt time.Time `json:"createdAt,omitempty"`
}

func (n Notification) ToJSON() string {
	b, _ := json.Marshal(n)
	return string(b)
}

type Storer interface {
	// Insert stores notifications idempotently and returns only the ones that were new.
	Insert(ctx context.Context, notifications []Notification) ([]Notification, error)
	List(ctx context.Context, userID string, limit, offset int) ([]Notification, error)
	MarkRead(ctx context.Context, id, userID string) error
	MarkAllRead(ctx context.Context, userID string) error
}

type Store struct {
	col *mongo.Collection
}

func New(col *mongo.Collection) *Store {
	return &Store{col: col}
}

func (s *Store) Migrate(ctx context.Context) error {
	_, err := s.col.Indexes().CreateMany(ctx, []mongo.IndexModel{
		{
			Keys: bson.D{
				{Key: "user_id", Value: 1},
				{Key: "is_read", Value: 1},
				{Key: "created_at", Value: -1},
			},
		},
		{
			// Dedupe per (event, recipient, type). Partial: documents written before event_id existed are exempt.
			Keys: bson.D{
				{Key: "event_id", Value: 1},
				{Key: "user_id", Value: 1},
				{Key: "type", Value: 1},
			},
			Options: options.Index().
				SetName("uniq_event_user_type").
				SetUnique(true).
				SetPartialFilterExpression(bson.M{"event_id": bson.M{"$exists": true}}),
		},
	})
	return err
}

type notifDoc struct {
	ID        bson.ObjectID `bson:"_id,omitempty"`
	EventID   string        `bson:"event_id,omitempty"`
	UserID    string        `bson:"user_id"`
	Type      string        `bson:"type"`
	Title     string        `bson:"title"`
	Body      string        `bson:"body"`
	Link      string        `bson:"link"`
	IsRead    bool          `bson:"is_read"`
	CreatedAt time.Time     `bson:"created_at"`
}

func (d notifDoc) toNotification() Notification {
	return Notification{
		ID:        d.ID.Hex(),
		EventID:   d.EventID,
		UserID:    d.UserID,
		Type:      d.Type,
		Title:     d.Title,
		Body:      d.Body,
		Link:      d.Link,
		IsRead:    d.IsRead,
		CreatedAt: d.CreatedAt,
	}
}

func (s *Store) Insert(ctx context.Context, notifications []Notification) ([]Notification, error) {
	if len(notifications) == 0 {
		return nil, nil
	}
	now := time.Now().UTC()
	models := make([]mongo.WriteModel, len(notifications))
	for i, n := range notifications {
		models[i] = mongo.NewUpdateOneModel().
			SetFilter(bson.M{"event_id": n.EventID, "user_id": n.UserID, "type": n.Type}).
			SetUpdate(bson.M{"$setOnInsert": notifDoc{
				EventID:   n.EventID,
				UserID:    n.UserID,
				Type:      n.Type,
				Title:     n.Title,
				Body:      n.Body,
				Link:      n.Link,
				IsRead:    false,
				CreatedAt: now,
			}}).
			SetUpsert(true)
	}
	res, err := s.col.BulkWrite(ctx, models, options.BulkWrite().SetOrdered(false))
	if err != nil {
		return nil, err
	}

	inserted := make([]Notification, 0, len(res.UpsertedIDs))
	for idx, id := range res.UpsertedIDs {
		n := notifications[idx]
		if oid, ok := id.(bson.ObjectID); ok {
			n.ID = oid.Hex()
		}
		n.CreatedAt = now
		inserted = append(inserted, n)
	}
	return inserted, nil
}

func (s *Store) List(ctx context.Context, userID string, limit, offset int) ([]Notification, error) {
	opts := options.Find().
		SetSort(bson.D{{Key: "created_at", Value: -1}}).
		SetLimit(int64(limit)).
		SetSkip(int64(offset))

	cur, err := s.col.Find(ctx, bson.M{"user_id": userID}, opts)
	if err != nil {
		return nil, err
	}
	defer cur.Close(ctx)

	var result []Notification
	for cur.Next(ctx) {
		var doc notifDoc
		if err := cur.Decode(&doc); err != nil {
			return nil, err
		}
		result = append(result, doc.toNotification())
	}
	return result, cur.Err()
}

func (s *Store) MarkRead(ctx context.Context, id, userID string) error {
	oid, err := bson.ObjectIDFromHex(id)
	if err != nil {
		return err
	}
	_, err = s.col.UpdateOne(ctx,
		bson.M{"_id": oid, "user_id": userID},
		bson.M{"$set": bson.M{"is_read": true}},
	)
	return err
}

func (s *Store) MarkAllRead(ctx context.Context, userID string) error {
	_, err := s.col.UpdateMany(ctx,
		bson.M{"user_id": userID},
		bson.M{"$set": bson.M{"is_read": true}},
	)
	return err
}
