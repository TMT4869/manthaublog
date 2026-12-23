package handler_test

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"image"
	"image/gif"
	"image/jpeg"
	"image/png"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"

	"media-service/handler"
	"media-service/processor"
	"media-service/publisher"
	"media-service/router"
	"media-service/storage"

	"go.uber.org/zap"
)

type recorder struct{ events []publisher.MediaProcessEvent }

func (r *recorder) PublishMediaProcess(e publisher.MediaProcessEvent) error {
	r.events = append(r.events, e)
	return nil
}

func TestUploadProcessDelete(t *testing.T) {
	img := image.NewRGBA(image.Rect(0, 0, 8, 8))
	for _, kind := range []string{"jpeg", "png", "gif", "webp", "near-limit"} {
		t.Run(kind, func(t *testing.T) {
			var content bytes.Buffer
			switch kind {
			case "jpeg":
				_ = jpeg.Encode(&content, img, nil)
			case "png", "near-limit":
				_ = png.Encode(&content, img)
			case "gif":
				_ = gif.Encode(&content, img, nil)
			case "webp":
				data, err := base64.StdEncoding.DecodeString("UklGRiIAAABXRUJQVlA4IBYAAAAwAQCdASoBAAEADsD+JaQAA3AAAAAA")
				if err != nil {
					t.Fatal(err)
				}
				content.Write(data)
			}
			if kind == "near-limit" {
				content.Write(make([]byte, (10<<20)-content.Len()-1))
			}
			root := t.TempDir()
			store := storage.NewLocal(root)
			pub := &recorder{}
			r := router.Setup(handler.New(store, pub, zap.NewNop()), root)
			var body bytes.Buffer
			form := multipart.NewWriter(&body)
			part, _ := form.CreateFormFile("file", "upload.bin")
			_, _ = part.Write(content.Bytes())
			_ = form.Close()
			req := httptest.NewRequest(http.MethodPost, "/api/media/upload", &body)
			req.Header.Set("Content-Type", form.FormDataContentType())
			req.Header.Set("X-User-ID", "test-user")
			req.Header.Set("X-User-Role", "AUTHOR")
			response := httptest.NewRecorder()
			r.ServeHTTP(response, req)
			if response.Code != 200 {
				t.Fatalf("upload: %d %s", response.Code, response.Body.String())
			}
			var result map[string]string
			if err := json.Unmarshal(response.Body.Bytes(), &result); err != nil {
				t.Fatal(err)
			}
			if len(result) != 2 || result["filename"] == "" || result["url"] != "/media/test-user/"+result["filename"] {
				t.Fatal(result)
			}
			if len(pub.events) != 1 || pub.events[0].Filename != result["filename"] {
				t.Fatal(pub.events)
			}
			if err := processor.New(store).Process("test-user", result["filename"]); err != nil {
				t.Fatal(err)
			}
			base := strings.TrimSuffix(result["filename"], filepath.Ext(result["filename"]))
			for _, v := range []string{"thumbnail", "medium", "large"} {
				rc, err := store.Get("test-user", v+"_"+base+".jpg")
				if err != nil {
					t.Fatal(err)
				}
				decoded, err := jpeg.Decode(rc)
				_ = rc.Close()
				if err != nil {
					t.Fatal(err)
				}
				width := map[string]int{"thumbnail": 200, "medium": 800, "large": 1600}[v]
				if decoded.Bounds().Dx() != width {
					t.Fatal(decoded.Bounds())
				}
			}
			del := httptest.NewRequest(http.MethodDelete, "/api/media/"+result["filename"], nil)
			del.Header.Set("X-User-ID", "test-user")
			del.Header.Set("X-User-Role", "AUTHOR")
			response = httptest.NewRecorder()
			r.ServeHTTP(response, del)
			if response.Code != 200 {
				t.Fatal(response.Code)
			}
			if rc, err := store.Get("test-user", result["filename"]); err == nil {
				_ = rc.Close()
				t.Fatal("original not deleted")
			}
			for _, v := range []string{"thumbnail", "medium", "large"} {
				if rc, err := store.Get("test-user", v+"_"+base+".jpg"); err == nil {
					_ = rc.Close()
					t.Fatal("variant not deleted")
				}
			}
		})
	}
}

func TestUploadRejectsInvalidAndOversize(t *testing.T) {
	for _, size := range []int{10, (10 << 20) + 1} {
		root := t.TempDir()
		pub := &recorder{}
		r := router.Setup(handler.New(storage.NewLocal(root), pub, zap.NewNop()), root)
		var body bytes.Buffer
		form := multipart.NewWriter(&body)
		part, _ := form.CreateFormFile("file", "a.png")
		_, _ = io.CopyN(part, strings.NewReader(strings.Repeat("x", size)), int64(size))
		_ = form.Close()
		req := httptest.NewRequest(http.MethodPost, "/api/media/upload", &body)
		req.Header.Set("X-User-ID", "u")
		req.Header.Set("X-User-Role", "AUTHOR")
		req.Header.Set("Content-Type", form.FormDataContentType())
		w := httptest.NewRecorder()
		r.ServeHTTP(w, req)
		if w.Code != 400 || len(pub.events) != 0 {
			t.Fatalf("code=%d events=%v", w.Code, pub.events)
		}
	}
}

// failingDelete fails Delete for the names in fail with a real storage error.
type failingDelete struct {
	storage.Storage
	fail map[string]bool
}

func (f *failingDelete) Delete(userID, filename string) error {
	if f.fail[filename] {
		return errors.New("storage unavailable")
	}
	return f.Storage.Delete(userID, filename)
}

func seedMedia(t *testing.T, store storage.Storage, userID, filename string) {
	t.Helper()
	var content bytes.Buffer
	_ = png.Encode(&content, image.NewRGBA(image.Rect(0, 0, 4, 4)))
	if err := store.Save(bytes.NewReader(content.Bytes()), userID, filename, int64(content.Len())); err != nil {
		t.Fatal(err)
	}
	if err := processor.New(store).Process(userID, filename); err != nil {
		t.Fatal(err)
	}
}

func deleteMedia(r http.Handler, userID, filename string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(http.MethodDelete, "/api/media/"+filename, nil)
	req.Header.Set("X-User-ID", userID)
	req.Header.Set("X-User-Role", "AUTHOR")
	w := httptest.NewRecorder()
	r.ServeHTTP(w, req)
	return w
}

func assertAbsent(t *testing.T, store storage.Storage, userID, filename string) {
	t.Helper()
	names := []string{filename}
	for _, v := range processor.VariantNames() {
		names = append(names, processor.VariantFilename(v, filename))
	}
	for _, name := range names {
		if ok, err := store.Exists(userID, name); ok || err != nil {
			t.Fatalf("%s still present (err=%v)", name, err)
		}
	}
}

func TestDeleteStorageErrorIsNotSuccess(t *testing.T) {
	const file = "11111111-1111-1111-1111-111111111111.png"
	for _, failing := range []string{file, processor.VariantFilename("medium", file)} {
		t.Run(failing, func(t *testing.T) {
			root := t.TempDir()
			local := storage.NewLocal(root)
			seedMedia(t, local, "u", file)
			store := &failingDelete{Storage: local, fail: map[string]bool{failing: true}}
			r := router.Setup(handler.New(store, &recorder{}, zap.NewNop()), root)
			if w := deleteMedia(r, "u", file); w.Code < 500 {
				t.Fatalf("storage error answered %d %s", w.Code, w.Body.String())
			}
			// Once storage recovers, retrying the delete completes it.
			store.fail = nil
			if w := deleteMedia(r, "u", file); w.Code != 200 {
				t.Fatalf("retry: %d %s", w.Code, w.Body.String())
			}
			assertAbsent(t, local, "u", file)
		})
	}
}

func TestDeleteTwiceIsSafe(t *testing.T) {
	const file = "22222222-2222-2222-2222-222222222222.png"
	root := t.TempDir()
	store := storage.NewLocal(root)
	seedMedia(t, store, "u", file)
	r := router.Setup(handler.New(store, &recorder{}, zap.NewNop()), root)
	for i := 0; i < 2; i++ {
		if w := deleteMedia(r, "u", file); w.Code != 200 {
			t.Fatalf("delete #%d: %d %s", i+1, w.Code, w.Body.String())
		}
	}
	assertAbsent(t, store, "u", file)
	// Never-uploaded media is also already deleted.
	if w := deleteMedia(r, "u", "33333333-3333-3333-3333-333333333333.png"); w.Code != 200 {
		t.Fatalf("absent media: %d", w.Code)
	}
}

func TestDeleteRejectsInvalidFilename(t *testing.T) {
	root := t.TempDir()
	r := router.Setup(handler.New(storage.NewLocal(root), &recorder{}, zap.NewNop()), root)
	if w := deleteMedia(r, "u", `a%5Cb.png`); w.Code != 400 {
		t.Fatalf("backslash filename: %d", w.Code)
	}
}

func TestReadersCannotUploadOrDelete(t *testing.T) {
	root := t.TempDir()
	pub := &recorder{}
	r := router.Setup(handler.New(storage.NewLocal(root), pub, zap.NewNop()), root)
	for _, tt := range []struct {
		user, role string
		want       int
	}{{"", "", 401}, {"", "AUTHOR", 401}, {"u", "", 403}, {"u", "READER", 403}} {
		for method, path := range map[string]string{
			http.MethodPost: "/api/media/upload", http.MethodDelete: "/api/media/a.png",
		} {
			req := httptest.NewRequest(method, path, nil)
			req.Header.Set("X-User-ID", tt.user)
			req.Header.Set("X-User-Role", tt.role)
			w := httptest.NewRecorder()
			r.ServeHTTP(w, req)
			if w.Code != tt.want {
				t.Errorf("%s as %q/%q = %d, want %d", method, tt.user, tt.role, w.Code, tt.want)
			}
		}
	}
}
