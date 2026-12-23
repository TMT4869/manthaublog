package client

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"time"
)

// Client looks up recipients in auth-service, which owns the roles. A failed lookup returns an
// error, so the consumer retries instead of acking with missing recipients.
type Client struct {
	authURL    string
	token      string // INTERNAL_API_TOKEN, blank when service auth is off
	httpClient *http.Client
}

func New(authURL, token string) *Client {
	return &Client{
		token:      token,
		authURL:    authURL,
		httpClient: &http.Client{Timeout: 5 * time.Second},
	}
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

	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("GET %s: unexpected status %d", u, resp.StatusCode)
	}
	if err := json.NewDecoder(resp.Body).Decode(out); err != nil {
		return fmt.Errorf("GET %s: decode: %w", u, err)
	}
	return nil
}
