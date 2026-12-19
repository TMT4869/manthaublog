package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"media-service/storage"
	"media-service/storageadmin"

	"github.com/joho/godotenv"
)

type clientFactory func(storage.ClientConfig) (storageadmin.Client, error)

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	code := run(ctx, os.Args[1:], os.LookupEnv, func(cfg storage.ClientConfig) (storageadmin.Client, error) {
		return storage.NewClient(cfg)
	}, os.Stdout, os.Stderr)
	os.Exit(code)
}

func run(ctx context.Context, args []string, lookup func(string) (string, bool), factory clientFactory, stdout, stderr io.Writer) int {
	if len(args) == 0 || (args[0] != "init" && args[0] != "migrate" && args[0] != "verify") {
		fmt.Fprintln(stderr, "usage: storage-admin <init|migrate|verify> [--env-file path]")
		return 2
	}
	command := args[0]
	flags := flag.NewFlagSet(command, flag.ContinueOnError)
	flags.SetOutput(stderr)
	envFile := flags.String("env-file", "", "explicit environment file")
	if err := flags.Parse(args[1:]); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return 0
		}
		return 2
	}
	if flags.NArg() != 0 {
		fmt.Fprintln(stderr, "unexpected positional arguments")
		return 2
	}
	fileValues := map[string]string{}
	if *envFile != "" {
		values, err := godotenv.Read(*envFile)
		if err != nil {
			// Parse errors may include file contents, including credentials.
			fmt.Fprintln(stderr, "cannot read or parse --env-file")
			return 1
		}
		fileValues = values
	}
	get := func(key string) string {
		if value, exists := lookup(key); exists {
			return value
		}
		return fileValues[key]
	}
	redact := func(err error) string {
		message := err.Error()
		for _, key := range []string{"S3_ACCESS_KEY", "S3_SECRET_KEY", "SOURCE_S3_ACCESS_KEY", "SOURCE_S3_SECRET_KEY"} {
			if value := get(key); value != "" {
				message = strings.ReplaceAll(message, value, "[redacted]")
			}
		}
		return message
	}
	var summary storageadmin.Summary
	err := func() error {
		timeoutKey, defaultTimeout := "S3_MIGRATION_TIMEOUT", 5*time.Minute
		if command == "init" {
			timeoutKey, defaultTimeout = "S3_TIMEOUT", 30*time.Second
		}
		timeout := defaultTimeout
		if value := get(timeoutKey); value != "" {
			parsed, err := time.ParseDuration(value)
			if err != nil || parsed <= 0 {
				return fmt.Errorf("%s must be a positive duration", timeoutKey)
			}
			timeout = parsed
		}
		target, err := loadBucket(get, "S3_", factory)
		if err != nil {
			return fmt.Errorf("target configuration: %w", err)
		}
		if command == "init" {
			return storageadmin.Init(ctx, target, timeout)
		}
		source, err := loadBucket(get, "SOURCE_S3_", factory)
		if err != nil {
			return fmt.Errorf("source configuration: %w", err)
		}
		if command == "migrate" {
			summary, err = storageadmin.Migrate(ctx, source, target, timeout)
		} else {
			summary, err = storageadmin.Verify(ctx, source, target, timeout)
		}
		return err
	}()
	failures := 0
	if err != nil {
		failures = 1
		fmt.Fprintln(stderr, redact(err))
	}
	fmt.Fprintf(stdout, "%s source_objects=%d target_objects=%d copied=%d skipped=%d verified=%d bytes=%d failures=%d\n",
		command, summary.SourceObjects, summary.TargetObjects, summary.Copied, summary.Skipped, summary.Verified, summary.Bytes, failures)
	return failures
}

func loadBucket(get func(string) string, prefix string, factory clientFactory) (storageadmin.Bucket, error) {
	cfg := storage.ClientConfig{Endpoint: get(prefix + "ENDPOINT"), Region: get(prefix + "REGION"), AccessKey: get(prefix + "ACCESS_KEY"), SecretKey: get(prefix + "SECRET_KEY")}
	for _, field := range []struct{ name, value string }{{"ENDPOINT", cfg.Endpoint}, {"ACCESS_KEY", cfg.AccessKey}, {"SECRET_KEY", cfg.SecretKey}} {
		if strings.TrimSpace(field.value) == "" {
			return storageadmin.Bucket{}, fmt.Errorf("%s%s is required", prefix, field.name)
		}
	}
	if cfg.Region == "" {
		cfg.Region = "us-east-1"
	}
	bucket := get(prefix + "BUCKET")
	if bucket == "" {
		bucket = "media"
	}
	if strings.TrimSpace(bucket) == "" || strings.ContainsAny(bucket, "/\\") {
		return storageadmin.Bucket{}, fmt.Errorf("%sBUCKET must be a nonempty bucket name", prefix)
	}
	client, err := factory(cfg)
	if err != nil {
		return storageadmin.Bucket{}, err
	}
	return storageadmin.Bucket{Client: client, Endpoint: cfg.Endpoint, Region: cfg.Region, Name: bucket}, nil
}
