package storageadmin

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/url"
	"reflect"
	"sort"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/aws/signer/v4"
	"github.com/aws/aws-sdk-go-v2/service/s3"
	"github.com/aws/aws-sdk-go-v2/service/s3/types"
	"github.com/aws/smithy-go"
	"github.com/aws/smithy-go/middleware"
)

type statusError struct{ status int }

func (e statusError) Error() string       { return fmt.Sprintf("HTTP %d", e.status) }
func (e statusError) HTTPStatusCode() int { return e.status }

func apiError(code string) error { return &smithy.GenericAPIError{Code: code, Message: code} }

type object struct {
	body string
	info s3.GetObjectOutput
	tags []types.Tag
}

func obj(body string) object {
	return object{body: body, info: s3.GetObjectOutput{ContentType: aws.String("image/png"), ETag: aws.String("not-a-content-checksum")}}
}

type fakeClient struct {
	t        *testing.T
	objects  map[string]object
	fail     map[string]error
	calls    []string
	version  types.BucketVersioningStatus
	lock     *types.ObjectLockConfiguration
	pageSize int
	pages    []*s3.ListObjectsV2Output
	page     int
	tokens   []string
	created  *s3.CreateBucketInput
	policy   string
	puts     []string
	getBody  func(context.Context, string, object) io.ReadCloser
	afterPut func(string, object) object
}

func fake(t *testing.T, objects map[string]object) *fakeClient {
	if objects == nil {
		objects = map[string]object{}
	}
	return &fakeClient{t: t, objects: objects, fail: map[string]error{}, pageSize: 1}
}

func (f *fakeClient) call(ctx context.Context, op string) error {
	f.t.Helper()
	f.calls = append(f.calls, op)
	if _, ok := ctx.Deadline(); !ok {
		f.t.Errorf("%s has no finite deadline", op)
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	return f.fail[op]
}

func (f *fakeClient) HeadBucket(ctx context.Context, _ *s3.HeadBucketInput, _ ...func(*s3.Options)) (*s3.HeadBucketOutput, error) {
	return &s3.HeadBucketOutput{}, f.call(ctx, "head")
}

func (f *fakeClient) CreateBucket(ctx context.Context, in *s3.CreateBucketInput, _ ...func(*s3.Options)) (*s3.CreateBucketOutput, error) {
	f.created = in
	return &s3.CreateBucketOutput{}, f.call(ctx, "create")
}

func (f *fakeClient) PutBucketPolicy(ctx context.Context, in *s3.PutBucketPolicyInput, _ ...func(*s3.Options)) (*s3.PutBucketPolicyOutput, error) {
	f.policy = aws.ToString(in.Policy)
	return &s3.PutBucketPolicyOutput{}, f.call(ctx, "policy")
}

func (f *fakeClient) GetBucketVersioning(ctx context.Context, _ *s3.GetBucketVersioningInput, _ ...func(*s3.Options)) (*s3.GetBucketVersioningOutput, error) {
	return &s3.GetBucketVersioningOutput{Status: f.version}, f.call(ctx, "version")
}

func (f *fakeClient) GetObjectLockConfiguration(ctx context.Context, _ *s3.GetObjectLockConfigurationInput, _ ...func(*s3.Options)) (*s3.GetObjectLockConfigurationOutput, error) {
	if err := f.call(ctx, "lock"); err != nil {
		return nil, err
	}
	if f.lock == nil {
		return nil, apiError("ObjectLockConfigurationNotFoundError")
	}
	return &s3.GetObjectLockConfigurationOutput{ObjectLockConfiguration: f.lock}, nil
}

func (f *fakeClient) ListObjectsV2(ctx context.Context, in *s3.ListObjectsV2Input, _ ...func(*s3.Options)) (*s3.ListObjectsV2Output, error) {
	if err := f.call(ctx, "list"); err != nil {
		return nil, err
	}
	f.tokens = append(f.tokens, aws.ToString(in.ContinuationToken))
	if f.pages != nil {
		if f.page >= len(f.pages) {
			f.t.Fatal("unexpected additional list page")
		}
		out := f.pages[f.page]
		f.page++
		return out, nil
	}
	var names []string
	for key := range f.objects {
		names = append(names, key)
	}
	sort.Strings(names)
	start, _ := strconv.Atoi(aws.ToString(in.ContinuationToken))
	end := min(start+f.pageSize, len(names))
	out := &s3.ListObjectsV2Output{}
	for _, key := range names[start:end] {
		out.Contents = append(out.Contents, types.Object{Key: aws.String(key), Size: aws.Int64(int64(len(f.objects[key].body)))})
	}
	if end < len(names) {
		out.IsTruncated = aws.Bool(true)
		out.NextContinuationToken = aws.String(strconv.Itoa(end))
	}
	return out, nil
}

func (f *fakeClient) GetObject(ctx context.Context, in *s3.GetObjectInput, _ ...func(*s3.Options)) (*s3.GetObjectOutput, error) {
	key := aws.ToString(in.Key)
	if err := f.call(ctx, "get:"+key); err != nil {
		return nil, err
	}
	o, exists := f.objects[key]
	if !exists {
		return nil, statusError{404}
	}
	info := o.info
	info.ContentLength = aws.Int64(int64(len(o.body)))
	info.Body = io.NopCloser(strings.NewReader(o.body))
	if f.getBody != nil {
		info.Body = f.getBody(ctx, key, o)
	}
	return &info, nil
}

func (f *fakeClient) GetObjectTagging(ctx context.Context, in *s3.GetObjectTaggingInput, _ ...func(*s3.Options)) (*s3.GetObjectTaggingOutput, error) {
	key := aws.ToString(in.Key)
	return &s3.GetObjectTaggingOutput{TagSet: f.objects[key].tags}, f.call(ctx, "tags:"+key)
}

func (f *fakeClient) PutObject(ctx context.Context, in *s3.PutObjectInput, options ...func(*s3.Options)) (*s3.PutObjectOutput, error) {
	key := aws.ToString(in.Key)
	f.puts = append(f.puts, key)
	if err := f.call(ctx, "put:"+key); err != nil {
		return nil, err
	}
	if _, seekable := in.Body.(io.Seeker); seekable {
		f.t.Error("migration should supply a non-seekable stream")
	}
	var config s3.Options
	for _, option := range options {
		option(&config)
	}
	if config.RequestChecksumCalculation != aws.RequestChecksumCalculationWhenRequired {
		f.t.Error("streaming PUT must disable optional request checksums")
	}
	stack := middleware.NewStack("test", nil)
	if err := stack.Finalize.Add(&v4.ComputePayloadSHA256{}, middleware.After); err != nil {
		f.t.Fatal(err)
	}
	for _, option := range config.APIOptions {
		if err := option(stack); err != nil {
			f.t.Fatal(err)
		}
	}
	m, ok := stack.Finalize.Get((&v4.ComputePayloadSHA256{}).ID())
	if _, unsigned := m.(*v4.UnsignedPayload); !ok || !unsigned {
		f.t.Error("streaming PUT must use unsigned payload middleware")
	}
	body, err := io.ReadAll(in.Body)
	if err != nil {
		return nil, err
	}
	if int64(len(body)) != aws.ToInt64(in.ContentLength) {
		return nil, errors.New("unexpected PUT length")
	}
	o := object{body: string(body), info: s3.GetObjectOutput{
		ContentType: in.ContentType, CacheControl: in.CacheControl, ContentDisposition: in.ContentDisposition,
		ContentEncoding: in.ContentEncoding, ContentLanguage: in.ContentLanguage, Expires: in.Expires, Metadata: in.Metadata,
	}}
	values, err := url.ParseQuery(aws.ToString(in.Tagging))
	if err != nil {
		f.t.Fatal(err)
	}
	for key, vals := range values {
		o.tags = append(o.tags, types.Tag{Key: aws.String(key), Value: aws.String(vals[0])})
	}
	if f.afterPut != nil {
		o = f.afterPut(key, o)
	}
	f.objects[key] = o
	return &s3.PutObjectOutput{}, nil
}

func buckets(src, dst *fakeClient) (Bucket, Bucket) {
	return Bucket{Client: src, Endpoint: "http://source:9000", Name: "media", Region: "us-east-1"},
		Bucket{Client: dst, Endpoint: "http://target:9000", Name: "media", Region: "us-east-1"}
}

func TestInitOnlyCreatesOn404AndPolicyOnlyAllowsGetObject(t *testing.T) {
	for _, tc := range []struct {
		name            string
		err             error
		create, wantErr bool
	}{
		{"exists", nil, false, false}, {"missing", statusError{404}, true, false},
		{"forbidden", statusError{403}, false, true}, {"server", statusError{500}, false, true},
		{"network", errors.New("network"), false, true}, {"no-http-status", apiError("NoSuchBucket"), false, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			f := fake(t, nil)
			f.fail["head"] = tc.err
			_, target := buckets(fake(t, nil), f)
			err := Init(context.Background(), target, time.Second)
			if (err != nil) != tc.wantErr || (f.created != nil) != tc.create {
				t.Fatalf("err=%v created=%v", err, f.created)
			}
			if tc.wantErr {
				if f.policy != "" {
					t.Fatal("policy changed after failed head")
				}
				return
			}
			var policy struct {
				Version   string
				Statement []struct {
					Effect, Principal string
					Action, Resource  []string
				}
			}
			if err := json.Unmarshal([]byte(f.policy), &policy); err != nil {
				t.Fatal(err)
			}
			if policy.Version != "2012-10-17" || len(policy.Statement) != 1 {
				t.Fatalf("policy: %s", f.policy)
			}
			s := policy.Statement[0]
			if s.Effect != "Allow" || s.Principal != "*" || !reflect.DeepEqual(s.Action, []string{"s3:GetObject"}) || !reflect.DeepEqual(s.Resource, []string{"arn:aws:s3:::media/*"}) {
				t.Fatalf("unsafe policy: %s", f.policy)
			}
			// A subsequent init is safe and reapplies the same narrow policy.
			f.fail["head"] = nil
			before := f.policy
			if err := Init(context.Background(), target, time.Second); err != nil || f.policy != before {
				t.Fatalf("repeat init: %v", err)
			}
		})
	}
}

func TestInitRegionAndWriteFailures(t *testing.T) {
	for _, region := range []string{"us-east-1", "eu-west-1"} {
		f := fake(t, nil)
		f.fail["head"] = statusError{404}
		_, target := buckets(fake(t, nil), f)
		target.Region = region
		if err := Init(context.Background(), target, time.Second); err != nil {
			t.Fatal(err)
		}
		if region == "us-east-1" && f.created.CreateBucketConfiguration != nil {
			t.Fatal("us-east-1 should omit constraint")
		}
		if region != "us-east-1" && string(f.created.CreateBucketConfiguration.LocationConstraint) != region {
			t.Fatal("missing region constraint")
		}
	}
	for _, op := range []string{"create", "policy"} {
		f := fake(t, nil)
		f.fail["head"], f.fail[op] = statusError{404}, errors.New("denied")
		_, target := buckets(fake(t, nil), f)
		if err := Init(context.Background(), target, time.Second); err == nil {
			t.Fatalf("%s failure ignored", op)
		}
		if op == "create" && f.policy != "" {
			t.Fatal("policy changed after failed create")
		}
	}
}

func TestPreflightFailsClosedOnBothBuckets(t *testing.T) {
	for _, side := range []string{"source", "target"} {
		for _, tc := range []struct {
			name      string
			configure func(*fakeClient)
		}{
			{"enabled", func(f *fakeClient) { f.version = types.BucketVersioningStatusEnabled }},
			{"suspended", func(f *fakeClient) { f.version = types.BucketVersioningStatusSuspended }},
			{"version-api", func(f *fakeClient) { f.fail["version"] = apiError("NotImplemented") }},
			{"locked", func(f *fakeClient) {
				f.lock = &types.ObjectLockConfiguration{ObjectLockEnabled: types.ObjectLockEnabledEnabled}
			}},
			{"lock-denied", func(f *fakeClient) { f.fail["lock"] = apiError("AccessDenied") }},
			{"lock-not-implemented", func(f *fakeClient) { f.fail["lock"] = apiError("NotImplemented") }},
			{"lock-generic-404", func(f *fakeClient) { f.fail["lock"] = statusError{404} }},
			{"head", func(f *fakeClient) { f.fail["head"] = statusError{404} }},
		} {
			t.Run(side+"/"+tc.name, func(t *testing.T) {
				src, dst := fake(t, nil), fake(t, nil)
				if side == "source" {
					tc.configure(src)
				} else {
					tc.configure(dst)
				}
				s, d := buckets(src, dst)
				for _, command := range []func(context.Context, Bucket, Bucket, time.Duration) (Summary, error){Migrate, Verify} {
					if _, err := command(context.Background(), s, d, time.Second); err == nil {
						t.Fatal("unsupported configuration accepted")
					}
				}
				for _, f := range []*fakeClient{src, dst} {
					for _, call := range f.calls {
						if call == "list" || call == "create" || call == "policy" || strings.HasPrefix(call, "put:") {
							t.Fatalf("work before preflight completed: %s", call)
						}
					}
				}
			})
		}
	}
}

func TestEmptyBucketsAndAllowedMissingLockCodes(t *testing.T) {
	for _, code := range []string{"ObjectLockConfigurationNotFoundError", "NoSuchObjectLockConfiguration"} {
		src, dst := fake(t, nil), fake(t, nil)
		src.fail["lock"], dst.fail["lock"] = apiError(code), apiError(code)
		s, d := buckets(src, dst)
		for _, command := range []func(context.Context, Bucket, Bucket, time.Duration) (Summary, error){Migrate, Verify} {
			summary, err := command(context.Background(), s, d, time.Second)
			if err != nil || summary != (Summary{}) {
				t.Fatalf("empty buckets: %+v %v", summary, err)
			}
		}
		if len(dst.puts) != 0 || dst.created != nil {
			t.Fatal("empty migration modified bucket")
		}
	}
}

func TestSameEndpointBucketNormalization(t *testing.T) {
	for _, endpoints := range [][2]string{{"http://EXAMPLE.test:80/", "http://example.test"}, {"https://example.test:443/", "https://EXAMPLE.test"}} {
		src, dst := fake(t, nil), fake(t, nil)
		s, d := buckets(src, dst)
		s.Endpoint, d.Endpoint = endpoints[0], endpoints[1]
		if _, err := Migrate(context.Background(), s, d, time.Second); err == nil {
			t.Fatal("same bucket accepted")
		}
		if len(src.calls) != 0 || len(dst.calls) != 0 {
			t.Fatal("same bucket contacted")
		}
		d.Name = "other-bucket"
		if _, err := Migrate(context.Background(), s, d, time.Second); err != nil {
			t.Fatalf("different bucket rejected: %v", err)
		}
	}
}

func TestMigratePagingResumeAttributesAndExtraTargetUntouched(t *testing.T) {
	rich := obj("fresh")
	rich.info.CacheControl, rich.info.ContentDisposition = aws.String("max-age=120"), aws.String("inline; filename=sample.png")
	rich.info.ContentEncoding, rich.info.ContentLanguage = aws.String("gzip"), aws.String("en")
	rich.info.Expires = aws.Time(time.Date(2030, 1, 1, 0, 0, 0, 0, time.UTC))
	rich.info.Metadata = map[string]string{"owner": "user", "custom": "value"}
	rich.tags = []types.Tag{{Key: aws.String("a &+=%"), Value: aws.String("x /+&%")}}
	src := fake(t, map[string]object{"a": obj("same"), "b": rich, "c": obj("new"), "z": obj("")})
	dst := fake(t, map[string]object{"a": obj("same"), "b": obj("stale"), "extra": obj("keep")})
	s, d := buckets(src, dst)
	summary, err := Migrate(context.Background(), s, d, time.Second)
	if err != nil {
		t.Fatal(err)
	}
	if summary != (Summary{SourceObjects: 4, TargetObjects: 3, Copied: 3, Skipped: 1, Bytes: 12}) {
		t.Fatalf("summary: %+v", summary)
	}
	if !reflect.DeepEqual(src.tokens, []string{"", "1", "2", "3"}) {
		t.Fatalf("pagination: %v", src.tokens)
	}
	if !reflect.DeepEqual(dst.puts, []string{"b", "c", "z"}) {
		t.Fatalf("puts: %v", dst.puts)
	}
	copied := dst.objects["b"]
	if !attributesEqual(&copied.info, &rich.info) {
		t.Fatal("metadata lost")
	}
	if dst.objects["extra"].body != "keep" || len(src.puts) != 0 || src.created != nil || dst.created != nil {
		t.Fatal("destructive operation")
	}
	summary, err = Migrate(context.Background(), s, d, time.Second)
	if err != nil || summary.Copied != 0 || summary.Skipped != 4 {
		t.Fatalf("resume: %+v %v", summary, err)
	}
	if _, err := Verify(context.Background(), s, d, time.Second); err == nil || !strings.Contains(err.Error(), "extra target") {
		t.Fatalf("extra key: %v", err)
	}
}

func TestResumeRepairsMetadataAndTags(t *testing.T) {
	for _, change := range []func(*object){
		func(o *object) { o.info.Metadata = map[string]string{"owner": "new"} },
		func(o *object) { o.tags = []types.Tag{{Key: aws.String("owner"), Value: aws.String("new")}} },
	} {
		o := obj("same")
		change(&o)
		src, dst := fake(t, map[string]object{"k": o}), fake(t, map[string]object{"k": obj("same")})
		s, d := buckets(src, dst)
		summary, err := Migrate(context.Background(), s, d, time.Second)
		if err != nil || summary.Copied != 1 || summary.Skipped != 0 {
			t.Fatalf("attribute repair: %+v %v", summary, err)
		}
	}
}

func TestMigratePartialFailureIsResumableAndFailFast(t *testing.T) {
	src := fake(t, map[string]object{"a": obj("first"), "b": obj("second"), "c": obj("third")})
	dst := fake(t, nil)
	dst.fail["put:b"] = errors.New("upload failed")
	s, d := buckets(src, dst)
	summary, err := Migrate(context.Background(), s, d, time.Second)
	if err == nil || summary.Copied != 1 || summary.Bytes != 5 || len(dst.objects) != 1 {
		t.Fatalf("partial failure: %+v %v", summary, err)
	}
	if !reflect.DeepEqual(dst.puts, []string{"a", "b"}) || len(src.puts) != 0 {
		t.Fatalf("not fail-fast: %v", dst.puts)
	}
	delete(dst.fail, "put:b")
	summary, err = Migrate(context.Background(), s, d, time.Second)
	if err != nil || summary.Skipped != 1 || summary.Copied != 2 {
		t.Fatalf("resume: %+v %v", summary, err)
	}
	summary, err = Verify(context.Background(), s, d, time.Second)
	if err != nil || summary.Verified != 3 || summary.Bytes != 16 {
		t.Fatalf("verify: %+v %v", summary, err)
	}
}

func TestVerifyExactKeysSizeAndEntireSHA256(t *testing.T) {
	prefix := strings.Repeat("same prefix", 8192)
	for _, tc := range []struct {
		name    string
		target  map[string]object
		wantErr string
	}{
		{"match", map[string]object{"k": obj(prefix + "A")}, ""},
		{"missing", nil, "missing target"},
		{"extra", map[string]object{"k": obj(prefix + "A"), "z": obj("")}, "extra target"},
		{"size", map[string]object{"k": obj("small")}, "size mismatch"},
		{"checksum-not-etag", map[string]object{"k": obj(prefix + "B")}, "SHA256"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			src, dst := fake(t, map[string]object{"k": obj(prefix + "A")}), fake(t, tc.target)
			s, d := buckets(src, dst)
			summary, err := Verify(context.Background(), s, d, time.Second)
			if tc.wantErr == "" {
				if err != nil || summary.Verified != 1 || summary.Bytes != int64(len(prefix)+1) {
					t.Fatalf("verify: %+v %v", summary, err)
				}
			} else if err == nil || !strings.Contains(err.Error(), tc.wantErr) {
				t.Fatalf("want %q, got %v", tc.wantErr, err)
			}
			if len(src.puts)+len(dst.puts) != 0 {
				t.Fatal("verify mutated objects")
			}
		})
	}
}

func TestReadbackDetectsCorruptionAndDroppedAttributes(t *testing.T) {
	for _, change := range []func(string, object) object{
		func(_ string, o object) object { o.body = "WRONG"; return o },
		func(_ string, o object) object { o.info.ContentType = aws.String("wrong/type"); return o },
		func(_ string, o object) object { o.tags = nil; return o },
	} {
		o := obj("right")
		o.tags = []types.Tag{{Key: aws.String("a"), Value: aws.String("b")}}
		src, dst := fake(t, map[string]object{"k": o}), fake(t, nil)
		dst.afterPut = change
		s, d := buckets(src, dst)
		summary, err := Migrate(context.Background(), s, d, time.Second)
		if err == nil || summary.Copied != 0 || !strings.Contains(err.Error(), "verification") {
			t.Fatalf("corruption missed: %+v %v", summary, err)
		}
	}
}

func TestTagErrorsAreNeverTreatedAsMissingObjects(t *testing.T) {
	for _, side := range []string{"source", "target"} {
		for _, failure := range []error{statusError{404}, apiError("NotImplemented"), apiError("AccessDenied")} {
			src, dst := fake(t, map[string]object{"k": obj("same")}), fake(t, map[string]object{"k": obj("same")})
			if side == "source" {
				src.fail["tags:k"] = failure
			} else {
				dst.fail["tags:k"] = failure
			}
			s, d := buckets(src, dst)
			if _, err := Migrate(context.Background(), s, d, time.Second); err == nil {
				t.Fatal("tag error ignored")
			}
			if len(dst.puts) != 0 {
				t.Fatal("tag error caused overwrite")
			}
		}
	}
}

func TestPaginationFailures(t *testing.T) {
	for _, pages := range [][]*s3.ListObjectsV2Output{
		{{IsTruncated: aws.Bool(true)}},
		{{IsTruncated: aws.Bool(true), NextContinuationToken: aws.String("repeat")}, {IsTruncated: aws.Bool(true), NextContinuationToken: aws.String("repeat")}},
		{{Contents: []types.Object{{Key: aws.String("k"), Size: aws.Int64(1)}}}, {Contents: []types.Object{{Key: aws.String("k"), Size: aws.Int64(1)}}}},
		{{Contents: []types.Object{{Key: aws.String("k")}}}},
	} {
		// Duplicate-key case needs a second page.
		if len(pages) == 2 && len(pages[0].Contents) != 0 {
			pages[0].IsTruncated, pages[0].NextContinuationToken = aws.Bool(true), aws.String("next")
		}
		src, dst := fake(t, nil), fake(t, nil)
		src.pages = pages
		s, d := buckets(src, dst)
		if _, err := Migrate(context.Background(), s, d, time.Second); err == nil {
			t.Fatal("malformed pagination accepted")
		}
		if len(dst.puts) != 0 {
			t.Fatal("write after listing failure")
		}
	}
}

type deadlineBody struct {
	ctx    context.Context
	closed bool
}

func (b *deadlineBody) Read([]byte) (int, error) { <-b.ctx.Done(); return 0, b.ctx.Err() }
func (b *deadlineBody) Close() error             { b.closed = true; return nil }

func TestGETDeadlineRemainsAliveThroughBody(t *testing.T) {
	src, dst := fake(t, map[string]object{"k": obj("body")}), fake(t, nil)
	var body *deadlineBody
	src.getBody = func(ctx context.Context, _ string, _ object) io.ReadCloser {
		if err := ctx.Err(); err != nil {
			t.Fatalf("GET context canceled before body: %v", err)
		}
		body = &deadlineBody{ctx: ctx}
		return body
	}
	s, d := buckets(src, dst)
	_, err := Migrate(context.Background(), s, d, 20*time.Millisecond)
	if !errors.Is(err, context.DeadlineExceeded) || body == nil || !body.closed {
		t.Fatalf("deadline/body cleanup: %v body=%+v", err, body)
	}
}

func TestBodyReadFailureAndCancellation(t *testing.T) {
	src, dst := fake(t, map[string]object{"k": obj("body")}), fake(t, nil)
	src.getBody = func(context.Context, string, object) io.ReadCloser { return io.NopCloser(strings.NewReader("shorter")) }
	s, d := buckets(src, dst)
	if _, err := Migrate(context.Background(), s, d, time.Second); err == nil || !strings.Contains(err.Error(), "Content-Length") {
		t.Fatalf("body truncation missed: %v", err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := Migrate(ctx, s, d, time.Second); !errors.Is(err, context.Canceled) {
		t.Fatalf("cancellation lost: %v", err)
	}
}
