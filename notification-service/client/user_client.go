package client

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"strconv"
	"time"
)

// ErrNotFound means the looked-up entity does not exist (a definitive answer, not a lookup failure).
var ErrNotFound = errors.New("not found")

// Client looks up recipients and display data from the services that own them.
// Every method distinguishes a valid (possibly empty) answer from a lookup failure:
// failures return an error so the consumer can retry instead of acking with missing recipients.
type Client struct {
	authURL    string // admins: auth-service owns roles
	userURL    string // followers, display names: user-service owns the follow graph
	postURL    string // post title/author/slug for comment notifications
	token      string // INTERNAL_API_TOKEN, blank when service auth is off
	httpClient *http.Client
}

func New(authURL, userURL, postURL, token string) *Client {
	return &Client{
		token:      token,
		authURL:    authURL,
		userURL:    userURL,
		postURL:    postURL,
		httpClient: &http.Client{Timeout: 5 * time.Second},
	}
}

// FollowersPage returns one page of follower ids of authorID, ordered by id.
// Pass "" as after for the first page; next == "" means there is no further page.
// An author with zero followers yields (nil, "", nil).
func (c *Client) FollowersPage(ctx context.Context, authorID, after string, size int) (ids []string, next string, err error) {
	q := url.Values{"size": {strconv.Itoa(size)}}
	if after != "" {
		q.Set("after", after)
	}
	u := fmt.Sprintf("%s/api/internal/users/%s/followers?%s", c.userURL, url.PathEscape(authorID), q.Encode())

	var result struct {
		UserIDs    []string `json:"userIds"`
		NextCursor *string  `json:"nextCursor"`
	}
	if err := c.getJSON(ctx, u, &result); err != nil {
		return nil, "", fmt.Errorf("followers of %s after %q: %w", authorID, after, err)
	}
	if result.NextCursor != nil {
		next = *result.NextCursor
	}
	return result.UserIDs, next, nil
}

// Admins returns the ids of all users with an admin role (from auth-service).
func (c *Client) Admins(ctx context.Context) ([]string, error) {
	var result struct {
		UserIDs []string `json:"userIds"`
	}
	if err := c.getJSON(ctx, c.authURL+"/internal/users/admins", &result); err != nil {
		return nil, fmt.Errorf("admins: %w", err)
	}
	return result.UserIDs, nil
}

type Post struct {
	ID       string `json:"id"`
	AuthorID string `json:"authorId"`
	Title    string `json:"title"`
	Slug     string `json:"slug"`
}

// Post returns a published post; ErrNotFound if it is missing or not published.
func (c *Client) Post(ctx context.Context, postID string) (Post, error) {
	var p Post
	err := c.getJSON(ctx, fmt.Sprintf("%s/api/internal/posts/%s", c.postURL, url.PathEscape(postID)), &p)
	return p, err
}

// DisplayName returns the user's full display name; ErrNotFound if the profile does not exist.
func (c *Client) DisplayName(ctx context.Context, userID string) (string, error) {
	var p struct {
		DisplayName     string `json:"displayName"`
		FullDisplayName string `json:"fullDisplayName"`
	}
	if err := c.getJSON(ctx, fmt.Sprintf("%s/api/internal/users/%s", c.userURL, url.PathEscape(userID)), &p); err != nil {
		return "", err
	}
	if p.FullDisplayName != "" {
		return p.FullDisplayName, nil
	}
	return p.DisplayName, nil
}

func (c *Client) getJSON(ctx context.Context, u string, out any) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return err
	}
	if c.token != "" {
		req.Header.Set("X-Internal-Token", c.token)
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()

	switch {
	case resp.StatusCode == http.StatusNotFound:
		return ErrNotFound
	case resp.StatusCode != http.StatusOK:
		return fmt.Errorf("GET %s: unexpected status %d", u, resp.StatusCode)
	}
	if err := json.NewDecoder(resp.Body).Decode(out); err != nil {
		return fmt.Errorf("GET %s: decode: %w", u, err)
	}
	return nil
}
