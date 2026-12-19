package consumer

// Event payloads per docs/14-event-contract.md (camelCase JSON, every event carries eventId).

type PostEvent struct {
	EventID  string `json:"eventId"`
	PostID   string `json:"postId"`
	AuthorID string `json:"authorId"`
	Title    string `json:"title"`
	Slug     string `json:"slug"`
	Reason   string `json:"reason"` // post.rejected only
}

type UserFollowedEvent struct {
	EventID          string `json:"eventId"`
	FollowerID       string `json:"followerId"`
	FollowingID      string `json:"followingId"`
	FollowerUsername string `json:"followerUsername"`
}

type CommentCreatedEvent struct {
	EventID        string `json:"eventId"`
	CommentID      string `json:"commentId"`
	PostID         string `json:"postId"`
	AuthorID       string `json:"authorId"` // commenter
	ParentID       string `json:"parentId"`
	ParentAuthorID string `json:"parentAuthorId"`
}

type EmailSendEvent struct {
	To      string `json:"to"`
	Subject string `json:"subject"`
	Body    string `json:"body"`
}

type NewsletterEvent struct {
	Subscribers []string `json:"subscribers"`
	Subject     string   `json:"subject"`
	Body        string   `json:"body"`
}

// eventKey returns the dedupe key for a notification batch. Messages produced before eventId
// existed fall back to a key stable for that business event.
func eventKey(eventID, eventType, entityID string) string {
	if eventID != "" {
		return eventID
	}
	return "legacy:" + eventType + ":" + entityID
}

func postLink(slug string) string {
	if slug == "" {
		return ""
	}
	return "/p/" + slug
}
