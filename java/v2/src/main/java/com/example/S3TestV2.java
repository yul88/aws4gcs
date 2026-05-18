package com.example;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.core.sync.ResponseTransformer;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.SdkHttpResponse;
import io.github.cdimascio.dotenv.Dotenv;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class S3TestV2 {

    private static String ACCESS_KEY;
    private static String SECRET_KEY;
    private static String ENDPOINT_URL;
    private static String REGION;
    private static String BUCKET;

    public static class HeaderLoggerInterceptor implements ExecutionInterceptor {
        @Override
        public void beforeTransmission(Context.BeforeTransmission context, ExecutionAttributes traits) {
            System.out.println("\n--- 📤 Request Headers ---");
            System.out.println("Method: " + context.httpRequest().method());
            System.out.println("Path: " + context.httpRequest().encodedPath());
            context.httpRequest().headers().forEach((k, v) -> System.out.println("  " + k + ": " + v));
        }

        @Override
        public void afterTransmission(Context.AfterTransmission context, ExecutionAttributes traits) {
            System.out.println("\n--- 📥 Response Headers ---");
            if (context.httpResponse() != null) {
                System.out.println("Status: " + context.httpResponse().statusCode());
                context.httpResponse().headers().forEach((k, v) -> System.out.println("  " + k + ": " + v));
            }
        }
    }

    /**
     * GCS Compatibility Interceptor.
     * 1. Adds 'x-amz-interop-list-objects-format: enabled' to ListObjectVersions
     * requests.
     * 2. Maps 'x-goog-generation' -> 'x-amz-version-id' in response headers.
     */
    public static class GcsCompatibilityInterceptor implements ExecutionInterceptor {
        @Override
        public SdkHttpRequest modifyHttpRequest(Context.ModifyHttpRequest context, ExecutionAttributes traits) {
            if (context.request() instanceof ListObjectVersionsRequest) {
                return context.httpRequest().toBuilder()
                        .putHeader("x-amz-interop-list-objects-format", "enabled")
                        .build();
            }
            return context.httpRequest();
        }

        @Override
        public SdkHttpResponse modifyHttpResponse(Context.ModifyHttpResponse context, ExecutionAttributes traits) {
            Map<String, List<String>> headers = context.httpResponse().headers();
            if (headers.containsKey("x-goog-generation")) {
                Map<String, List<String>> newHeaders = new HashMap<>(headers);
                newHeaders.put("x-amz-version-id", headers.get("x-goog-generation"));
                return context.httpResponse().toBuilder()
                        .headers(newHeaders)
                        .build();
            }
            return context.httpResponse();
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

        S3Client client = getS3Client();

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
            client.deleteObject(DeleteObjectRequest.builder().bucket(BUCKET).key("test_data/put_v2.txt").build());
            client.deleteObject(DeleteObjectRequest.builder().bucket(BUCKET).key("test_data/copy_v2.txt").build());
            client.deleteObject(DeleteObjectRequest.builder().bucket(BUCKET).key("test_data/dest_v2.txt").build());
            client.deleteObject(DeleteObjectRequest.builder().bucket(BUCKET).key("test_data/multipart_v2.bin").build());
            client.deleteObject(DeleteObjectRequest.builder().bucket(BUCKET).key("test_data/checksum_v2.txt").build());
            client.deleteObject(DeleteObjectRequest.builder().bucket(BUCKET).key("test_data/presigned_v2.txt").build());
            client.deleteObject(DeleteObjectRequest.builder().bucket(BUCKET).key("test_data/version_v2.txt").build());
            for (StorageClass sc : StorageClass.values()) {
                if (sc == StorageClass.UNKNOWN_TO_SDK_VERSION) continue;
                client.deleteObject(DeleteObjectRequest.builder().bucket(BUCKET).key("test_data/storage_class_aws_" + sc.toString() + ".txt").build());
            }
            String[] gcsClasses = {"STANDARD", "NEARLINE", "COLDLINE", "ARCHIVE"};
            for (String sc : gcsClasses) {
                client.deleteObject(DeleteObjectRequest.builder().bucket(BUCKET).key("test_data/storage_class_gcs_" + sc + ".txt").build());
            }
        } catch (Exception e) {
            System.err.println("Execution Error: " + e.getMessage());
        } finally {
            client.close();
        }
    }

    private static S3Client getS3Client() {
        AwsBasicCredentials credentials = AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY);
        S3Configuration s3Config = S3Configuration.builder().pathStyleAccessEnabled(true).build();

        return S3Client.builder()
                .endpointOverride(URI.create(ENDPOINT_URL))
                .region(Region.of(REGION))
                .credentialsProvider(StaticCredentialsProvider.create(credentials))
                .serviceConfiguration(s3Config)
                .httpClient(software.amazon.awssdk.http.apache.ApacheHttpClient.create())
                .overrideConfiguration(c -> c.addExecutionInterceptor(new HeaderLoggerInterceptor())
                        .addExecutionInterceptor(new GcsCompatibilityInterceptor()))
                .build();
    }

    private static void testListBuckets(S3Client client) {
        System.out.println("\n=== [L] ListBuckets ===");
        try {
            ListBucketsResponse response = client.listBuckets();
            System.out.println("✅ Success: Found " + response.buckets().size() + " buckets.");
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }



    private static void testPresignedUrl(S3Client client) {
        System.out.println("\n=== [L] Presigned URL (GET) ===");
        try {
            String key = "test_data/presigned_v2.txt";
            client.putObject(PutObjectRequest.builder().bucket(BUCKET).key(key).build(), RequestBody.fromString("Presigned Content"));
            try (software.amazon.awssdk.services.s3.presigner.S3Presigner presigner = software.amazon.awssdk.services.s3.presigner.S3Presigner.builder()
                    .endpointOverride(URI.create(ENDPOINT_URL)).region(Region.of(REGION))
                    .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY))).build()) {
                System.out.println("Generated URL: " + presigner.presignGetObject(r -> r.signatureDuration(java.time.Duration.ofHours(1))
                        .getObjectRequest(GetObjectRequest.builder().bucket(BUCKET).key(key).build()).build()).url());
                System.out.println("✅ Success");
            }
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }

    private static void testPutObject(S3Client client) {
        System.out.println("\n=== [1] PutObject (MD5) ===");
        try {
            String content = "Hello Java V2 with MD5";
            String base64Md5 = java.util.Base64.getEncoder().encodeToString(
                java.security.MessageDigest.getInstance("MD5").digest(content.getBytes())
            );
            client.putObject(PutObjectRequest.builder()
                    .bucket(BUCKET)
                    .key("test_data/put_v2.txt")
                    .contentMD5(base64Md5).build(),
                    RequestBody.fromString(content));
            System.out.println("✅ Success");
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }

    private static void testGetObject(S3Client client) {
        System.out.println("\n=== [1] GetObject ===");
        try {
            client.getObject(GetObjectRequest.builder().bucket(BUCKET).key("test_data/put_v2.txt").build(),
                    ResponseTransformer.toBytes());
            System.out.println("✅ Success");
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }

    private static void testHeadObject(S3Client client) {
        System.out.println("\n=== [1] HeadObject ===");
        try {
            HeadObjectResponse response = client
                    .headObject(HeadObjectRequest.builder().bucket(BUCKET).key("test_data/put_v2.txt").build());
            String vid = response.versionId();
            System.out.println("Detected VersionId: " + vid);
            if (vid != null) {
                System.out.println("✅ Success: VersionId correctly retrieved from headers.");
            } else {
                System.out.println("❌ Failed: VersionId missing from HeadObject response.");
            }
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }

    private static void testCopyObject(S3Client client) {
        System.out.println("\n=== [2] CopyObject ===");
        try {
            String source = BUCKET + "/test_data/put_v2.txt";
            client.copyObject(CopyObjectRequest.builder().destinationBucket(BUCKET).destinationKey("test_data/copy_v2.txt")
                    .copySource(source).build());
            System.out.println("✅ Success");
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }

    private static void testRestoreObject(S3Client client) {
        System.out.println("\n=== [3] Post Object Restore ===");
        try {
            client.restoreObject(RestoreObjectRequest.builder().bucket(BUCKET).key("test_data/put_v2.txt")
                    .restoreRequest(RestoreRequest.builder().days(1).build()).build());
            System.out.println("✅ Success");
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }

    private static void testListObjectsV1(S3Client client) {
        System.out.println("\n=== [4] ListObjects (V1) ===");
        try {
            client.listObjects(ListObjectsRequest.builder().bucket(BUCKET).prefix("test_data/").build());
            System.out.println("✅ Success");
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }

    private static void testListObjectsV2(S3Client client) {
        System.out.println("\n=== [5] ListObjectsV2 ===");
        try {
            client.listObjectsV2(ListObjectsV2Request.builder().bucket(BUCKET).prefix("test_data/").build());
            System.out.println("✅ Success");
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }

    private static void testListObjectVersions(S3Client client) {
        System.out.println("\n=== [6] ListObjectIdentifiers (Versions) ===");
        try {
            String key = "test_data/version_v2.txt";
            System.out.println("--- Preparing multi-version object: " + key + " ---");
            client.putObject(PutObjectRequest.builder().bucket(BUCKET).key(key).build(), RequestBody.fromString("V1"));
            client.putObject(PutObjectRequest.builder().bucket(BUCKET).key(key).build(), RequestBody.fromString("V2"));

            ListObjectVersionsResponse response = client
                    .listObjectVersions(ListObjectVersionsRequest.builder().bucket(BUCKET).prefix(key).build());

            int count = 0;
            if (response.hasVersions()) {
                for (ObjectVersion v : response.versions()) {
                    if (v.key().equals(key)) {
                        String vid = v.versionId();
                        System.out.println("Found VersionId: " + vid);
                        if (vid != null)
                            count++;
                    }
                }
            }
            if (count > 0) {
                System.out.println("✅ Success: Correctly parsed " + count + " version IDs from GCS S3 XML.");
            } else {
                System.out.println("❌ Failed: No Version IDs found in ListObjectVersions response.");
            }
        } catch (Exception e) { System.out.println("❌ Failed: " + e.getMessage()); }
    }

    private static void testMultipartLifecycle(S3Client client) {
        String key = "test_data/multipart_v2.bin";
        String uploadId = null;

        try {
            // [7] Initiate
            System.out.println("\n=== [7] Initiate Multipart Upload ===");
            CreateMultipartUploadResponse createResponse = client.createMultipartUpload(CreateMultipartUploadRequest.builder().bucket(BUCKET).key(key).build());
            uploadId = createResponse.uploadId();
            System.out.println("✅ Success. ID: " + uploadId);

            // [12] List Uploads
            System.out.println("\n=== [12] List Multipart Uploads ===");
            client.listMultipartUploads(ListMultipartUploadsRequest.builder().bucket(BUCKET).build());

            // [8] Upload Part
            System.out.println("\n=== [8] Upload Part ===");
            byte[] data = new byte[5 * 1024 * 1024];
            UploadPartResponse upRes = client.uploadPart(UploadPartRequest.builder().bucket(BUCKET).key(key).uploadId(uploadId).partNumber(1).build(),
                    RequestBody.fromBytes(data));
            String etag1 = upRes.eTag();
            System.out.println("✅ Success. ETag: " + etag1);

            // [13] Upload Part Copy
            System.out.println("\n=== [13] Upload Part Copy ===");
            try {
                client.uploadPartCopy(UploadPartCopyRequest.builder().destinationBucket(BUCKET).destinationKey(key)
                        .uploadId(uploadId).partNumber(2).sourceBucket(BUCKET).sourceKey("test_data/put_v2.txt").build());
                System.out.println("✅ Success");
            } catch (Exception e) { System.out.println("❌ Expected Failure: " + e.getMessage()); }

            // [11] List Parts
            System.out.println("\n=== [11] List Parts ===");
            client.listParts(ListPartsRequest.builder().bucket(BUCKET).key(key).uploadId(uploadId).build());

            // [9] Complete
            System.out.println("\n=== [9] Complete Multipart Upload ===");
            CompletedPart p1 = CompletedPart.builder().partNumber(1).eTag(etag1).build();
            client.completeMultipartUpload(CompleteMultipartUploadRequest.builder().bucket(BUCKET).key(key).uploadId(uploadId)
                    .multipartUpload(CompletedMultipartUpload.builder().parts(p1).build()).build());
            System.out.println("✅ Success");
            uploadId = null;

        } catch (Exception e) {
            System.out.println("❌ Multipart Error: " + e.getMessage());
        } finally {
            if (uploadId != null) {
                System.out.println("\n=== [10] Abort Multipart Upload ===");
                client.abortMultipartUpload(AbortMultipartUploadRequest.builder().bucket(BUCKET).key(key).uploadId(uploadId).build());
                System.out.println("✅ Abort Success");
            }
        }
    }

    private static void testAwsStorageClasses(S3Client client) {
        System.out.println("\n=== [X] AWS Storage Classes (Enums) Compatibility ===");
        StorageClass[] classes = {StorageClass.STANDARD, StorageClass.STANDARD_IA, StorageClass.GLACIER};
        for (StorageClass sc : classes) {
            String key = "test_data/storage_class_aws_" + sc.toString() + ".txt";
            System.out.println("\n--- Testing AWS Storage Class: " + sc.toString() + " ---");
            try {
                client.putObject(PutObjectRequest.builder().bucket(BUCKET).key(key)
                        .storageClass(sc).build(), RequestBody.fromString("AWS Enum " + sc.toString()));
                HeadObjectResponse head = client.headObject(HeadObjectRequest.builder().bucket(BUCKET).key(key).build());
                System.out.println("✅ GCS Mapping: " + sc.toString() + " -> " + head.storageClassAsString());
            } catch (Exception e) {
                System.out.println("❌ Failed for " + sc.toString() + ": " + e.getMessage());
            }
        }
    }

    private static void testGcsStorageClasses(S3Client client) {
        System.out.println("\n=== [X] GCS Native Storage Classes (Strings) Verification ===");
        String[] classes = {"STANDARD", "NEARLINE", "COLDLINE", "ARCHIVE"};
        for (String sc : classes) {
            String key = "test_data/storage_class_gcs_" + sc + ".txt";
            System.out.println("\n--- Testing GCS Native String: " + sc + " ---");
            try {
                // Java V2 allows passing a String to storageClass() via the builder
                client.putObject(PutObjectRequest.builder().bucket(BUCKET).key(key)
                        .storageClass(sc).build(), RequestBody.fromString("GCS Native " + sc));
                HeadObjectResponse head = client.headObject(HeadObjectRequest.builder().bucket(BUCKET).key(key).build());
                System.out.println("✅ GCS Recognition: " + sc + " -> " + head.storageClassAsString());
            } catch (Exception e) {
                System.out.println("❌ Failed for " + sc + ": " + e.getMessage());
            }
        }
    }
    private static void testAbortMultipart(S3Client client) {
        System.out.println("\n=== [10] Explicit Abort Multipart Upload ===");
        String key = "test_data/abort_v2.bin";
        try {
            CreateMultipartUploadResponse initResponse = client.createMultipartUpload(CreateMultipartUploadRequest.builder()
                    .bucket(BUCKET).key(key).build());
            String uploadId = initResponse.uploadId();
            System.out.println("Initiated upload: " + uploadId);

            client.abortMultipartUpload(AbortMultipartUploadRequest.builder()
                    .bucket(BUCKET).key(key).uploadId(uploadId).build());
            System.out.println("✅ Success: Multipart upload aborted.");
        } catch (Exception e) {
            System.out.println("❌ Failed: " + e.getMessage());
        }
    }

    private static void testMultiObjectDelete(S3Client client) {
        System.out.println("\n=== [NEW] Multi-Object Delete ===");
        String[] keys = {
            "test_data/multi_del_javav2_1.txt",
            "test_data/multi_del_javav2_2.txt",
            "test_data/multi_del_javav2_3.txt"
        };

        System.out.println("--- Seeding objects for batch deletion ---");
        for (String k : keys) {
            client.putObject(PutObjectRequest.builder().bucket(BUCKET).key(k).build(),
                RequestBody.fromString("DeleteMeJavaV2"));
        }

        List<ObjectIdentifier> objects = new ArrayList<>();
        for (String k : keys) {
            objects.add(ObjectIdentifier.builder().key(k).build());
        }

        try {
            DeleteObjectsResponse response = client.deleteObjects(DeleteObjectsRequest.builder()
                .bucket(BUCKET)
                .delete(Delete.builder().objects(objects).build())
                .build());

            if (response.deleted().size() == keys.length) {
                System.out.println("✅ Success: Java V2 Multi-Object Delete (DeleteObjects) removed " + response.deleted().size() + " objects.");
            } else {
                System.out.println("❌ Failed: Batch deletion incomplete. Errors: " + response.errors());
            }
        } catch (Exception e) {
            System.out.println("❌ Failed: Operation rejected by GCS. " + e.getMessage());
        }
    }
}
