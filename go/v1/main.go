package main

import (
	"crypto/md5"
	"encoding/base64"
	"fmt"
	"log"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/aws/aws-sdk-go/aws"
	"github.com/aws/aws-sdk-go/aws/credentials"
	"github.com/aws/aws-sdk-go/aws/request"
	"github.com/aws/aws-sdk-go/aws/session"
	"github.com/aws/aws-sdk-go/service/s3"
	"github.com/joho/godotenv"
)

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

	s3Config := &aws.Config{
		Credentials:      credentials.NewStaticCredentials(accessKey, secretKey, ""),
		Endpoint:         aws.String(endpoint),
		Region:           aws.String(region),
		S3ForcePathStyle: aws.Bool(true),
	}

	sess, err := session.NewSession(s3Config)
	if err != nil {
		log.Fatal(err)
	}

	// Manual Header Logging
	sess.Handlers.Send.PushBack(func(r *request.Request) {
		fmt.Printf("--- DEBUG: Request [%s] %s ---\n", r.Operation.Name, r.HTTPRequest.URL)
		for k, v := range r.HTTPRequest.Header {
			fmt.Printf("Request Header: %s: %v\n", k, v)
		}
	})

	// GCS VersionId Compatibility: Header Injection & Mapping
	// Request: Add interop header for Listing
	sess.Handlers.Build.PushBack(func(r *request.Request) {
		if r.Operation.Name == "ListObjectVersions" {
			r.HTTPRequest.Header.Set("x-amz-interop-list-objects-format", "enabled")
		}
	})

	// Response: Map x-goog-generation to x-amz-version-id
	// We use PushFront to ensure we run BEFORE the standard unmarshaller in the UnmarshalMeta phase
	sess.Handlers.UnmarshalMeta.PushFront(func(r *request.Request) {
		if r.HTTPResponse != nil {
			gen := r.HTTPResponse.Header.Get("x-goog-generation")
			if gen != "" {
				r.HTTPResponse.Header.Set("x-amz-version-id", gen)
			}
		}
	})

	svc := s3.New(sess)

	// [L] Legacy
	testListBuckets(svc)

	// [1] Put, Get, Head, Delete
	testPutGetHeadDelete(svc, bucket)

	testPresignedURL(svc, bucket)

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

func testListBuckets(svc *s3.S3) {
	fmt.Println("\n=== [L] ListBuckets ===")
	result, err := svc.ListBuckets(&s3.ListBucketsInput{})
	if err != nil {
		fmt.Printf("❌ Failed: %v\n", err)
		return
	}
	fmt.Printf("✅ Success: Found %d buckets.\n", len(result.Buckets))
}

func testPresignedURL(svc *s3.S3, bucket string) {
	fmt.Println("\n=== [L] Presigned URL (GET) ===")
	req, _ := svc.GetObjectRequest(&s3.GetObjectInput{
		Bucket: aws.String(bucket),
		Key:    aws.String("test_data/put_v1.txt"),
	})
	urlStr, err := req.Presign(15 * time.Minute)
	if err != nil {
		fmt.Printf("❌ Failed to presign: %v\n", err)
		return
	}

	resp, err := http.Get(urlStr)
	if err != nil || resp.StatusCode != 200 {
		fmt.Printf("❌ Failed to access: %v (Status: %d)\n", err, resp.StatusCode)
		return
	}
	fmt.Println("✅ Success: Presigned URL validated.")
}

func testPutGetHeadDelete(svc *s3.S3, bucket string) {
	fmt.Println("\n=== [1] Put, Get, Head, Delete (MD5) ===")
	key := "test_data/put_v1.txt"
	content := "Simple Put V1 with MD5"

	hasher := md5.New()
	hasher.Write([]byte(content))
	md5Base64 := base64.StdEncoding.EncodeToString(hasher.Sum(nil))

	// Put
	_, err := svc.PutObject(&s3.PutObjectInput{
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

	// Get
	_, err = svc.GetObject(&s3.GetObjectInput{
		Bucket: aws.String(bucket),
		Key:    aws.String(key),
	})
	if err != nil {
		fmt.Printf("❌ Get Failed: %v\n", err)
	} else {
		fmt.Println("✅ Get Success")
	}

	// Head
	head, err := svc.HeadObject(&s3.HeadObjectInput{
		Bucket: aws.String(bucket),
		Key:    aws.String(key),
	})
	if err != nil {
		fmt.Printf("❌ Head Failed: %v\n", err)
	} else {
		vid := head.VersionId
		fmt.Printf("Detected VersionId: %v\n", aws.StringValue(vid))
		if vid != nil {
			fmt.Println("✅ Success: VersionId correctly retrieved from headers.")
		} else {
			fmt.Println("❌ Failed: VersionId missing from HeadObject response.")
		}
	}
}

func testCopyObject(svc *s3.S3, bucket string) {
	fmt.Println("\n=== [2] CopyObject ===")
	src := bucket + "/test_data/put_v1.txt"
	dest := "test_data/copy_v1.txt"

	_, err := svc.CopyObject(&s3.CopyObjectInput{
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

func testRestoreObject(svc *s3.S3, bucket string) {
	fmt.Println("\n=== [3] Post Object Restore ===")
	_, err := svc.RestoreObject(&s3.RestoreObjectInput{
		Bucket: aws.String(bucket),
		Key:    aws.String("test_data/put_v1.txt"),
		RestoreRequest: &s3.RestoreRequest{
			Days: aws.Int64(1),
		},
	})
	if err != nil {
		fmt.Printf("❌ Expected Failure: %v\n", err)
		return
	}
	fmt.Println("✅ Success (Unexpected)")
}

func testListObjects(svc *s3.S3, bucket string) {
	fmt.Println("\n=== [4] ListObjects (V1) ===")
	_, err := svc.ListObjects(&s3.ListObjectsInput{Bucket: aws.String(bucket), MaxKeys: aws.Int64(5)})
	if err != nil {
		fmt.Printf("❌ V1 Failed: %v\n", err)
	} else {
		fmt.Println("✅ V1 Success")
	}

	fmt.Println("\n=== [5] ListObjectsV2 ===")
	_, err = svc.ListObjectsV2(&s3.ListObjectsV2Input{Bucket: aws.String(bucket), MaxKeys: aws.Int64(5)})
	if err != nil {
		fmt.Printf("❌ V2 Failed: %v\n", err)
	} else {
		fmt.Println("✅ V2 Success")
	}

	fmt.Println("\n=== [6] ListObjectVersions ===")
	key := "test_data/version_v1.txt"
	fmt.Printf("--- Preparing multi-version object: %s ---\n", key)
	svc.PutObject(&s3.PutObjectInput{Bucket: aws.String(bucket), Key: aws.String(key), Body: strings.NewReader("V1")})
	svc.PutObject(&s3.PutObjectInput{Bucket: aws.String(bucket), Key: aws.String(key), Body: strings.NewReader("V2")})

	result, err := svc.ListObjectVersions(&s3.ListObjectVersionsInput{Bucket: aws.String(bucket), Prefix: aws.String(key)})
	if err != nil {
		fmt.Printf("❌ Versions Failed: %v\n", err)
		return
	}
	count := 0
	for _, v := range result.Versions {
		if aws.StringValue(v.Key) == key {
			vid := v.VersionId
			fmt.Printf("Found VersionId: %s\n", aws.StringValue(vid))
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

func testMultipartLifecycle(svc *s3.S3, bucket string) {
	key := "test_data/multipart_v1.bin"
	fmt.Println("\n=== [7] Initiate Multipart Upload ===")
	createResp, err := svc.CreateMultipartUpload(&s3.CreateMultipartUploadInput{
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
	listUploadsResp, err := svc.ListMultipartUploads(&s3.ListMultipartUploadsInput{Bucket: aws.String(bucket)})
	if err != nil {
		fmt.Printf("❌ Failed: %v\n", err)
	} else {
		fmt.Printf("✅ Success: Found %d active uploads.\n", len(listUploadsResp.Uploads))
	}

	fmt.Println("\n=== [8] Upload Part ===")
	partResp, err := svc.UploadPart(&s3.UploadPartInput{
		Bucket:     aws.String(bucket),
		Key:        aws.String(key),
		UploadId:   uploadID,
		PartNumber: aws.Int64(1),
		Body:       strings.NewReader("Part 1 Content"),
	})
	if err != nil {
		fmt.Printf("❌ Failed: %v\n", err)
		svc.AbortMultipartUpload(&s3.AbortMultipartUploadInput{Bucket: aws.String(bucket), Key: aws.String(key), UploadId: uploadID})
		return
	}
	fmt.Println("✅ Success")

	fmt.Println("\n=== [11] List Parts ===")
	_, err = svc.ListParts(&s3.ListPartsInput{Bucket: aws.String(bucket), Key: aws.String(key), UploadId: uploadID})
	if err != nil {
		fmt.Printf("❌ Failed: %v\n", err)
	} else {
		fmt.Println("✅ Success")
	}

	fmt.Println("\n=== [13] Upload Part Copy ===")
	_, err = svc.UploadPartCopy(&s3.UploadPartCopyInput{
		Bucket:     aws.String(bucket),
		Key:        aws.String(key),
		UploadId:   uploadID,
		PartNumber: aws.Int64(2),
		CopySource: aws.String(bucket + "/test_data/put_v1.txt"),
	})
	if err != nil {
		fmt.Printf("❌ Expected Failure: %v\n", err)
	} else {
		fmt.Println("✅ Success (Unexpected)")
	}

	fmt.Println("\n=== [9] Complete Multipart Upload ===")
	_, err = svc.CompleteMultipartUpload(&s3.CompleteMultipartUploadInput{
		Bucket:   aws.String(bucket),
		Key:      aws.String(key),
		UploadId: uploadID,
		MultipartUpload: &s3.CompletedMultipartUpload{
			Parts: []*s3.CompletedPart{
				{ETag: partResp.ETag, PartNumber: aws.Int64(1)},
			},
		},
	})
	if err != nil {
		fmt.Printf("❌ Failed: %v\n", err)
	} else {
		fmt.Println("✅ Success")
	}
}

func testAbortMultipart(svc *s3.S3, bucket string) {
	fmt.Println("\n=== [10] Explicit Abort Multipart Upload ===")
	key := "test_data/abort_v1.bin"
	createResp, _ := svc.CreateMultipartUpload(&s3.CreateMultipartUploadInput{Bucket: aws.String(bucket), Key: aws.String(key)})
	_, err := svc.AbortMultipartUpload(&s3.AbortMultipartUploadInput{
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

func testMultiObjectDelete(svc *s3.S3, bucket string) {
	fmt.Println("\n=== [NEW] Multi-Object Delete ===")
	keys := []string{
		"test_data/multi_del_gov1_1.txt",
		"test_data/multi_del_gov1_2.txt",
		"test_data/multi_del_gov1_3.txt",
	}

	fmt.Println("--- Seeding objects for batch deletion ---")
	for _, k := range keys {
		svc.PutObject(&s3.PutObjectInput{
			Bucket: aws.String(bucket),
			Key:    aws.String(k),
			Body:   strings.NewReader("DeleteMeGoV1"),
		})
	}

	var objIds []*s3.ObjectIdentifier
	for _, k := range keys {
		objIds = append(objIds, &s3.ObjectIdentifier{Key: aws.String(k)})
	}

	resp, err := svc.DeleteObjects(&s3.DeleteObjectsInput{
		Bucket: aws.String(bucket),
		Delete: &s3.Delete{
			Objects: objIds,
			Quiet:   aws.Bool(false),
		},
	})

	if err != nil {
		fmt.Printf("❌ Failed: Operation rejected by GCS. %v\n", err)
		return
	}

	if resp != nil && len(resp.Deleted) == len(keys) {
		fmt.Printf("✅ Success: Go V1 Multi-Object Delete (DeleteObjects) removed %d objects.\n", len(resp.Deleted))
	} else {
		fmt.Printf("❌ Failed: Batch deletion incomplete. Errors: %v\n", resp.Errors)
	}
}


func testStorageClasses(svc *s3.S3, bucket string) {
	fmt.Println("\n=== [X] AWS Storage Classes (Enums) Compatibility ===")
	classes := []string{s3.StorageClassStandardIa, s3.StorageClassGlacier}
	for _, sc := range classes {
		_, err := svc.PutObject(&s3.PutObjectInput{
			Bucket:       aws.String(bucket),
			Key:          aws.String("test_data/storage_class_aws_" + sc + ".txt"),
			Body:         strings.NewReader("Storage Class " + sc),
			StorageClass: aws.String(sc),
		})
		if err != nil {
			fmt.Printf("❌ Failed for %s: %v\n", sc, err)
		} else {
			fmt.Printf("✅ Success for %s\n", sc)
		}
	}

	fmt.Println("\n=== [X] GCS Native Storage Classes (Strings) Verification ===")
	gcsClasses := []string{"NEARLINE", "COLDLINE", "ARCHIVE"}
	for _, sc := range gcsClasses {
		_, err := svc.PutObject(&s3.PutObjectInput{
			Bucket:       aws.String(bucket),
			Key:          aws.String("test_data/storage_class_gcs_" + sc + ".txt"),
			Body:         strings.NewReader("GCS Class " + sc),
			StorageClass: aws.String(sc),
		})
		if err != nil {
			fmt.Printf("❌ Failed for %s: %v\n", sc, err)
		} else {
			fmt.Printf("✅ Success for %s\n", sc)
		}
	}
}

func cleanup(svc *s3.S3, bucket string) {
	fmt.Println("\n--- Cleaning up ---")
	keys := []string{
		"test_data/checksum_v1.txt",
		"test_data/put_v1.txt",
		"test_data/copy_v1.txt",
		"test_data/multipart_v1.bin",
		"test_data/abort_v1.bin",
		"test_data/version_v1.txt",
	}
	for _, k := range keys {
		svc.DeleteObject(&s3.DeleteObjectInput{Bucket: aws.String(bucket), Key: aws.String(k)})
	}
}
