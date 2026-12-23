package db

import (
	"context"
	"fmt"
	"os"
	"slices"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
)

// These tests need an empty PostgreSQL, and are skipped without one:
//
//	docker run -d --rm --name analytics-test -e POSTGRES_PASSWORD=test -p 55432:5432 postgres:16
//	TEST_DATABASE_URL=postgres://postgres:test@localhost:55432/postgres go test ./db
func newStore(t *testing.T) *Analytics {
	t.Helper()
	url := os.Getenv("TEST_DATABASE_URL")
	if url == "" {
		t.Skip("TEST_DATABASE_URL is not set")
	}
	if err := RunMigrations(url); err != nil {
		t.Fatal(err)
	}
	pool, err := pgxpool.New(t.Context(), url)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(pool.Close)
	if _, err := pool.Exec(t.Context(), `TRUNCATE post_views, post_stats_daily, author_views_total, author_reads`); err != nil {
		t.Fatal(err)
	}
	return New(pool)
}

func id(kind string, n int) string { return fmt.Sprintf("%s-0000-0000-0000-%012d", kind, n) }

func post(n int) string   { return id("aaaaaaaa", n) }
func author(n int) string { return id("bbbbbbbb", n) }
func reader(n int) string { return id("cccccccc", n) }

var events int

// view: reader 0 is a guest. at is local time in Vietnam.
func view(authorN, readerN, postN int, at string) View {
	local, err := time.ParseInLocation("2006-01-02 15:04", at, time.FixedZone("", 7*60*60))
	if err != nil {
		panic(err)
	}
	events++
	v := View{EventID: id("eeeeeeee", events), PostID: post(postN), AuthorID: author(authorN), ViewedAt: local.UTC()}
	if readerN > 0 {
		viewer := reader(readerN)
		v.ViewerID = &viewer
	}
	return v
}

func save(t *testing.T, a *Analytics, want int64, views ...View) {
	t.Helper()
	counted, err := a.SaveViews(t.Context(), views)
	if err != nil || counted != want {
		t.Fatalf("counted %d, want %d (%v)", counted, want, err)
	}
}

func month(value string) time.Time {
	m, err := time.Parse("2006-01", value)
	if err != nil {
		panic(err)
	}
	return m
}

// expect checks total views, unique readers, returning readers and rank (0: not ranked).
func expect(t *testing.T, a *Analytics, authorN int, when string, total, unique, returning, rank int64) {
	t.Helper()
	views, err := a.GetAuthorTotalViews(context.Background(), author(authorN))
	if err != nil {
		t.Fatal(err)
	}
	s, err := a.GetAuthorScore(context.Background(), author(authorN), month(when))
	if err != nil {
		t.Fatal(err)
	}
	var place int64
	if s.Rank != nil {
		place = *s.Rank
	}
	got := []int64{views, s.UniqueReaders, s.ReturningReaders, place}
	if want := []int64{total, unique, returning, rank}; !slices.Equal(got, want) {
		t.Fatalf("author %d in %s = %v, want %v", authorN, when, got, want)
	}
}

// The acceptance data of docs/19, step 5.
func TestAcceptanceData(t *testing.T) {
	a := newStore(t)
	const A, B, C = 1, 2, 3
	views := []View{
		view(1, 0, 1, "2026-12-01 09:00"),
		view(1, A, 1, "2026-12-01 10:00"), view(1, A, 2, "2026-12-02 10:00"),
		view(1, B, 1, "2026-12-01 11:00"), view(1, B, 2, "2026-12-01 12:00"),
		view(1, C, 1, "2026-12-01 13:00"), view(1, C, 1, "2026-12-02 13:00"),
	}
	save(t, a, 7, views...)
	expect(t, a, 1, "2026-12", 7, 3, 1, 1)

	// The same batch again, and one event twice in a batch with a new view.
	save(t, a, 0, views...)
	next := view(1, A, 3, "2026-12-03 10:00")
	save(t, a, 1, views[1], next, next)
	expect(t, a, 1, "2026-12", 8, 3, 1, 1)
	if total, err := a.GetTotalViews(t.Context(), post(1)); err != nil || total != 5 {
		t.Fatalf("views of post 1 = %d %v", total, err)
	}
}

func TestReadersWhoDoNotCount(t *testing.T) {
	a := newStore(t)
	self := view(1, 1, 1, "2026-12-01 09:00")
	self.ViewerID = &self.AuthorID
	selfAgain := view(1, 1, 2, "2026-12-02 09:00")
	selfAgain.ViewerID = &selfAgain.AuthorID
	save(t, a, 4, self, selfAgain,
		// First read as a guest, the second one signed in.
		view(1, 0, 1, "2026-12-01 10:00"), view(1, 1, 2, "2026-12-02 10:00"))
	expect(t, a, 1, "2026-12", 4, 1, 0, 0)

	// One post of each of two authors is not a return to either.
	save(t, a, 1, view(2, 1, 9, "2026-12-03 10:00"))
	expect(t, a, 1, "2026-12", 4, 1, 0, 0)
	expect(t, a, 2, "2026-12", 1, 1, 0, 0)

	// Two readers behind one address are two readers.
	address := "same"
	x, y := view(3, 4, 5, "2026-12-01 10:00"), view(3, 5, 5, "2026-12-01 10:00")
	x.IPHash, y.IPHash = &address, &address
	save(t, a, 2, x, y)
	expect(t, a, 3, "2026-12", 2, 2, 0, 0)
	expect(t, a, 7, "2026-12", 0, 0, 0, 0)
}

func TestMonthsEndAtMidnightInVietnam(t *testing.T) {
	a := newStore(t)
	save(t, a, 2, view(1, 1, 1, "2026-11-30 23:59"), view(1, 1, 2, "2026-12-01 00:01"))
	expect(t, a, 1, "2026-11", 2, 1, 0, 0)
	expect(t, a, 1, "2026-12", 2, 1, 0, 0)
	// An event that arrives late counts in its own month.
	save(t, a, 1, view(1, 1, 2, "2026-11-02 08:00"))
	expect(t, a, 1, "2026-11", 3, 1, 1, 1)
	expect(t, a, 1, "2026-12", 3, 1, 0, 0)
	expect(t, a, 1, "2026-10", 3, 0, 0, 0)
}

func TestRankingWithTiesAndPages(t *testing.T) {
	a := newStore(t)
	returns := func(authorN, readerN int) {
		save(t, a, 2, view(authorN, readerN, authorN*10, "2026-12-01 08:00"), view(authorN, readerN, authorN*10+1, "2026-12-02 08:00"))
	}
	for authorN, readers := range map[int]int{1: 1, 2: 3, 3: 1, 4: 2, 5: 2} {
		for r := range readers {
			returns(authorN, r+1)
		}
	}
	save(t, a, 1, view(6, 1, 60, "2026-12-01 08:00")) // read, but nobody came back

	var got []string
	var after *AuthorScore
	for {
		page, err := a.GetAuthorRanking(t.Context(), month("2026-12"), after, 2)
		if err != nil {
			t.Fatal(err)
		}
		if len(page) == 0 {
			break
		}
		for _, s := range page {
			got = append(got, fmt.Sprintf("%d:%s", *s.Rank, s.AuthorID[len(s.AuthorID)-1:]))
		}
		after = &page[len(page)-1]
	}
	if want := []string{"1:2", "2:4", "2:5", "4:1", "4:3"}; !slices.Equal(got, want) {
		t.Fatalf("ranking = %v, want %v", got, want)
	}
	expect(t, a, 3, "2026-12", 2, 1, 1, 4)
	expect(t, a, 6, "2026-12", 1, 1, 0, 0)
	if empty, err := a.GetAuthorRanking(t.Context(), month("2026-01"), nil, 2); err != nil || len(empty) != 0 || empty == nil {
		t.Fatalf("empty month = %#v %v", empty, err)
	}
}
