package handler

import (
	"analytics-service/db"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/gin-gonic/gin"
)

// Months start at midnight in Vietnam, which has no daylight saving time. A fixed offset does not
// depend on time zone data in the container image.
var vietnam = time.FixedZone("Asia/Ho_Chi_Minh", 7*60*60)

var uuidRe = regexp.MustCompile(`^[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}$`)

const (
	monthFormat     = "2006-01"
	defaultRankings = 20
	maxRankings     = 50
)

// parseMonth returns the first day of the month; an empty value means the current month.
func parseMonth(value string, now time.Time) (time.Time, bool) {
	if value == "" {
		value = now.In(vietnam).Format(monthFormat)
	}
	month, err := time.Parse(monthFormat, value)
	return month, err == nil && month.Year() >= 2000
}

// The cursor names the last author of the page before: "{returningReaders}_{authorId}".
func parseCursor(value string) (after *db.AuthorScore, ok bool) {
	if value == "" {
		return nil, true
	}
	count, id, _ := strings.Cut(value, "_")
	readers, err := strconv.ParseInt(count, 10, 64)
	if err != nil || !uuidRe.MatchString(id) {
		return nil, false
	}
	return &db.AuthorScore{AuthorID: id, ReturningReaders: readers}, true
}

func badRequest(c *gin.Context, message string) {
	c.JSON(http.StatusBadRequest, gin.H{"error": message})
}

// GET /api/analytics/authors/:id/stats?month=YYYY-MM
func (h *Handler) GetAuthorStats(c *gin.Context) {
	month, ok := parseMonth(c.Query("month"), time.Now())
	if !ok {
		badRequest(c, "month must be YYYY-MM")
		return
	}
	id := c.Param("id")
	if !uuidRe.MatchString(id) {
		badRequest(c, "invalid author id")
		return
	}
	views, err := h.db.GetAuthorTotalViews(c.Request.Context(), id)
	if err != nil {
		h.internalErr(c, "get author views", err)
		return
	}
	score, err := h.db.GetAuthorScore(c.Request.Context(), id, month)
	if err != nil {
		h.internalErr(c, "get author score", err)
		return
	}
	c.JSON(http.StatusOK, struct {
		db.AuthorScore
		Month      string `json:"month"`
		TotalViews int64  `json:"totalViews"`
	}{score, month.Format(monthFormat), views})
}

// GET /api/analytics/authors/ranking?month=YYYY-MM&cursor=&limit=
func (h *Handler) GetAuthorRanking(c *gin.Context) {
	month, ok := parseMonth(c.Query("month"), time.Now())
	if !ok {
		badRequest(c, "month must be YYYY-MM")
		return
	}
	after, ok := parseCursor(c.Query("cursor"))
	if !ok {
		badRequest(c, "invalid cursor")
		return
	}
	limit, err := strconv.Atoi(c.Query("limit"))
	if err != nil {
		limit = defaultRankings
	}
	limit = min(max(limit, 1), maxRankings)

	items, err := h.db.GetAuthorRanking(c.Request.Context(), month, after, limit+1)
	if err != nil {
		h.internalErr(c, "get author ranking", err)
		return
	}
	var next *string
	if len(items) > limit {
		items = items[:limit]
		last := items[limit-1]
		cursor := strconv.FormatInt(last.ReturningReaders, 10) + "_" + last.AuthorID
		next = &cursor
	}
	c.JSON(http.StatusOK, gin.H{"month": month.Format(monthFormat), "items": items, "nextCursor": next})
}
