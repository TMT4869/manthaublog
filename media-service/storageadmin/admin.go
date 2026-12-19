// Package storageadmin contains explicit, non-destructive S3 administration.
package storageadmin

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"hash"
	"io"
	"maps"
	"net"
	"net/url"
	"sort"
	"strings"
	"time"

	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/aws/signer/v4"
	"github.com/aws/aws-sdk-go-v2/service/s3"
	"github.com/aws/aws-sdk-go-v2/service/s3/types"
	"github.com/aws/smithy-go"
)

// Client is the SDK surface needed by the admin commands. SDK retry behavior is
// retained; the administrator supplies only a per-request context deadline.
type Client interface {
	HeadBucket(context.Context, *s3.HeadBucketInput, ...func(*s3.Options)) (*s3.HeadBucketOutput, error)
	CreateBucket(context.Context, *s3.CreateBucketInput, ...func(*s3.Options)) (*s3.CreateBucketOutput, error)
	PutBucketPolicy(context.Context, *s3.PutBucketPolicyInput, ...func(*s3.Options)) (*s3.PutBucketPolicyOutput, error)
	GetBucketVersioning(context.Context, *s3.GetBucketVersioningInput, ...func(*s3.Options)) (*s3.GetBucketVersioningOutput, error)
	GetObjectLockConfiguration(context.Context, *s3.GetObjectLockConfigurationInput, ...func(*s3.Options)) (*s3.GetObjectLockConfigurationOutput, error)
	ListObjectsV2(context.Context, *s3.ListObjectsV2Input, ...func(*s3.Options)) (*s3.ListObjectsV2Output, error)
	GetObject(context.Context, *s3.GetObjectInput, ...func(*s3.Options)) (*s3.GetObjectOutput, error)
	GetObjectTagging(context.Context, *s3.GetObjectTaggingInput, ...func(*s3.Options)) (*s3.GetObjectTaggingOutput, error)
	PutObject(context.Context, *s3.PutObjectInput, ...func(*s3.Options)) (*s3.PutObjectOutput, error)
}

type Bucket struct {
	Client   Client
	Endpoint string
	Region   string
	Name     string
}

// Summary counts completed work, including on failure. Bytes counts logical
// object bytes successfully copied, skipped, or verified, not HTTP traffic.
type Summary struct {
	SourceObjects int
	TargetObjects int
	Copied        int
	Skipped       int
	Verified      int
	Bytes         int64
}

func validate(bucket Bucket, timeout time.Duration) error {
	if bucket.Client == nil || bucket.Name == "" {
		return errors.New("client and bucket are required")
	}
	if timeout <= 0 {
		return errors.New("request timeout must be positive")
	}
	_, err := endpointID(bucket.Endpoint)
	return err
}

func endpointID(endpoint string) (string, error) {
	u, err := url.Parse(endpoint)
	if err != nil || u.Host == "" || (u.Scheme != "http" && u.Scheme != "https") || u.User != nil || u.RawQuery != "" || u.Fragment != "" {
		return "", errors.New("endpoint must be an http(s) URL without credentials, query, or fragment")
	}
	host := strings.ToLower(u.Hostname())
	port := u.Port()
	if port == "80" && u.Scheme == "http" || port == "443" && u.Scheme == "https" {
		port = ""
	}
	if port != "" {
		host = net.JoinHostPort(host, port)
	}
	return u.Scheme + "://" + host + strings.TrimRight(u.EscapedPath(), "/"), nil
}

func is404(err error) bool {
	var response interface{ HTTPStatusCode() int }
	return errors.As(err, &response) && response.HTTPStatusCode() == 404
}

func apiCode(err error) string {
	var api smithy.APIError
	if errors.As(err, &api) {
		return api.ErrorCode()
	}
	return ""
}

// Init is the only command that creates a bucket or changes a bucket policy.
func Init(ctx context.Context, target Bucket, timeout time.Duration) error {
	if err := validate(target, timeout); err != nil {
		return err
	}
	err := func() error {
		ctx, cancel := context.WithTimeout(ctx, timeout)
		defer cancel()
		_, err := target.Client.HeadBucket(ctx, &s3.HeadBucketInput{Bucket: aws.String(target.Name)})
		return err
	}()
	if err != nil {
		if !is404(err) {
			return fmt.Errorf("head target bucket: %w", err)
		}
		input := &s3.CreateBucketInput{Bucket: aws.String(target.Name)}
		if target.Region != "" && target.Region != "us-east-1" {
			input.CreateBucketConfiguration = &types.CreateBucketConfiguration{LocationConstraint: types.BucketLocationConstraint(target.Region)}
		}
		err = func() error {
			ctx, cancel := context.WithTimeout(ctx, timeout)
			defer cancel()
			_, err := target.Client.CreateBucket(ctx, input)
			return err
		}()
		if err != nil {
			return fmt.Errorf("create target bucket: %w", err)
		}
	}
	policy, err := json.Marshal(struct {
		Version   string `json:"Version"`
		Statement []struct {
			Effect    string   `json:"Effect"`
			Principal string   `json:"Principal"`
			Action    []string `json:"Action"`
			Resource  []string `json:"Resource"`
		} `json:"Statement"`
	}{
		Version: "2012-10-17",
		Statement: []struct {
			Effect    string   `json:"Effect"`
			Principal string   `json:"Principal"`
			Action    []string `json:"Action"`
			Resource  []string `json:"Resource"`
		}{{"Allow", "*", []string{"s3:GetObject"}, []string{"arn:aws:s3:::" + target.Name + "/*"}}},
	})
	if err != nil {
		return fmt.Errorf("encode bucket policy: %w", err)
	}
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	if _, err := target.Client.PutBucketPolicy(ctx, &s3.PutBucketPolicyInput{Bucket: aws.String(target.Name), Policy: aws.String(string(policy))}); err != nil {
		return fmt.Errorf("set public GetObject policy: %w", err)
	}
	return nil
}

func preflight(ctx context.Context, bucket Bucket, timeout time.Duration) error {
	if err := func() error {
		ctx, cancel := context.WithTimeout(ctx, timeout)
		defer cancel()
		_, err := bucket.Client.HeadBucket(ctx, &s3.HeadBucketInput{Bucket: aws.String(bucket.Name)})
		return err
	}(); err != nil {
		return fmt.Errorf("head bucket: %w", err)
	}
	if err := func() error {
		ctx, cancel := context.WithTimeout(ctx, timeout)
		defer cancel()
		out, err := bucket.Client.GetBucketVersioning(ctx, &s3.GetBucketVersioningInput{Bucket: aws.String(bucket.Name)})
		if err != nil {
			return err
		}
		if out == nil || out.Status != "" {
			return errors.New("versioned or suspended buckets are unsupported")
		}
		return nil
	}(); err != nil {
		return fmt.Errorf("check bucket versioning: %w", err)
	}
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	out, err := bucket.Client.GetObjectLockConfiguration(ctx, &s3.GetObjectLockConfigurationInput{Bucket: aws.String(bucket.Name)})
	if err != nil {
		switch apiCode(err) {
		case "ObjectLockConfigurationNotFoundError", "NoSuchObjectLockConfiguration":
			return nil
		default:
			return fmt.Errorf("check object lock: %w", err)
		}
	}
	if out == nil || out.ObjectLockConfiguration != nil && (out.ObjectLockConfiguration.ObjectLockEnabled != "" || out.ObjectLockConfiguration.Rule != nil) {
		return errors.New("object-locked buckets are unsupported")
	}
	return nil
}

func prepare(ctx context.Context, source, target Bucket, timeout time.Duration) error {
	for _, b := range []Bucket{source, target} {
		if err := validate(b, timeout); err != nil {
			return err
		}
	}
	s, _ := endpointID(source.Endpoint)
	t, _ := endpointID(target.Endpoint)
	if s == t && source.Name == target.Name {
		return errors.New("source and target must not be the same endpoint and bucket")
	}
	if err := preflight(ctx, source, timeout); err != nil {
		return fmt.Errorf("source preflight: %w", err)
	}
	if err := preflight(ctx, target, timeout); err != nil {
		return fmt.Errorf("target preflight: %w", err)
	}
	return nil
}

func list(ctx context.Context, bucket Bucket, timeout time.Duration) (map[string]int64, error) {
	objects := make(map[string]int64)
	seen := make(map[string]bool)
	var token *string
	for {
		out, err := func() (*s3.ListObjectsV2Output, error) {
			ctx, cancel := context.WithTimeout(ctx, timeout)
			defer cancel()
			return bucket.Client.ListObjectsV2(ctx, &s3.ListObjectsV2Input{Bucket: aws.String(bucket.Name), ContinuationToken: token})
		}()
		if err != nil {
			return objects, err
		}
		if out == nil {
			return objects, errors.New("missing list response")
		}
		for _, obj := range out.Contents {
			if obj.Key == nil || obj.Size == nil || *obj.Size < 0 {
				return objects, errors.New("invalid object in list response")
			}
			if _, exists := objects[*obj.Key]; exists {
				return objects, fmt.Errorf("duplicate listed key %q", *obj.Key)
			}
			objects[*obj.Key] = *obj.Size
		}
		if !aws.ToBool(out.IsTruncated) {
			return objects, nil
		}
		next := aws.ToString(out.NextContinuationToken)
		if next == "" || seen[next] {
			return objects, errors.New("invalid or repeated list continuation token")
		}
		seen[next] = true
		token = aws.String(next)
	}
}

type snapshot struct {
	info   *s3.GetObjectOutput
	size   int64
	digest []byte
	tags   string
}

var errMissingObject = errors.New("object not found")

func read(ctx context.Context, bucket Bucket, key string, timeout time.Duration) (snapshot, error) {
	var snap snapshot
	err := func() error {
		// Do not cancel this context at GetObject's return: it owns the body too.
		ctx, cancel := context.WithTimeout(ctx, timeout)
		defer cancel()
		out, err := bucket.Client.GetObject(ctx, &s3.GetObjectInput{Bucket: aws.String(bucket.Name), Key: aws.String(key)})
		if err != nil {
			if is404(err) {
				return fmt.Errorf("%w: %w", errMissingObject, err)
			}
			return err
		}
		if out == nil || out.Body == nil {
			return errors.New("missing GET body")
		}
		defer out.Body.Close()
		h := sha256.New()
		n, err := io.Copy(h, out.Body)
		if err != nil {
			return fmt.Errorf("read GET body: %w", err)
		}
		if err := ctx.Err(); err != nil {
			return err
		}
		if out.ContentLength != nil && n != *out.ContentLength {
			return errors.New("GET body length differs from Content-Length")
		}
		snap = snapshot{info: out, size: n, digest: h.Sum(nil)}
		return nil
	}()
	if err != nil {
		return snap, err
	}
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	tags, err := bucket.Client.GetObjectTagging(ctx, &s3.GetObjectTaggingInput{Bucket: aws.String(bucket.Name), Key: aws.String(key)})
	if err != nil {
		return snap, fmt.Errorf("read object tags (cannot safely omit tags): %w", err)
	}
	if tags == nil {
		return snap, errors.New("missing object tag response")
	}
	values := url.Values{}
	for _, tag := range tags.TagSet {
		if tag.Key == nil || tag.Value == nil || values.Has(*tag.Key) {
			return snap, errors.New("invalid or duplicate object tag")
		}
		values.Set(*tag.Key, *tag.Value)
	}
	snap.tags = values.Encode()
	return snap, nil
}

func same(a, b snapshot) bool {
	return a.size == b.size && bytes.Equal(a.digest, b.digest) && a.tags == b.tags && attributesEqual(a.info, b.info)
}

func attributesEqual(a, b *s3.GetObjectOutput) bool {
	return aws.ToString(a.ContentType) == aws.ToString(b.ContentType) &&
		aws.ToString(a.CacheControl) == aws.ToString(b.CacheControl) &&
		aws.ToString(a.ContentDisposition) == aws.ToString(b.ContentDisposition) &&
		aws.ToString(a.ContentEncoding) == aws.ToString(b.ContentEncoding) &&
		aws.ToString(a.ContentLanguage) == aws.ToString(b.ContentLanguage) &&
		aws.ToTime(a.Expires).Equal(aws.ToTime(b.Expires)) &&
		maps.Equal(a.Metadata, b.Metadata)
}

type digestReader struct {
	reader io.Reader
	hash   hash.Hash
	n      int64
}

func (r *digestReader) Read(p []byte) (int, error) {
	n, err := r.reader.Read(p)
	_, _ = r.hash.Write(p[:n])
	r.n += int64(n)
	return n, err
}

func copyObject(ctx context.Context, source, target Bucket, key string, expected snapshot, timeout time.Duration) error {
	getCtx, cancelGet := context.WithTimeout(ctx, timeout)
	defer cancelGet()
	out, err := source.Client.GetObject(getCtx, &s3.GetObjectInput{Bucket: aws.String(source.Name), Key: aws.String(key)})
	if err != nil {
		return fmt.Errorf("open source stream: %w", err)
	}
	if out == nil || out.Body == nil {
		return errors.New("missing source GET body")
	}
	defer out.Body.Close()
	if !attributesEqual(out, expected.info) {
		return errors.New("source attributes changed during migration")
	}
	if out.ContentLength != nil && *out.ContentLength != expected.size {
		return errors.New("source length changed during migration")
	}
	stream := &digestReader{reader: out.Body, hash: sha256.New()}
	input := &s3.PutObjectInput{
		Bucket: aws.String(target.Name), Key: aws.String(key), Body: stream,
		ContentLength: aws.Int64(expected.size), ContentType: out.ContentType,
		CacheControl: out.CacheControl, ContentDisposition: out.ContentDisposition,
		ContentEncoding: out.ContentEncoding, ContentLanguage: out.ContentLanguage,
		Expires: out.Expires, Metadata: out.Metadata,
	}
	if expected.tags != "" {
		input.Tagging = aws.String(expected.tags)
	}
	putCtx, cancelPut := context.WithTimeout(ctx, timeout)
	defer cancelPut()
	_, err = target.Client.PutObject(putCtx, input, func(options *s3.Options) {
		options.RequestChecksumCalculation = aws.RequestChecksumCalculationWhenRequired
		options.APIOptions = append(options.APIOptions, v4.SwapComputePayloadSHA256ForUnsignedPayloadMiddleware)
	})
	if err != nil {
		return fmt.Errorf("put target stream: %w", err)
	}
	consumed := stream.n
	// Ensure EOF even when an HTTP transport consumes exactly Content-Length.
	if _, err := io.Copy(io.Discard, stream); err != nil {
		return fmt.Errorf("finish source stream: %w", err)
	}
	if err := getCtx.Err(); err != nil {
		return err
	}
	if err := putCtx.Err(); err != nil {
		return err
	}
	if consumed != expected.size || stream.n != expected.size || !bytes.Equal(stream.hash.Sum(nil), expected.digest) {
		return errors.New("source stream changed or PUT did not consume the complete body")
	}
	return nil
}

func inventory(ctx context.Context, source, target Bucket, timeout time.Duration, summary *Summary) (map[string]int64, map[string]int64, error) {
	if err := prepare(ctx, source, target, timeout); err != nil {
		return nil, nil, err
	}
	src, err := list(ctx, source, timeout)
	summary.SourceObjects = len(src)
	if err != nil {
		return nil, nil, fmt.Errorf("list source: %w", err)
	}
	dst, err := list(ctx, target, timeout)
	summary.TargetObjects = len(dst)
	if err != nil {
		return nil, nil, fmt.Errorf("list target: %w", err)
	}
	return src, dst, nil
}

func keys(objects map[string]int64) []string {
	result := make([]string, 0, len(objects))
	for key := range objects {
		result = append(result, key)
	}
	sort.Strings(result)
	return result
}

// Migrate only writes current objects to the target. Extra target keys are left
// untouched; use Verify to require exact equality after a migration.
func Migrate(ctx context.Context, source, target Bucket, timeout time.Duration) (summary Summary, err error) {
	src, _, err := inventory(ctx, source, target, timeout, &summary)
	if err != nil {
		return summary, err
	}
	for _, key := range keys(src) {
		s, err := read(ctx, source, key, timeout)
		if err != nil {
			return summary, fmt.Errorf("read source %q: %w", key, err)
		}
		if s.size != src[key] {
			return summary, fmt.Errorf("source %q changed since listing", key)
		}
		t, err := read(ctx, target, key, timeout)
		if err == nil && same(s, t) {
			summary.Skipped++
			summary.Bytes += s.size
			continue
		}
		if err != nil && !errors.Is(err, errMissingObject) {
			return summary, fmt.Errorf("read target %q: %w", key, err)
		}
		if err := copyObject(ctx, source, target, key, s, timeout); err != nil {
			return summary, fmt.Errorf("copy %q: %w", key, err)
		}
		t, err = read(ctx, target, key, timeout)
		if err != nil {
			return summary, fmt.Errorf("read back target %q: %w", key, err)
		}
		if !same(s, t) {
			return summary, fmt.Errorf("target %q failed size, SHA256, metadata, or tag verification", key)
		}
		summary.Copied++
		summary.Bytes += s.size
	}
	return summary, nil
}

// Verify compares the exact current key set and complete GET bodies, never ETags.
func Verify(ctx context.Context, source, target Bucket, timeout time.Duration) (summary Summary, err error) {
	src, dst, err := inventory(ctx, source, target, timeout, &summary)
	if err != nil {
		return summary, err
	}
	for _, key := range keys(dst) {
		if _, exists := src[key]; !exists {
			return summary, fmt.Errorf("extra target key %q", key)
		}
	}
	for _, key := range keys(src) {
		size, exists := dst[key]
		if !exists {
			return summary, fmt.Errorf("missing target key %q", key)
		}
		if src[key] != size {
			return summary, fmt.Errorf("size mismatch for %q", key)
		}
		s, err := read(ctx, source, key, timeout)
		if err != nil {
			return summary, fmt.Errorf("read source %q: %w", key, err)
		}
		t, err := read(ctx, target, key, timeout)
		if err != nil {
			return summary, fmt.Errorf("read target %q: %w", key, err)
		}
		if s.size != src[key] || t.size != size || !same(s, t) {
			return summary, fmt.Errorf("size, SHA256, metadata, or tag mismatch for %q", key)
		}
		summary.Verified++
		summary.Bytes += s.size
	}
	return summary, nil
}
