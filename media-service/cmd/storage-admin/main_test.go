package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"media-service/storage"
	"media-service/storageadmin"

	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/service/s3"
	"github.com/aws/smithy-go"
)

type cliClient struct {
	storageadmin.Client
	t       *testing.T
	headErr error
	timeout time.Duration
	buckets []string
}

func (c *cliClient) HeadBucket(ctx context.Context, in *s3.HeadBucketInput, _ ...func(*s3.Options)) (*s3.HeadBucketOutput, error) {
	c.t.Helper()
	c.buckets = append(c.buckets, aws.ToString(in.Bucket))
	deadline, ok := ctx.Deadline()
	remaining := time.Until(deadline)
	if !ok || remaining > c.timeout || remaining < c.timeout-time.Second {
		c.t.Errorf("wrong request deadline: remaining=%s expected=%s", remaining, c.timeout)
	}
	if ctx.Err() != nil {
		return nil, ctx.Err()
	}
	return &s3.HeadBucketOutput{}, c.headErr
}

func (c *cliClient) PutBucketPolicy(context.Context, *s3.PutBucketPolicyInput, ...func(*s3.Options)) (*s3.PutBucketPolicyOutput, error) {
	return &s3.PutBucketPolicyOutput{}, nil
}

func (c *cliClient) GetBucketVersioning(context.Context, *s3.GetBucketVersioningInput, ...func(*s3.Options)) (*s3.GetBucketVersioningOutput, error) {
	return &s3.GetBucketVersioningOutput{}, nil
}

func (c *cliClient) GetObjectLockConfiguration(context.Context, *s3.GetObjectLockConfigurationInput, ...func(*s3.Options)) (*s3.GetObjectLockConfigurationOutput, error) {
	return nil, &smithy.GenericAPIError{Code: "ObjectLockConfigurationNotFoundError"}
}

func (c *cliClient) ListObjectsV2(context.Context, *s3.ListObjectsV2Input, ...func(*s3.Options)) (*s3.ListObjectsV2Output, error) {
	return &s3.ListObjectsV2Output{}, nil
}

func environment(source bool) map[string]string {
	values := map[string]string{"S3_ENDPOINT": "http://target:9000", "S3_ACCESS_KEY": "target-access", "S3_SECRET_KEY": "target-secret"}
	if source {
		values["SOURCE_S3_ENDPOINT"], values["SOURCE_S3_ACCESS_KEY"], values["SOURCE_S3_SECRET_KEY"] = "http://source:9000", "source-access", "source-secret"
	}
	return values
}

func lookup(values map[string]string) func(string) (string, bool) {
	return func(key string) (string, bool) { value, ok := values[key]; return value, ok }
}

func TestCommandsDefaultsTimeoutsAndSummary(t *testing.T) {
	for _, command := range []string{"init", "migrate", "verify"} {
		t.Run(command, func(t *testing.T) {
			timeout := 5 * time.Minute
			if command == "init" {
				timeout = 30 * time.Second
			}
			client := &cliClient{t: t, timeout: timeout}
			var configs []storage.ClientConfig
			factory := func(cfg storage.ClientConfig) (storageadmin.Client, error) {
				configs = append(configs, cfg)
				return client, nil
			}
			var stdout, stderr bytes.Buffer
			code := run(context.Background(), []string{command}, lookup(environment(command != "init")), factory, &stdout, &stderr)
			if code != 0 || stderr.Len() != 0 {
				t.Fatalf("code=%d error=%s", code, stderr.String())
			}
			wantClients := 2
			if command == "init" {
				wantClients = 1
			}
			if len(configs) != wantClients {
				t.Fatalf("clients=%d", len(configs))
			}
			for _, cfg := range configs {
				if cfg.Region != "us-east-1" {
					t.Fatalf("region=%q", cfg.Region)
				}
			}
			for _, bucket := range client.buckets {
				if bucket != "media" {
					t.Fatalf("bucket=%q", bucket)
				}
			}
			want := command + " source_objects=0 target_objects=0 copied=0 skipped=0 verified=0 bytes=0 failures=0\n"
			if stdout.String() != want {
				t.Fatalf("summary=%s", stdout.String())
			}
		})
	}
}

func TestCustomTimeoutsAndConfiguration(t *testing.T) {
	for _, command := range []string{"init", "migrate", "verify"} {
		values := environment(true)
		values["S3_TIMEOUT"], values["S3_MIGRATION_TIMEOUT"] = "2s", "3s"
		values["S3_BUCKET"], values["SOURCE_S3_BUCKET"] = "target-bucket", "source-bucket"
		values["S3_REGION"], values["SOURCE_S3_REGION"] = "eu-west-1", "ap-southeast-1"
		timeout := 3 * time.Second
		if command == "init" {
			timeout = 2 * time.Second
		}
		client := &cliClient{t: t, timeout: timeout}
		factory := func(cfg storage.ClientConfig) (storageadmin.Client, error) {
			if cfg.Region != values["S3_REGION"] && cfg.Region != values["SOURCE_S3_REGION"] {
				t.Fatalf("unexpected region %q", cfg.Region)
			}
			return client, nil
		}
		var stdout, stderr bytes.Buffer
		if code := run(context.Background(), []string{command}, lookup(values), factory, &stdout, &stderr); code != 0 {
			t.Fatalf("%s failed: %s", command, stderr.String())
		}
		for _, name := range client.buckets {
			if name != "target-bucket" && name != "source-bucket" {
				t.Fatalf("bucket %q", name)
			}
		}
	}
}

func TestExplicitEnvFileAndInheritedPrecedence(t *testing.T) {
	path := filepath.Join(t.TempDir(), "migration.env")
	contents := "S3_ENDPOINT=http://file-target:9000\nS3_ACCESS_KEY=file-access\nS3_SECRET_KEY=file-secret\nS3_BUCKET=file-bucket\nS3_TIMEOUT=2s\n"
	if err := os.WriteFile(path, []byte(contents), 0600); err != nil {
		t.Fatal(err)
	}
	client := &cliClient{t: t, timeout: 2 * time.Second}
	var received storage.ClientConfig
	factory := func(cfg storage.ClientConfig) (storageadmin.Client, error) { received = cfg; return client, nil }
	var stdout, stderr bytes.Buffer
	values := map[string]string{"S3_ACCESS_KEY": "inherited-access", "S3_ENDPOINT": "http://inherited:9000"}
	code := run(context.Background(), []string{"init", "--env-file", path}, lookup(values), factory, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("env-file failed: %s", stderr.String())
	}
	if received.AccessKey != "inherited-access" || received.SecretKey != "file-secret" || received.Endpoint != "http://inherited:9000" || client.buckets[0] != "file-bucket" {
		t.Fatalf("precedence lost: %+v %v", received, client.buckets)
	}
	values["S3_ACCESS_KEY"] = ""
	stdout.Reset()
	stderr.Reset()
	if code := run(context.Background(), []string{"init", "--env-file", path}, lookup(values), factory, &stdout, &stderr); code == 0 || !strings.Contains(stderr.String(), "S3_ACCESS_KEY is required") {
		t.Fatalf("empty inherited value did not override file: %s", stderr.String())
	}
}

func TestMissingAndMalformedEnvFileDoNotLeakContents(t *testing.T) {
	path := filepath.Join(t.TempDir(), "invalid.env")
	if err := os.WriteFile(path, []byte("bad-key target-secret\n"), 0600); err != nil {
		t.Fatal(err)
	}
	for _, file := range []string{path, path + ".missing"} {
		var stdout, stderr bytes.Buffer
		code := run(context.Background(), []string{"init", "--env-file", file}, lookup(nil), nil, &stdout, &stderr)
		if code == 0 || strings.Contains(stderr.String(), "target-secret") || !strings.Contains(stderr.String(), "cannot read or parse") {
			t.Fatalf("unsafe env-file failure: %d %s", code, stderr.String())
		}
	}
}

func TestRequiredEnvironmentAndInvalidTimeouts(t *testing.T) {
	for _, field := range []string{"S3_ENDPOINT", "S3_ACCESS_KEY", "S3_SECRET_KEY", "SOURCE_S3_ENDPOINT", "SOURCE_S3_ACCESS_KEY", "SOURCE_S3_SECRET_KEY"} {
		values := environment(true)
		delete(values, field)
		factory := func(storage.ClientConfig) (storageadmin.Client, error) {
			return &cliClient{t: t, timeout: 5 * time.Minute}, nil
		}
		var stdout, stderr bytes.Buffer
		if code := run(context.Background(), []string{"migrate"}, lookup(values), factory, &stdout, &stderr); code == 0 || !strings.Contains(stderr.String(), field+" is required") {
			t.Fatalf("missing %s accepted: %s", field, stderr.String())
		}
	}
	for _, command := range []string{"init", "migrate", "verify"} {
		for _, value := range []string{"0", "-1s", "nonsense"} {
			values := environment(true)
			values["S3_TIMEOUT"], values["S3_MIGRATION_TIMEOUT"] = value, value
			var stdout, stderr bytes.Buffer
			if code := run(context.Background(), []string{command}, lookup(values), nil, &stdout, &stderr); code == 0 || !strings.Contains(stderr.String(), "positive duration") {
				t.Fatalf("invalid timeout accepted: %s", stderr.String())
			}
		}
	}
}

func TestFailuresAreNonzeroSummarizedAndRedacted(t *testing.T) {
	values := environment(true)
	for _, factoryFails := range []bool{false, true} {
		client := &cliClient{t: t, timeout: 5 * time.Minute, headErr: errors.New("source-access source-secret target-access target-secret")}
		factory := func(cfg storage.ClientConfig) (storageadmin.Client, error) {
			if factoryFails {
				return nil, fmt.Errorf("failed with %s %s", cfg.AccessKey, cfg.SecretKey)
			}
			return client, nil
		}
		var stdout, stderr bytes.Buffer
		code := run(context.Background(), []string{"migrate"}, lookup(values), factory, &stdout, &stderr)
		if code == 0 || !strings.Contains(stdout.String(), "failures=1") {
			t.Fatalf("failure not propagated: %d %s", code, stdout.String())
		}
		for _, key := range []string{"S3_ACCESS_KEY", "S3_SECRET_KEY", "SOURCE_S3_ACCESS_KEY", "SOURCE_S3_SECRET_KEY"} {
			if strings.Contains(stderr.String()+stdout.String(), values[key]) {
				t.Fatalf("secret leaked: %s", key)
			}
		}
	}
}

func TestCanceledSignalContext(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	client := &cliClient{t: t, timeout: 5 * time.Minute}
	factory := func(storage.ClientConfig) (storageadmin.Client, error) { return client, nil }
	var stdout, stderr bytes.Buffer
	if code := run(ctx, []string{"verify"}, lookup(environment(true)), factory, &stdout, &stderr); code == 0 || !strings.Contains(stderr.String(), "context canceled") {
		t.Fatalf("cancellation: code=%d %s", code, stderr.String())
	}
}

func TestCLIRejectsUnexpectedArguments(t *testing.T) {
	for _, args := range [][]string{nil, {"delete"}, {"init", "extra"}, {"init", "--bad"}, {"init", "--env-file"}} {
		var stdout, stderr bytes.Buffer
		if code := run(context.Background(), args, lookup(nil), nil, &stdout, &stderr); code != 2 {
			t.Fatalf("args=%v code=%d", args, code)
		}
	}
}
