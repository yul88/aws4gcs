package com.example;

import com.amazonaws.ClientConfiguration;
import com.amazonaws.Request;
import com.amazonaws.Response;
import com.amazonaws.auth.AWSCredentials;
import com.amazonaws.auth.AWSStaticCredentialsProvider;
import com.amazonaws.auth.BasicAWSCredentials;
import com.amazonaws.client.builder.AwsClientBuilder;
import com.amazonaws.handlers.RequestHandler2;
import com.amazonaws.services.s3.AmazonS3;
import com.amazonaws.services.s3.AmazonS3ClientBuilder;
import com.amazonaws.services.s3.model.*;
import io.github.cdimascio.dotenv.Dotenv;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

public class S3TestV1 {

    private static String ACCESS_KEY;
    private static String SECRET_KEY;
    private static String ENDPOINT_URL;
    private static String REGION;
    private static String BUCKET;

    public static class HeaderLogger extends RequestHandler2 {
        @Override
        public void beforeRequest(Request<?> request) {
            System.out.println("\n--- 📤 Request Headers ---");
            System.out.println("Method: " + request.getHttpMethod());
            System.out.println("Resource: " + request.getResourcePath());
            request.getHeaders().forEach((k, v) -> System.out.println("  " + k + ": " + v));
        }

        @Override
        public void afterResponse(Request<?> request, Response<?> response) {
            System.out.println("\n--- 📥 Response Headers ---");
            if (response.getHttpResponse() != null) {
                System.out.println("Status: " + response.getHttpResponse().getStatusCode());
                response.getHttpResponse().getHeaders().forEach((k, v) -> System.out.println("  " + k + ": " + v));
            }
        }
    }

    /**
     * GCS Compatibility Handler.
     * 1. Adds 'x-amz-interop-list-objects-format: enabled' to ListObjectVersions
     * requests.
     * 2. Maps 'x-goog-generation' -> 'x-amz-version-id' in response headers.
     */
    public static class GcsCompatibilityHandler extends RequestHandler2 {
        @Override
        public void beforeRequest(Request<?> request) {
            if (request.getOriginalRequest() instanceof ListVersionsRequest) {
                request.addHeader("x-amz-interop-list-objects-format", "enabled");
            }
        }

        @Override
        public void afterResponse(Request<?> request, Response<?> response) {
            if (response.getHttpResponse() != null) {
                String gen = response.getHttpResponse().getHeaders().get("x-goog-generation");
                if (gen != null) {
                    response.getHttpResponse().addHeader("x-amz-version-id", gen);

                    Object awsResponse = response.getAwsResponse();
                    if (awsResponse instanceof ObjectMetadata) {
                        ((ObjectMetadata) awsResponse).setHeader("x-amz-version-id", gen);
                    }
                }
            }
        }
    }

    public static void main(String[] args) {
        Dotenv dotenv = Dotenv.configure().directory("../../").filename(".env").ignoreIfMissing().load();

        ACCESS_KEY = dotenv.get("AWS_ACCESS_KEY_ID");
        SECRET_KEY = dotenv.get("AWS_SECRET_ACCESS_KEY");
        ENDPOINT_URL = dotenv.get("AWS_ENDPOINT_URL");
        REGION = dotenv.get("AWS_REGION", "auto");
        BUCKET = dotenv.get("TEST_BUCKET");

        if (ACCESS_KEY == null || SECRET_KEY == null || ENDPOINT_URL == null || BUCKET == null) {
            System.out.println("⚠️  Missing environment variables.");
            return;
        }

        AmazonS3 client = getS3Client();

        try {
            // [L] Legacy
            testListBuckets(client);

            testPresignedUrl(client);

            // [1] Put, Get, Head, Delete
            testPutObject(client);
            testGetObject(client);
            testHeadObject(client);

            // [2] Copy
            testCopyObject(client);

            // [3] Restore
            testRestoreObject(client);

            // [4] List V1
            testListObjectsV1(client);

            // [5] List V2
            testListObjectsV2(client);

            // [6] List Versions
            testListObjectVersions(client);

            // [7-13] Multipart Ecosystem
            testMultipartLifecycle(client);

            // [X] Storage Classes
            testAwsStorageClasses(client);
            testGcsStorageClasses(client);
            testAbortMultipart(client);
            testMultiObjectDelete(client);

            // Final Cleanup
            System.out.println("\n--- Cleaning up ---");
            client.deleteObject(BUCKET, "test_data/put_v1.txt");
            client.deleteObject(BUCKET, "test_data/copy_v1.txt");
            client.deleteObject(BUCKET, "test_data/dest_v1.txt");
            client.deleteObject(BUCKET, "test_data/multipart_v1.bin");
            client.deleteObject(BUCKET, "test_data/checksum_v1.txt");
            client.deleteObject(BUCKET, "test_data/presigned_v1.txt");
            client.deleteObject(BUCKET, "test_data/version_v1.txt");
            for (StorageClass sc : StorageClass.values()) {
                client.deleteObject(BUCKET, "test_data/storage_class_aws_" + sc.toString() + ".txt");
            }
            String[] gcsClasses = {"STANDARD", "NEARLINE", "COLDLINE", "ARCHIVE"};
            for (String sc : gcsClasses) {
                client.deleteObject(BUCKET, "test_data/storage_class_gcs_" + sc + ".txt");
            }
        } catch (Exception e) {
            System.err.println("Execution Error: " + e.getMessage());
        }
    }

    private static AmazonS3 getS3Client() {
        AWSCredentials credentials = new BasicAWSCredentials(ACCESS_KEY, SECRET_KEY);
        return AmazonS3ClientBuilder.standard()
                .withEndpointConfiguration(new AwsClientBuilder.EndpointConfiguration(ENDPOINT_URL, REGION))
                .withCredentials(new AWSStaticCredentialsProvider(credentials))
                .withPathStyleAccessEnabled(true)
                .withRequestHandlers(new HeaderLogger(), new GcsCompatibilityHandler())
                .build();
    }

    private static void testListBuckets(AmazonS3 client) {
        System.out.println("\n=== [L] ListBuckets ===");
        try {
            List<Bucket> buckets = client.listBuckets();
            System.out.println("✅ Success: Found " + buckets.size() + " buckets.");
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }



    private static void testPresignedUrl(AmazonS3 client) {
        System.out.println("\n=== [L] Presigned URL (GET) ===");
        try {
            String key = "test_data/presigned_v1.txt";
            client.putObject(BUCKET, key, "Presigned Content");
            Date expiration = new Date(System.currentTimeMillis() + 3600 * 1000);
            java.net.URL url = client.generatePresignedUrl(BUCKET, key, expiration, com.amazonaws.HttpMethod.GET);
            System.out.println("Generated URL: " + url);
            System.out.println("✅ Success");
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }

    private static void testPutObject(AmazonS3 client) {
        System.out.println("\n=== [1] PutObject (MD5) ===");
        try {
            byte[] content = "Hello Java V1 with MD5".getBytes(StandardCharsets.UTF_8);
            ObjectMetadata meta = new ObjectMetadata();
            meta.setContentLength(content.length);
            byte[] md5 = com.amazonaws.util.Md5Utils.computeMD5Hash(content);
            meta.setContentMD5(com.amazonaws.util.Base64.encodeAsString(md5));
            client.putObject(new PutObjectRequest(BUCKET, "test_data/put_v1.txt", new ByteArrayInputStream(content), meta));
            System.out.println("✅ Success");
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }

    private static void testGetObject(AmazonS3 client) {
        System.out.println("\n=== [1] GetObject ===");
        try {
            S3Object obj = client.getObject(BUCKET, "test_data/put_v1.txt");
            obj.getObjectContent().close();
            System.out.println("✅ Success");
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }

    private static void testHeadObject(AmazonS3 client) {
        System.out.println("\n=== [1] HeadObject ===");
        try {
            ObjectMetadata meta = client.getObjectMetadata(BUCKET, "test_data/put_v1.txt");
            String vid = meta.getVersionId();
            System.out.println("Detected VersionId: " + vid);
            if (vid != null) {
                System.out.println("✅ Success: VersionId correctly retrieved from headers.");
            } else {
                System.out.println("❌ Failed: VersionId missing from HeadObject response.");
            }
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }

    private static void testCopyObject(AmazonS3 client) {
        System.out.println("\n=== [2] CopyObject ===");
        try {
            client.copyObject(BUCKET, "test_data/put_v1.txt", BUCKET, "test_data/copy_v1.txt");
            System.out.println("✅ Success");
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }

    private static void testRestoreObject(AmazonS3 client) {
        System.out.println("\n=== [3] Post Object Restore ===");
        try {
            RestoreObjectRequest req = new RestoreObjectRequest(BUCKET, "test_data/put_v1.txt", 1);
            client.restoreObject(req);
            System.out.println("✅ Success");
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }

    private static void testListObjectsV1(AmazonS3 client) {
        System.out.println("\n=== [4] ListObjects (V1) ===");
        try {
            client.listObjects(BUCKET, "test_data/");
            System.out.println("✅ Success");
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }

    private static void testListObjectsV2(AmazonS3 client) {
        System.out.println("\n=== [5] ListObjectsV2 ===");
        try {
            client.listObjectsV2(BUCKET, "test_data/");
            System.out.println("✅ Success");
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }

    private static void testListObjectVersions(AmazonS3 client) {
        System.out.println("\n=== [6] ListObjectVersions ===");
        try {
            String key = "test_data/version_v1.txt";
            System.out.println("--- Preparing multi-version object: " + key + " ---");
            client.putObject(BUCKET, key, "V1");
            client.putObject(BUCKET, key, "V2");

            VersionListing response = client
                    .listVersions(new ListVersionsRequest().withBucketName(BUCKET).withPrefix(key));

            int count = 0;
            for (S3VersionSummary v : response.getVersionSummaries()) {
                if (v.getKey().equals(key)) {
                    String vid = v.getVersionId();
                    System.out.println("Found VersionId: " + vid);
                    if (vid != null)
                        count++;
                }
            }
            if (count > 0) {
                System.out.println("✅ Success: Correctly parsed " + count + " version IDs from GCS S3 XML.");
            } else {
                System.out.println("❌ Failed: No Version IDs found in ListObjectVersions response.");
            }
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }

    private static void testMultipartLifecycle(AmazonS3 client) {
        String key = "test_data/multipart_v1.bin";
        String uploadId = null;

        try {
            // [7] Initiate
            System.out.println("\n=== [7] Initiate Multipart Upload ===");
            InitiateMultipartUploadResult initRes = client.initiateMultipartUpload(new InitiateMultipartUploadRequest(BUCKET, key));
            uploadId = initRes.getUploadId();
            System.out.println("✅ Success. ID: " + uploadId);

            // [12] List Uploads
            System.out.println("\n=== [12] List Multipart Uploads ===");
            client.listMultipartUploads(new ListMultipartUploadsRequest(BUCKET));

            // [8] Upload Part
            System.out.println("\n=== [8] Upload Part ===");
            byte[] partData = new byte[5 * 1024 * 1024]; 
            UploadPartRequest upReq = new UploadPartRequest()
                    .withBucketName(BUCKET).withKey(key).withUploadId(uploadId)
                    .withPartNumber(1).withPartSize(partData.length)
                    .withInputStream(new ByteArrayInputStream(partData));
            UploadPartResult upRes = client.uploadPart(upReq);
            System.out.println("✅ Success. ETag: " + upRes.getETag());

            // [13] Upload Part Copy
            System.out.println("\n=== [13] Upload Part Copy ===");
            try {
                client.copyPart(new CopyPartRequest().withSourceBucketName(BUCKET).withSourceKey("test_data/put_v1.txt")
                        .withDestinationBucketName(BUCKET).withDestinationKey(key).withUploadId(uploadId).withPartNumber(2));
                System.out.println("✅ Success");
            } catch (Exception e) { System.out.println("❌ Expected Failure: " + e.getMessage()); }

            // [11] List Parts
            System.out.println("\n=== [11] List Parts ===");
            client.listParts(new ListPartsRequest(BUCKET, key, uploadId));

            // [9] Complete
            System.out.println("\n=== [9] Complete Multipart Upload ===");
            List<PartETag> partETags = new ArrayList<>();
            partETags.add(upRes.getPartETag());
            client.completeMultipartUpload(new CompleteMultipartUploadRequest(BUCKET, key, uploadId, partETags));
            System.out.println("✅ Success");
            uploadId = null;

        } catch (Exception e) { 
            System.out.println("❌ Multipart Error: " + e.getMessage()); 
        } finally {
            if (uploadId != null) {
                System.out.println("\n=== [10] Abort Multipart Upload ===");
                client.abortMultipartUpload(new AbortMultipartUploadRequest(BUCKET, key, uploadId));
                System.out.println("✅ Abort Success");
            }
        }
    }

    private static void testAwsStorageClasses(AmazonS3 client) {
        System.out.println("\n=== [X] AWS Storage Classes (Enums) Compatibility ===");
        StorageClass[] classes = {StorageClass.Standard, StorageClass.StandardInfrequentAccess, StorageClass.Glacier};
        for (StorageClass sc : classes) {
            String key = "test_data/storage_class_aws_" + sc.toString() + ".txt";
            System.out.println("\n--- Testing AWS Storage Class: " + sc.toString() + " ---");
            try {
                byte[] content = ("AWS Enum " + sc.toString()).getBytes(StandardCharsets.UTF_8);
                ObjectMetadata meta = new ObjectMetadata();
                meta.setContentLength(content.length);
                client.putObject(new PutObjectRequest(BUCKET, key, new ByteArrayInputStream(content), meta)
                        .withStorageClass(sc));
                ObjectMetadata head = client.getObjectMetadata(BUCKET, key);
                System.out.println("✅ GCS Mapping: " + sc.toString() + " -> " + head.getStorageClass());
            } catch (Exception e) {
                System.out.println("❌ Failed for " + sc.toString() + ": " + e.getMessage());
            }
        }
    }

    private static void testGcsStorageClasses(AmazonS3 client) {
        System.out.println("\n=== [X] GCS Native Storage Classes (Strings) Verification ===");
        String[] classes = {"STANDARD", "NEARLINE", "COLDLINE", "ARCHIVE"};
        for (String sc : classes) {
            String key = "test_data/storage_class_gcs_" + sc + ".txt";
            System.out.println("\n--- Testing GCS Native String: " + sc + " ---");
            try {
                byte[] content = ("GCS Native " + sc).getBytes(StandardCharsets.UTF_8);
                ObjectMetadata meta = new ObjectMetadata();
                meta.setContentLength(content.length);
                client.putObject(new PutObjectRequest(BUCKET, key, new ByteArrayInputStream(content), meta)
                        .withStorageClass(sc));
                ObjectMetadata head = client.getObjectMetadata(BUCKET, key);
                System.out.println("✅ GCS Recognition: " + sc + " -> " + head.getStorageClass());
            } catch (Exception e) {
                System.out.println("❌ Failed for " + sc + ": " + e.getMessage());
            }
        }
    }
    private static void testAbortMultipart(AmazonS3 client) {
        System.out.println("\n=== [10] Explicit Abort Multipart Upload ===");
        String key = "test_data/abort_v1.bin";
        try {
            InitiateMultipartUploadRequest initRequest = new InitiateMultipartUploadRequest(BUCKET, key);
            InitiateMultipartUploadResult initResponse = client.initiateMultipartUpload(initRequest);
            String uploadId = initResponse.getUploadId();
            System.out.println("Initiated upload: " + uploadId);

            client.abortMultipartUpload(new AbortMultipartUploadRequest(BUCKET, key, uploadId));
            System.out.println("✅ Success: Multipart upload aborted.");
        } catch (Exception e) {
            System.out.println("❌ Failed: " + e.getMessage());
        }
    }

    private static void testMultiObjectDelete(AmazonS3 client) {
        System.out.println("\n=== [NEW] Multi-Object Delete ===");
        String[] keys = {
            "test_data/multi_del_javav1_1.txt",
            "test_data/multi_del_javav1_2.txt",
            "test_data/multi_del_javav1_3.txt"
        };

        System.out.println("--- Seeding objects for batch deletion ---");
        for (String k : keys) {
            client.putObject(BUCKET, k, "DeleteMeJavaV1");
        }

        DeleteObjectsRequest multiObjectDeleteRequest = new DeleteObjectsRequest(BUCKET);
        List<DeleteObjectsRequest.KeyVersion> keyList = new ArrayList<>();
        for (String k : keys) {
            keyList.add(new DeleteObjectsRequest.KeyVersion(k));
        }
        multiObjectDeleteRequest.setKeys(keyList);

        try {
            DeleteObjectsResult delResult = client.deleteObjects(multiObjectDeleteRequest);
            if (delResult.getDeletedObjects().size() == keys.length) {
                System.out.println("✅ Success: Java V1 Multi-Object Delete (DeleteObjects) removed " + delResult.getDeletedObjects().size() + " objects.");
            } else {
                System.out.println("❌ Failed: Batch deletion incomplete.");
            }
        } catch (Exception e) {
            System.out.println("❌ Failed: Operation rejected by GCS. " + e.getMessage());
        }
    }
}
