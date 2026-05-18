package main

import (
	"context"
	"crypto/md5"
	"encoding/base64"
	"fmt"
	"log"
	"net/http"
	"os"
	"strings"

	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/config"
	"github.com/aws/aws-sdk-go-v2/credentials"
	"github.com/aws/aws-sdk-go-v2/service/s3"
	"github.com/aws/aws-sdk-go-v2/service/s3/types"
	"github.com/aws/smithy-go/logging"
	"github.com/aws/smithy-go/middleware"
	smithy_http "github.com/aws/smithy-go/transport/http"
	"github.com/joho/godotenv"
)

type gcsHTTPClient struct {
	client *http.Client
}

func (c *gcsHTTPClient) Do(req *http.Request) (*http.Response, error) {
	// Removed explicit `Do` injection; moving to middleware.

	resp, err := c.client.Do(req)
	if err == nil && resp != nil {
		if gen := resp.Header.Get("x-goog-generation"); gen != "" {
			resp.Header.Set("x-amz-version-id", gen)
		}
	}
	return resp, err
}

func main() {
	// Load .env from root
	err := godotenv.Load("../../.env")
	if err != nil {
		log.Println("No .env file found, relying on environment variables")
	}

	accessKey := os.Getenv("AWS_ACCESS_KEY_ID")
	secretKey := os.Getenv("AWS_SECRET_ACCESS_KEY")
	endpoint := os.Getenv("AWS_ENDPOINT_URL")
	region := os.Getenv("AWS_REGION")
	bucket := os.Getenv("TEST_BUCKET")

	if accessKey == "" || secretKey == "" || endpoint == "" || bucket == "" {
		log.Fatal("Missing required environment variables")
	}

	// [1] Load Config
	cfg, err := config.LoadDefaultConfig(context.TODO(),
		config.WithRegion(region),
		config.WithCredentialsProvider(credentials.NewStaticCredentialsProvider(accessKey, secretKey, "")),
		config.WithLogger(logging.NewStandardLogger(os.Stdout)),
		config.WithClientLogMode(aws.LogSigning|aws.LogRetries|aws.LogRequestWithBody|aws.LogResponseWithBody),
		// Newly added in SDK v1.73.0+ to resolve GCS/S3-emulator checksum incompatibilities
		config.WithRequestChecksumCalculation(aws.RequestChecksumCalculationWhenRequired),
		config.WithResponseChecksumValidation(aws.ResponseChecksumValidationWhenRequired),
		config.WithHTTPClient(&gcsHTTPClient{client: http.DefaultClient}),
	)
	if err != nil {
		log.Fatal(err)
	}

	// [2] S3 Client with Custom Endpoint & PathStyle
	svc := s3.NewFromConfig(cfg, func(o *s3.Options) {
		o.BaseEndpoint = aws.String(endpoint)
		o.UsePathStyle = true
		o.APIOptions = append(o.APIOptions, func(stack *middleware.Stack) error {
			// 1. Force remove the middleware that adds/signs Accept-Encoding: identity
			// This resolves GCS 403 Sig Mismatches for modern Go SDK.
			_, _ = stack.Finalize.Remove("DisableAcceptEncodingGzip")

			// 2. Custom Build Middleware for Go-SDK-specific query parameter stripping (GCS incompatibility)
			if err := stack.Build.Add(middleware.BuildMiddlewareFunc("GCSParamFix", func(
				ctx context.Context, in middleware.BuildInput, next middleware.BuildHandler,
			) (out middleware.BuildOutput, metadata middleware.Metadata, err error) {
				req, ok := in.Request.(*smithy_http.Request)
				if ok {
					// Remove Go V2 internal query params (like x-id=ListBuckets)
					q := req.URL.Query()
					q.Del("x-id")
					req.URL.RawQuery = q.Encode()

					// Ensure user-agent is clean
					req.Header.Del("User-Agent")
				}
				return next.HandleBuild(ctx, in)
			}), middleware.After); err != nil {
				return err
			}

			// 3. GCS VersionId Compatibility: Header Injection into Build (Before Signing)
			if err := stack.Build.Add(middleware.BuildMiddlewareFunc("GCSVersionInterop", func(
				ctx context.Context, in middleware.BuildInput, next middleware.BuildHandler,
			) (out middleware.BuildOutput, metadata middleware.Metadata, err error) {
				opName := middleware.GetOperationName(ctx)
				log.Printf("[GCSVersionInterop] Hook Operation: %q", opName)
				if req, ok := in.Request.(*smithy_http.Request); ok {
					if opName == "ListObjectVersions" {
						log.Printf("[GCSVersionInterop] ✅ Operation matched! Injecting x-amz-interop-list-objects-format")
						req.Header.Set("x-amz-interop-list-objects-format", "enabled")
					}
				}
				return next.HandleBuild(ctx, in)
			}), middleware.After); err != nil {
				return err
			}

			return nil
		})
	})

	// [L] Legacy
	testListBuckets(svc)

	// [1] Put, Get, Head, Delete (Standard)
	testPutGetHeadDelete(svc, bucket)

	testPresignedURL(svc, bucket, cfg, endpoint)

	// [2] Copy
	testCopyObject(svc, bucket)

	// [3] Restore
	testRestoreObject(svc, bucket)

	// [4-6] List
	testListObjects(svc, bucket)

	// [7-13] Multipart
	testMultipartLifecycle(svc, bucket)

	// [X] Storage Classes
	testStorageClasses(svc, bucket)
	testAbortMultipart(svc, bucket)
	testMultiObjectDelete(svc, bucket)

	cleanup(svc, bucket)
}

func testListBuckets(svc *s3.Client) {
	fmt.Println("\n=== [L] ListBuckets ===")
	result, err := svc.ListBuckets(context.TODO(), &s3.ListBucketsInput{})
	if err != nil {
		fmt.Printf("❌ Failed: %v\n", err)
		return
	}
	fmt.Printf("✅ Success: Found %d buckets.\n", len(result.Buckets))
}

func testPresignedURL(svc *s3.Client, bucket string, cfg config.Config, endpoint string) {
	fmt.Println("\n=== [L] Presigned URL (GET) ===")
	// In V2, we use a separate PresignClient
	pc := s3.NewPresignClient(svc)
	req, err := pc.PresignGetObject(context.TODO(), &s3.GetObjectInput{
		Bucket: aws.String(bucket),
		Key:    aws.String("test_data/put_v2.txt"),
	})
	if err != nil {
		fmt.Printf("❌ Failed to presign: %v\n", err)
		return
	}

	resp, err := http.Get(req.URL)
	if err != nil || resp.StatusCode != 200 {
		fmt.Printf("❌ Failed to access: %v (Status: %d)\n", err, resp.StatusCode)
		return
	}
	fmt.Println("✅ Success: Presigned URL validated.")
}

func testPutGetHeadDelete(svc *s3.Client, bucket string) {
	fmt.Println("\n=== [1] Put, Get, Head, Delete (MD5) ===")
	key := "test_data/put_v2.txt"
	content := "Simple Put V2 with MD5"

	hasher := md5.New()
	hasher.Write([]byte(content))
	md5Base64 := base64.StdEncoding.EncodeToString(hasher.Sum(nil))

	_, err := svc.PutObject(context.TODO(), &s3.PutObjectInput{
		Bucket:     aws.String(bucket),
		Key:        aws.String(key),
		Body:       strings.NewReader(content),
		ContentMD5: aws.String(md5Base64),
	})
	if err != nil {
		fmt.Printf("❌ Put Failed: %v\n", err)
		return
	}
	fmt.Println("✅ Put Success")

	_, err = svc.GetObject(context.TODO(), &s3.GetObjectInput{Bucket: aws.String(bucket), Key: aws.String(key)})
	if err != nil {
		fmt.Printf("❌ Get Failed: %v\n", err)
	} else {
		fmt.Println("✅ Get Success")
	}

	head, err := svc.HeadObject(context.TODO(), &s3.HeadObjectInput{Bucket: aws.String(bucket), Key: aws.String(key)})
	if err != nil {
		fmt.Printf("❌ Head Failed: %v\n", err)
	} else {
		vid := head.VersionId
		fmt.Printf("Detected VersionId: %v\n", aws.ToString(vid))
		if vid != nil {
			fmt.Println("✅ Success: VersionId correctly retrieved from headers.")
		} else {
			fmt.Println("❌ Failed: VersionId missing from HeadObject response.")
		}
	}
}

func testCopyObject(svc *s3.Client, bucket string) {
	fmt.Println("\n=== [2] CopyObject ===")
	src := bucket + "/test_data/put_v2.txt"
	dest := "test_data/copy_v2.txt"

	_, err := svc.CopyObject(context.TODO(), &s3.CopyObjectInput{
		Bucket:     aws.String(bucket),
		CopySource: aws.String(src),
		Key:        aws.String(dest),
	})
	if err != nil {
		fmt.Printf("❌ Failed: %v\n", err)
		return
	}
	fmt.Println("✅ Success")
}

func testRestoreObject(svc *s3.Client, bucket string) {
	fmt.Println("\n=== [3] Post Object Restore ===")
	_, err := svc.RestoreObject(context.TODO(), &s3.RestoreObjectInput{
		Bucket: aws.String(bucket),
		Key:    aws.String("test_data/put_v2.txt"),
		RestoreRequest: &types.RestoreRequest{
			Days: aws.Int32(1),
		},
	})
	if err != nil {
		fmt.Printf("❌ Expected Failure: %v\n", err)
		return
	}
	fmt.Println("✅ Success (Unexpected)")
}

func testListObjects(svc *s3.Client, bucket string) {
	fmt.Println("\n=== [4] ListObjects (V1) ===") // SDK V2 refers to this as ListObjects
	_, err := svc.ListObjects(context.TODO(), &s3.ListObjectsInput{Bucket: aws.String(bucket), MaxKeys: aws.Int32(5)})
	if err != nil {
		fmt.Printf("❌ V1 Failed: %v\n", err)
	} else {
		fmt.Println("✅ V1 Success")
	}

	fmt.Println("\n=== [5] ListObjectsV2 ===")
	_, err = svc.ListObjectsV2(context.TODO(), &s3.ListObjectsV2Input{Bucket: aws.String(bucket), MaxKeys: aws.Int32(5)})
	if err != nil {
		fmt.Printf("❌ V2 Failed: %v\n", err)
	} else {
		fmt.Println("✅ V2 Success")
	}

	fmt.Println("\n=== [6] ListObjectVersions ===")
	key := "test_data/version_v2.txt"
	fmt.Printf("--- Preparing multi-version object: %s ---\n", key)
	svc.PutObject(context.TODO(), &s3.PutObjectInput{Bucket: aws.String(bucket), Key: aws.String(key), Body: strings.NewReader("V1")})
	svc.PutObject(context.TODO(), &s3.PutObjectInput{Bucket: aws.String(bucket), Key: aws.String(key), Body: strings.NewReader("V2")})

	result, err := svc.ListObjectVersions(context.TODO(), &s3.ListObjectVersionsInput{Bucket: aws.String(bucket), Prefix: aws.String(key)})
	if err != nil {
		fmt.Printf("❌ Versions Failed: %v\n", err)
		return
	}
	count := 0
	for _, v := range result.Versions {
		if aws.ToString(v.Key) == key {
			vid := v.VersionId
			fmt.Printf("Found VersionId: %s\n", aws.ToString(vid))
			if vid != nil {
				count++
			}
		}
	}
	if count > 0 {
		fmt.Printf("✅ Success: Correctly parsed %d version IDs from GCS S3 XML.\n", count)
	} else {
		fmt.Println("❌ Failed: No Version IDs found in ListObjectVersions response.")
	}
}

func testMultipartLifecycle(svc *s3.Client, bucket string) {
	key := "test_data/multipart_v2.bin"
	fmt.Println("\n=== [7] Initiate Multipart Upload ===")
	createResp, err := svc.CreateMultipartUpload(context.TODO(), &s3.CreateMultipartUploadInput{
		Bucket: aws.String(bucket),
		Key:    aws.String(key),
	})
	if err != nil {
		fmt.Printf("❌ Failed: %v\n", err)
		return
	}
	uploadID := createResp.UploadId
	fmt.Printf("✅ Success. ID: %s\n", *uploadID)

	fmt.Println("\n=== [12] List Multipart Uploads ===")
	listUploadsResp, err := svc.ListMultipartUploads(context.TODO(), &s3.ListMultipartUploadsInput{Bucket: aws.String(bucket)})
	if err != nil {
		fmt.Printf("❌ Failed: %v\n", err)
	} else {
		fmt.Printf("✅ Success: Found %d active uploads.\n", len(listUploadsResp.Uploads))
	}

	fmt.Println("\n=== [8] Upload Part ===")
	partResp, err := svc.UploadPart(context.TODO(), &s3.UploadPartInput{
		Bucket:     aws.String(bucket),
		Key:        aws.String(key),
		UploadId:   uploadID,
		PartNumber: aws.Int32(1),
		Body:       strings.NewReader("Part 1 Content V2"),
	})
	if err != nil {
		fmt.Printf("❌ Failed: %v\n", err)
		svc.AbortMultipartUpload(context.TODO(), &s3.AbortMultipartUploadInput{Bucket: aws.String(bucket), Key: aws.String(key), UploadId: uploadID})
		return
	}
	fmt.Println("✅ Success")

	fmt.Println("\n=== [11] List Parts ===")
	_, err = svc.ListParts(context.TODO(), &s3.ListPartsInput{Bucket: aws.String(bucket), Key: aws.String(key), UploadId: uploadID})
	if err != nil {
		fmt.Printf("❌ Failed: %v\n", err)
	} else {
		fmt.Println("✅ Success")
	}

	fmt.Println("\n=== [13] Upload Part Copy ===")
	_, err = svc.UploadPartCopy(context.TODO(), &s3.UploadPartCopyInput{
		Bucket:     aws.String(bucket),
		Key:        aws.String(key),
		UploadId:   uploadID,
		PartNumber: aws.Int32(2),
		CopySource: aws.String(bucket + "/test_data/put_v2.txt"),
	})
	if err != nil {
		fmt.Printf("❌ Expected Failure: %v\n", err)
	} else {
		fmt.Println("✅ Success (Unexpected)")
	}

	fmt.Println("\n=== [9] Complete Multipart Upload ===")
	_, err = svc.CompleteMultipartUpload(context.TODO(), &s3.CompleteMultipartUploadInput{
		Bucket:   aws.String(bucket),
		Key:      aws.String(key),
		UploadId: uploadID,
		MultipartUpload: &types.CompletedMultipartUpload{
			Parts: []types.CompletedPart{
				{ETag: partResp.ETag, PartNumber: aws.Int32(1)},
			},
		},
	})
	if err != nil {
		fmt.Printf("❌ Failed: %v\n", err)
	} else {
		fmt.Println("✅ Success")
	}
}

func testAbortMultipart(svc *s3.Client, bucket string) {
	fmt.Println("\n=== [10] Explicit Abort Multipart Upload ===")
	key := "test_data/abort_v2.bin"
	createResp, err := svc.CreateMultipartUpload(context.TODO(), &s3.CreateMultipartUploadInput{Bucket: aws.String(bucket), Key: aws.String(key)})
	if err != nil || createResp == nil {
		fmt.Printf("❌ Failed to initiate abort test: %v\n", err)
		return
	}
	_, err = svc.AbortMultipartUpload(context.TODO(), &s3.AbortMultipartUploadInput{
		Bucket:   aws.String(bucket),
		Key:      aws.String(key),
		UploadId: createResp.UploadId,
	})
	if err != nil {
		fmt.Printf("❌ Failed: %v\n", err)
	} else {
		fmt.Println("✅ Success: Multipart upload aborted.")
	}
}

func testMultiObjectDelete(svc *s3.Client, bucket string) {
	fmt.Println("\n=== [NEW] Multi-Object Delete ===")
	keys := []string{
		"test_data/multi_del_go_1.txt",
		"test_data/multi_del_go_2.txt",
		"test_data/multi_del_go_3.txt",
	}

	fmt.Println("--- Seeding objects for batch deletion ---")
	for _, k := range keys {
		svc.PutObject(context.TODO(), &s3.PutObjectInput{
			Bucket: aws.String(bucket),
			Key:    aws.String(k),
			Body:   strings.NewReader("DeleteMeGo"),
		})
	}

	var objIds []types.ObjectIdentifier
	for _, k := range keys {
		objIds = append(objIds, types.ObjectIdentifier{Key: aws.String(k)})
	}

	resp, err := svc.DeleteObjects(context.TODO(), &s3.DeleteObjectsInput{
		Bucket: aws.String(bucket),
		Delete: &types.Delete{
			Objects: objIds,
			Quiet:   aws.Bool(false),
		},
	})

	if err != nil {
		fmt.Printf("❌ Failed: Operation rejected by GCS. %v\n", err)
		return
	}

	if resp != nil && len(resp.Deleted) == len(keys) {
		fmt.Printf("✅ Success: Go V2 Multi-Object Delete (DeleteObjects) removed %d objects.\n", len(resp.Deleted))
	} else {
		fmt.Printf("❌ Failed: Batch deletion incomplete. Errors: %v\n", resp.Errors)
	}
}


func testStorageClasses(svc *s3.Client, bucket string) {
	fmt.Println("\n=== [X] AWS Storage Classes (Enums) Compatibility ===")
	classes := []types.StorageClass{types.StorageClassStandardIa, types.StorageClassGlacier}
	for _, sc := range classes {
		_, err := svc.PutObject(context.TODO(), &s3.PutObjectInput{
			Bucket:       aws.String(bucket),
			Key:          aws.String("test_data/storage_class_aws_" + string(sc) + ".txt"),
			Body:         strings.NewReader("Storage Class " + string(sc)),
			StorageClass: sc,
		})
		if err != nil {
			fmt.Printf("❌ Failed for %s: %v\n", string(sc), err)
		} else {
			fmt.Printf("✅ Success for %s\n", string(sc))
		}
	}

	fmt.Println("\n=== [X] GCS Native Storage Classes (Strings) Verification ===")
	gcsClasses := []string{"NEARLINE", "COLDLINE", "ARCHIVE"}
	for _, sc := range gcsClasses {
		_, err := svc.PutObject(context.TODO(), &s3.PutObjectInput{
			Bucket:       aws.String(bucket),
			Key:          aws.String("test_data/storage_class_gcs_" + sc + ".txt"),
			Body:         strings.NewReader("GCS Class " + sc),
			StorageClass: types.StorageClass(sc),
		})
		if err != nil {
			fmt.Printf("❌ Failed for %s: %v\n", sc, err)
		} else {
			fmt.Printf("✅ Success for %s\n", sc)
		}
	}
}

func cleanup(svc *s3.Client, bucket string) {
	fmt.Println("\n--- Cleaning up ---")
	keys := []string{
		"test_data/checksum_v2.txt",
		"test_data/put_v2.txt",
		"test_data/copy_v2.txt",
		"test_data/multipart_v2.bin",
		"test_data/abort_v2.bin",
		"test_data/version_v2.txt",
	}
	for _, k := range keys {
		svc.DeleteObject(context.TODO(), &s3.DeleteObjectInput{Bucket: aws.String(bucket), Key: aws.String(k)})
	}
}
