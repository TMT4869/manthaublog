package db

import (
	"context"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
)

// View is one counted view. ViewerID is nil for guests.
type View struct {
	EventID  string
	PostID   string
	AuthorID string
	ViewerID *string
	IPHash   *string
	Referrer *string
	ViewedAt time.Time
}

type PostStats struct {
	PostID             string `json:"post_id"`
	TotalViews         int64  `json:"total_views"`
	UniqueViews        int64  `json:"unique_views"`
	AvgReadTimeSeconds int64  `json:"avg_read_time_seconds"`
}

type DailyStat struct {
	Date               string `json:"date"`
	Views              int    `json:"views"`
	UniqueViews        int    `json:"unique_views"`
	AvgReadTimeSeconds int    `json:"avg_read_time_seconds"`
}

type Analytics struct {
	pool *pgxpool.Pool
}

func New(pool *pgxpool.Pool) *Analytics {
	return &Analytics{pool: pool}
}

// saveViews stores the views and adds only those that are new to every total, all in one statement.
// Days are days in Vietnam. An author who reads their own post is not one of its readers.
const saveViews = `
	WITH counted AS (
		INSERT INTO post_views (event_id, post_id, author_id, viewer_id, ip_hash, referrer, viewed_at)
		SELECT * FROM unnest($1::uuid[], $2::uuid[], $3::uuid[], $4::uuid[], $5::text[], $6::text[], $7::timestamptz[])
		ON CONFLICT (event_id) DO NOTHING
		RETURNING post_id, author_id, viewer_id, (viewed_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS local_date
	), daily AS (
		INSERT INTO post_stats_daily (post_id, date, views)
		SELECT post_id, local_date, count(*) FROM counted GROUP BY post_id, local_date
		ON CONFLICT (post_id, date) DO UPDATE SET views = post_stats_daily.views + EXCLUDED.views
	), totals AS (
		INSERT INTO author_views_total (author_id, views)
		SELECT author_id, count(*) FROM counted GROUP BY author_id
		ON CONFLICT (author_id) DO UPDATE SET views = author_views_total.views + EXCLUDED.views
	), readers AS (
		INSERT INTO author_reads (month, author_id, viewer_id, local_date, post_id)
		SELECT DISTINCT date_trunc('month', local_date)::date, author_id, viewer_id, local_date, post_id
		FROM counted WHERE viewer_id <> author_id
		ON CONFLICT DO NOTHING
	)
	SELECT count(*) FROM counted`

// SaveViews stores the views and returns how many were new. An event ID counts once, so a batch or
// a message that is delivered again changes nothing.
func (a *Analytics) SaveViews(ctx context.Context, views []View) (counted int64, err error) {
	n := len(views)
	events, posts, authors := make([]string, n), make([]string, n), make([]string, n)
	viewers, hashes, referrers := make([]*string, n), make([]*string, n), make([]*string, n)
	times := make([]time.Time, n)
	for i, v := range views {
		events[i], posts[i], authors[i] = v.EventID, v.PostID, v.AuthorID
		viewers[i], hashes[i], referrers[i] = v.ViewerID, v.IPHash, v.Referrer
		times[i] = v.ViewedAt
	}
	err = a.pool.QueryRow(ctx, saveViews, events, posts, authors, viewers, hashes, referrers, times).Scan(&counted)
	return counted, err
}

func (a *Analytics) GetTotalViews(ctx context.Context, postID string) (int64, error) {
	var total int64
	err := a.pool.QueryRow(ctx,
		`SELECT COALESCE(SUM(views), 0) FROM post_stats_daily WHERE post_id = $1`,
		postID,
	).Scan(&total)
	return total, err
}

func (a *Analytics) GetStats(ctx context.Context, postID string) (*PostStats, error) {
	stats := &PostStats{PostID: postID}
	err := a.pool.QueryRow(ctx, `
		SELECT
			COALESCE(SUM(views), 0),
			COALESCE(SUM(unique_views), 0),
			COALESCE(AVG(avg_read_time_seconds)::BIGINT, 0)
		FROM post_stats_daily
		WHERE post_id = $1
	`, postID).Scan(&stats.TotalViews, &stats.UniqueViews, &stats.AvgReadTimeSeconds)
	return stats, err
}

func (a *Analytics) GetDailyStats(ctx context.Context, postID string, days int) ([]DailyStat, error) {
	rows, err := a.pool.Query(ctx, `
		SELECT date::text, views, unique_views, avg_read_time_seconds
		FROM post_stats_daily
		WHERE post_id = $1
		ORDER BY date DESC
		LIMIT $2
	`, postID, days)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var result []DailyStat
	for rows.Next() {
		var s DailyStat
		if err := rows.Scan(&s.Date, &s.Views, &s.UniqueViews, &s.AvgReadTimeSeconds); err != nil {
			return nil, err
		}
		result = append(result, s)
	}
	return result, rows.Err()
}

func (a *Analytics) AppendReadTime(ctx context.Context, postID string, seconds int) error {
	_, err := a.pool.Exec(ctx,
		`INSERT INTO post_views (post_id, read_time_seconds, viewed_at) VALUES ($1, $2, NOW())`,
		postID, seconds,
	)
	return err
}
