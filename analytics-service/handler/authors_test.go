package handler

import (
	"testing"
	"time"
)

func TestParseMonth(t *testing.T) {
	// 17:30 UTC on the last day of the month is already the next month in Vietnam.
	now := time.Date(2026, 12, 31, 17, 30, 0, 0, time.UTC)
	for value, want := range map[string]string{
		"": "2027-01", "2026-12": "2026-12", "2026-13": "", "2026-1": "", "1999-12": "", "2026-12-01": "", "x": "",
	} {
		month, ok := parseMonth(value, now)
		if ok != (want != "") || (ok && month.Format("2006-01-02") != want+"-01") {
			t.Errorf("parseMonth(%q) = %v, %v", value, month, ok)
		}
	}
}

func TestParseCursor(t *testing.T) {
	const id = "11111111-1111-1111-1111-111111111111"
	if after, ok := parseCursor("12_" + id); !ok || after.ReturningReaders != 12 || after.AuthorID != id {
		t.Fatalf("%+v %v", after, ok)
	}
	if after, ok := parseCursor(""); !ok || after != nil {
		t.Fatalf("%+v %v", after, ok)
	}
	for _, value := range []string{"12", "x_" + id, "12_x", id} {
		if _, ok := parseCursor(value); ok {
			t.Errorf("%q accepted", value)
		}
	}
}
