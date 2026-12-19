package processor

import (
	"bytes"
	"errors"
	"fmt"
	"image"
	"io"
	"path/filepath"
	"strings"

	"media-service/storage"

	"github.com/disintegration/imaging"
	_ "golang.org/x/image/webp"
)

// ErrSourceGone means the original was deleted (or never existed). Any variant
// this job may have written has been removed, so the job is finished.
var ErrSourceGone = errors.New("processor: original is gone")

// ErrUndecodable means the original exists but is not a decodable image.
// Retrying cannot help.
var ErrUndecodable = errors.New("processor: original cannot be decoded")

type variant struct {
	name   string
	width  int
	height int // 0 = keep aspect ratio
}

var variants = []variant{
	{"thumbnail", 200, 200},
	{"medium", 800, 0},
	{"large", 1600, 0},
}

// VariantNames lists the variant prefixes written for every original.
func VariantNames() []string {
	names := make([]string, len(variants))
	for i, v := range variants {
		names[i] = v.name
	}
	return names
}

// VariantFilename is the stored name of one variant of an original.
func VariantFilename(variantName, original string) string {
	return variantName + "_" + strings.TrimSuffix(original, filepath.Ext(original)) + ".jpg"
}

type Processor struct {
	storage storage.Storage
}

func New(s storage.Storage) *Processor {
	return &Processor{storage: s}
}

// Process downloads the original from storage, resizes into 3 variants, and re-uploads as JPEG.
//
// The original object doubles as the deletion marker: the delete API removes
// the original before its variants, and Process checks that the original still
// exists before each variant write and once more after the last one. If a
// delete raced in, Process removes every variant and returns ErrSourceGone.
// Because the check follows each write, a variant is either written before the
// delete removed the original (and the delete's own variant pass removes it) or
// seen here as orphaned and removed by this job.
func (p *Processor) Process(userID, filename string) error {
	rc, err := p.storage.Get(userID, filename)
	if errors.Is(err, storage.ErrNotFound) {
		return p.abandon(userID, filename)
	}
	if err != nil {
		return err
	}
	data, err := io.ReadAll(rc)
	_ = rc.Close()
	if err != nil {
		return fmt.Errorf("read original: %w", err)
	}

	src, err := imaging.Decode(bytes.NewReader(data))
	if err != nil {
		return fmt.Errorf("%w: %v", ErrUndecodable, err)
	}

	for _, v := range variants {
		var resized image.Image
		if v.height == 0 {
			resized = imaging.Resize(src, v.width, 0, imaging.Lanczos)
		} else {
			resized = imaging.Fill(src, v.width, v.height, imaging.Center, imaging.Lanczos)
		}

		var buf bytes.Buffer
		if err := imaging.Encode(&buf, resized, imaging.JPEG, imaging.JPEGQuality(85)); err != nil {
			return err
		}

		if gone, err := p.originalGone(userID, filename); err != nil {
			return err
		} else if gone {
			return p.abandon(userID, filename)
		}

		out := buf.Bytes()
		if err := p.storage.Save(bytes.NewReader(out), userID, VariantFilename(v.name, filename), int64(len(out))); err != nil {
			return err
		}
	}

	if gone, err := p.originalGone(userID, filename); err != nil {
		return err
	} else if gone {
		return p.abandon(userID, filename)
	}
	return nil
}

func (p *Processor) originalGone(userID, filename string) (bool, error) {
	exists, err := p.storage.Exists(userID, filename)
	if err != nil {
		return false, fmt.Errorf("check original: %w", err)
	}
	return !exists, nil
}

// abandon removes every variant of a deleted original. Delete is idempotent,
// so this is safe whether or not the variants were written.
func (p *Processor) abandon(userID, filename string) error {
	var errs []error
	for _, name := range VariantNames() {
		if err := p.storage.Delete(userID, VariantFilename(name, filename)); err != nil {
			errs = append(errs, fmt.Errorf("delete %s variant: %w", name, err))
		}
	}
	if len(errs) > 0 {
		return errors.Join(errs...)
	}
	return ErrSourceGone
}
