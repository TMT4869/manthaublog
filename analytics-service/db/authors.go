package db

import (
	"context"
	"errors"
	"time"

	"github.com/jackc/pgx/v5"
)

// AuthorScore counts signed-in readers of one author in one month.
type AuthorScore struct {
	AuthorID         string `json:"authorId"`
	UniqueReaders    int64  `json:"uniqueReaders"`
	ReturningReaders int64  `json:"returningReaders"`
	// Authors with the same number of returning readers share a rank. Nil without any.
	Rank *int64 `json:"rank"`
}

// A returning reader opened at least two different posts of the author, on at least two different days
// of the month. $1 is the first day of the month.
const scores = `
	WITH readers AS (
		SELECT author_id, count(DISTINCT post_id) >= 2 AND count(DISTINCT local_date) >= 2 AS returned
		FROM author_reads WHERE month = $1 GROUP BY author_id, viewer_id
	), scores AS (
		SELECT author_id, count(*) AS readers, count(*) FILTER (WHERE returned) AS returning_readers
		FROM readers GROUP BY author_id
	), ranked AS (
		SELECT *, CASE WHEN returning_readers > 0 THEN rank() OVER (ORDER BY returning_readers DESC) END AS place
		FROM scores
	)
	SELECT author_id::text, readers, returning_readers, place FROM ranked `

// GetAuthorTotalViews counts every view of the author's posts ever, guests included.
func (a *Analytics) GetAuthorTotalViews(ctx context.Context, authorID string) (views int64, err error) {
	err = a.pool.QueryRow(ctx, `SELECT views FROM author_views_total WHERE author_id = $1`, authorID).Scan(&views)
	if errors.Is(err, pgx.ErrNoRows) {
		return 0, nil
	}
	return views, err
}

// GetAuthorScore returns zeros for an author without readers in that month.
func (a *Analytics) GetAuthorScore(ctx context.Context, authorID string, month time.Time) (AuthorScore, error) {
	s := AuthorScore{AuthorID: authorID}
	err := a.pool.QueryRow(ctx, scores+`WHERE author_id = $2`, month, authorID).
		Scan(&s.AuthorID, &s.UniqueReaders, &s.ReturningReaders, &s.Rank)
	if errors.Is(err, pgx.ErrNoRows) {
		return s, nil
	}
	return s, err
}

// GetAuthorRanking lists authors with returning readers, best first, starting behind the author
// `after` (nil: from the top).
func (a *Analytics) GetAuthorRanking(ctx context.Context, month time.Time, after *AuthorScore, limit int) ([]AuthorScore, error) {
	var readers *int64
	var id *string
	if after != nil {
		readers, id = &after.ReturningReaders, &after.AuthorID
	}
	rows, err := a.pool.Query(ctx, scores+`
		WHERE returning_readers > 0 AND ($2::bigint IS NULL OR returning_readers < $2
			OR (returning_readers = $2 AND author_id > $3::uuid))
		ORDER BY returning_readers DESC, author_id
		LIMIT $4`, month, readers, id, limit)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (s AuthorScore, err error) {
		err = row.Scan(&s.AuthorID, &s.UniqueReaders, &s.ReturningReaders, &s.Rank)
		return s, err
	})
}
