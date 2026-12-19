package storage

import (
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
)

// ErrNotFound reports that the object is absent. Backends wrap it so callers can
// tell a missing object apart from a real storage failure with errors.Is.
var ErrNotFound = errors.New("storage: object not found")

// Storage is implemented by LocalStorage and S3Storage.
// Callers use userID + filename rather than absolute paths.
//
//   - Get returns an error wrapping ErrNotFound when the object is absent.
//   - Delete is idempotent: deleting an absent object returns nil.
//   - Exists returns (false, nil) when the object is absent; any other error is real.
type Storage interface {
	Save(src io.Reader, userID, filename string, size int64) error
	Get(userID, filename string) (io.ReadCloser, error)
	Exists(userID, filename string) (bool, error)
	Delete(userID, filename string) error
	PublicURL(userID, filename, variant string) string
}

type LocalStorage struct {
	BasePath string
}

func NewLocal(basePath string) *LocalStorage {
	return &LocalStorage{BasePath: basePath}
}

func (s *LocalStorage) Save(src io.Reader, userID, filename string, _ int64) error {
	path := filepath.Join(s.BasePath, userID, filename)
	if err := os.MkdirAll(filepath.Dir(path), 0755); err != nil {
		return err
	}
	f, err := os.Create(path)
	if err != nil {
		return err
	}
	defer f.Close()
	_, err = io.Copy(f, src)
	return err
}

func (s *LocalStorage) Get(userID, filename string) (io.ReadCloser, error) {
	f, err := os.Open(filepath.Join(s.BasePath, userID, filename))
	if errors.Is(err, fs.ErrNotExist) {
		return nil, fmt.Errorf("%w: %s/%s", ErrNotFound, userID, filename)
	}
	return f, err
}

func (s *LocalStorage) Exists(userID, filename string) (bool, error) {
	info, err := os.Stat(filepath.Join(s.BasePath, userID, filename))
	if errors.Is(err, fs.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	return !info.IsDir(), nil
}

func (s *LocalStorage) Delete(userID, filename string) error {
	err := os.Remove(filepath.Join(s.BasePath, userID, filename))
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	return err
}

func (s *LocalStorage) PublicURL(userID, filename, variant string) string {
	if variant == "original" {
		return "/media/" + userID + "/" + filename
	}
	base := strings.TrimSuffix(filename, filepath.Ext(filename))
	return "/media/" + userID + "/" + variant + "_" + base + ".jpg"
}
