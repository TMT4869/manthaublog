package config

import "testing"

func TestLoadS3Config(t *testing.T) {
	t.Setenv("S3_ACCESS_KEY", "test")
	t.Setenv("S3_SECRET_KEY", "synthetic-secret")
	t.Setenv("S3_ENDPOINT", "http://localhost:19000")
	t.Setenv("MEDIA_PUBLIC_BASE_URL", "http://localhost:9000/media")
	t.Setenv("S3_TIMEOUT", "5s")
	cfg, err := Load()
	if err != nil {
		t.Fatal(err)
	}
	if cfg.S3.Endpoint != "http://localhost:19000" || cfg.S3.PublicBaseURL != "http://localhost:9000/media" {
		t.Fatalf("bad config: %+v", cfg.S3)
	}
	for _, value := range []string{"invalid", "0s", "-1s"} {
		t.Setenv("S3_TIMEOUT", value)
		if _, err := Load(); err == nil {
			t.Errorf("accepted timeout %s", value)
		}
	}
}
