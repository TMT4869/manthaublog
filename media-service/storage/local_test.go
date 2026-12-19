package storage

import (
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestLocalNotFoundIsDistinct(t *testing.T) {
	s := NewLocal(t.TempDir())
	if _, err := s.Get("u", "missing.png"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("Get missing: %v", err)
	}
	if ok, err := s.Exists("u", "missing.png"); ok || err != nil {
		t.Fatalf("Exists missing: %v %v", ok, err)
	}
	if err := s.Save(strings.NewReader("data"), "u", "a.png", 4); err != nil {
		t.Fatal(err)
	}
	if ok, err := s.Exists("u", "a.png"); !ok || err != nil {
		t.Fatalf("Exists present: %v %v", ok, err)
	}
	rc, err := s.Get("u", "a.png")
	if err != nil {
		t.Fatal(err)
	}
	data, _ := io.ReadAll(rc)
	_ = rc.Close()
	if string(data) != "data" {
		t.Fatal(string(data))
	}
	for i := 0; i < 2; i++ {
		if err := s.Delete("u", "a.png"); err != nil {
			t.Fatalf("delete #%d: %v", i+1, err)
		}
	}
	if _, err := s.Get("u", "a.png"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("Get after delete: %v", err)
	}
}

func TestLocalRealErrorIsNotNotFound(t *testing.T) {
	root := t.TempDir()
	s := NewLocal(root)
	// A non-empty directory under the object's name cannot be removed: a real error.
	if err := os.MkdirAll(filepath.Join(root, "u", "a.png", "child"), 0755); err != nil {
		t.Fatal(err)
	}
	err := s.Delete("u", "a.png")
	if err == nil || errors.Is(err, ErrNotFound) {
		t.Fatalf("Delete must surface a real error: %v", err)
	}
	if ok, err := s.Exists("u", "a.png"); ok || err != nil {
		t.Fatalf("a directory is not an object: %v %v", ok, err)
	}
}
