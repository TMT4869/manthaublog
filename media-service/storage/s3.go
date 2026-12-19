package storage

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"path/filepath"
	"strings"
	"time"

	"github.com/aws/aws-sdk-go-v2/aws"
	v4 "github.com/aws/aws-sdk-go-v2/aws/signer/v4"
	"github.com/aws/aws-sdk-go-v2/credentials"
	"github.com/aws/aws-sdk-go-v2/service/s3"
	"github.com/aws/aws-sdk-go-v2/service/s3/types"
	"github.com/aws/smithy-go"
	"github.com/aws/smithy-go/middleware"
	smithyhttp "github.com/aws/smithy-go/transport/http"
)

type ClientConfig struct {
	Endpoint  string
	Region    string
	AccessKey string
	SecretKey string
}

func ValidateHTTPURL(raw string) error {
	u, err := url.Parse(raw)
	if err != nil || u.Host == "" || (u.Scheme != "http" && u.Scheme != "https") || u.User != nil || u.RawQuery != "" || u.ForceQuery || u.Fragment != "" {
		return fmt.Errorf("must be an absolute http(s) URL without credentials, query or fragment")
	}
	return nil
}

// NewClient never contacts the server or falls back to ambient AWS credentials.
func NewClient(cfg ClientConfig) (*s3.Client, error) {
	if err := ValidateHTTPURL(cfg.Endpoint); err != nil {
		return nil, fmt.Errorf("S3_ENDPOINT: %w", err)
	}
	u, _ := url.Parse(cfg.Endpoint)
	if strings.Trim(u.Path, "/") != "" {
		return nil, fmt.Errorf("S3_ENDPOINT must not contain a path")
	}
	if strings.TrimSpace(cfg.Region) == "" || strings.TrimSpace(cfg.AccessKey) == "" || strings.TrimSpace(cfg.SecretKey) == "" {
		return nil, fmt.Errorf("S3_REGION, S3_ACCESS_KEY and S3_SECRET_KEY are required")
	}
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.ResponseHeaderTimeout = 30 * time.Second
	client := s3.New(s3.Options{
		Region:                     cfg.Region,
		Credentials:                credentials.NewStaticCredentialsProvider(cfg.AccessKey, cfg.SecretKey, ""),
		BaseEndpoint:               aws.String(strings.TrimRight(cfg.Endpoint, "/")),
		UsePathStyle:               true,
		HTTPClient:                 &http.Client{Transport: transport},
		RequestChecksumCalculation: aws.RequestChecksumCalculationWhenRequired,
		ResponseChecksumValidation: aws.ResponseChecksumValidationWhenRequired,
		APIOptions:                 []func(*middleware.Stack) error{v4.SwapComputePayloadSHA256ForUnsignedPayloadMiddleware},
	})
	return client, nil
}

type S3Config struct {
	ClientConfig
	Bucket        string
	PublicBaseURL string
	Timeout       time.Duration
}

func (c S3Config) Validate() error {
	if strings.TrimSpace(c.Bucket) == "" || strings.ContainsAny(c.Bucket, "/\\") {
		return fmt.Errorf("S3_BUCKET must be a nonempty bucket name")
	}
	if err := ValidateHTTPURL(c.PublicBaseURL); err != nil {
		return fmt.Errorf("MEDIA_PUBLIC_BASE_URL: %w", err)
	}
	if c.Timeout <= 0 {
		return fmt.Errorf("S3_TIMEOUT must be positive")
	}
	return nil
}

type S3Storage struct {
	client        *s3.Client
	bucket        string
	publicBaseURL string
	timeout       time.Duration
}

func NewS3(cfg S3Config) (*S3Storage, error) {
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	client, err := NewClient(cfg.ClientConfig)
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), cfg.Timeout)
	defer cancel()
	if _, err := client.HeadBucket(ctx, &s3.HeadBucketInput{Bucket: aws.String(cfg.Bucket)}); err != nil {
		return nil, fmt.Errorf("check S3 bucket %q (run storage-admin init first): %w", cfg.Bucket, err)
	}
	return &S3Storage{client: client, bucket: cfg.Bucket, publicBaseURL: strings.TrimRight(cfg.PublicBaseURL, "/"), timeout: cfg.Timeout}, nil
}

func contentType(filename string) string {
	switch strings.ToLower(filepath.Ext(filename)) {
	case ".jpg", ".jpeg":
		return "image/jpeg"
	case ".png":
		return "image/png"
	case ".webp":
		return "image/webp"
	case ".gif":
		return "image/gif"
	default:
		return "application/octet-stream"
	}
}

func (s *S3Storage) Save(src io.Reader, userID, filename string, size int64) error {
	ctx, cancel := context.WithTimeout(context.Background(), s.timeout)
	defer cancel()
	_, err := s.client.PutObject(ctx, &s3.PutObjectInput{Bucket: aws.String(s.bucket), Key: aws.String(userID + "/" + filename), Body: src, ContentLength: aws.Int64(size), ContentType: aws.String(contentType(filename))})
	return err
}

type cancelReadCloser struct {
	io.ReadCloser
	cancel context.CancelFunc
}

func (r *cancelReadCloser) Read(p []byte) (int, error) {
	n, err := r.ReadCloser.Read(p)
	if err != nil {
		r.cancel()
	}
	return n, err
}

func (r *cancelReadCloser) Close() error {
	defer r.cancel()
	return r.ReadCloser.Close()
}

func (s *S3Storage) Get(userID, filename string) (io.ReadCloser, error) {
	ctx, cancel := context.WithTimeout(context.Background(), s.timeout)
	result, err := s.client.GetObject(ctx, &s3.GetObjectInput{Bucket: aws.String(s.bucket), Key: aws.String(userID + "/" + filename)})
	if err != nil {
		cancel()
		if isObjectNotFound(err) {
			return nil, fmt.Errorf("%w: %s/%s: %v", ErrNotFound, userID, filename, err)
		}
		return nil, err
	}
	// The caller owns the response body; its deadline stays alive until EOF or Close.
	return &cancelReadCloser{ReadCloser: result.Body, cancel: cancel}, nil
}

func (s *S3Storage) Delete(userID, filename string) error {
	ctx, cancel := context.WithTimeout(context.Background(), s.timeout)
	defer cancel()
	_, err := s.client.DeleteObject(ctx, &s3.DeleteObjectInput{Bucket: aws.String(s.bucket), Key: aws.String(userID + "/" + filename)})
	if err != nil && isObjectNotFound(err) {
		// S3 answers 204 for absent keys; some compatible servers answer 404 NoSuchKey.
		return nil
	}
	return err
}

func (s *S3Storage) Exists(userID, filename string) (bool, error) {
	ctx, cancel := context.WithTimeout(context.Background(), s.timeout)
	defer cancel()
	_, err := s.client.HeadObject(ctx, &s3.HeadObjectInput{Bucket: aws.String(s.bucket), Key: aws.String(userID + "/" + filename)})
	if err == nil {
		return true, nil
	}
	if isObjectNotFound(err) {
		return false, nil
	}
	return false, err
}

// isObjectNotFound is true only for a missing key. A missing bucket also answers
// 404 but is a configuration fault, so it stays a real error.
func isObjectNotFound(err error) bool {
	var noKey *types.NoSuchKey
	var notFound *types.NotFound
	if errors.As(err, &noKey) || errors.As(err, &notFound) {
		return true
	}
	var apiErr smithy.APIError
	if errors.As(err, &apiErr) {
		switch apiErr.ErrorCode() {
		case "NoSuchKey", "NotFound":
			return true
		case "":
		default:
			return false
		}
	}
	// HEAD responses carry no body, so the code may be empty: fall back to the status.
	var respErr *smithyhttp.ResponseError
	return errors.As(err, &respErr) && respErr.HTTPStatusCode() == http.StatusNotFound
}

func (s *S3Storage) PublicURL(userID, filename, variant string) string {
	if variant != "original" {
		filename = variant + "_" + strings.TrimSuffix(filename, filepath.Ext(filename)) + ".jpg"
	}
	return s.publicBaseURL + "/" + url.PathEscape(userID) + "/" + url.PathEscape(filename)
}
