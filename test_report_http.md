# Test Report: AWS SDK HTTP Compatibility with GCS

## Overview
This report documents the functional testing of various AWS SDKs against the Google Cloud Storage (GCS) S3-compatible API using the pure HTTP protocol (non-HTTPS). The goal was to verify if the SDKs can interoperate with GCS without TLS encryption.

## Test Environment
- **Endpoint**: `http://storage.googleapis.com`
- **Region**: `auto`
- **Authentication**: HMAC (Access Key and Secret Key)
- **Path-Style Access**: Enabled/Required

## Summary of Results

| Category | Operation | Python | Java V1 | Java V2 | C++ | Go V1 | Go V2 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **Legacy** | `ListBuckets` | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Legacy** | `Presigned URL` | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Object** | `PutObject` (MD5) | ✅ Pass (1) | ✅ Pass (2) | ✅ Pass (1) | ✅ Pass (2) | ✅ Pass | ✅ Pass (9) |
| **Object** | `GetObject` | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Object** | `HeadObject` | ✅ Pass (10)| ✅ Pass (10)| ✅ Pass (10)| ✅ Pass (10)| ✅ Pass (10)| ✅ Pass (10)|
| **Object** | `DeleteObject`| ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Object** | `CopyObject` | ✅ Pass | ✅ Pass | ✅ Pass (4) | ✅ Pass | ✅ Pass | ✅ Pass |
| **Object** | `DeleteObjects`| ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Restore**| `RestoreObject`| ❌ Fail (3) | ❌ Fail (3) | ❌ Fail (3) | ❌ Fail (3) | ❌ Fail (3) | ❌ Fail (3) |
| **List** | `ListObjects` (V1) | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **List** | `ListObjectsV2` | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **List** | `ListVersions` | ✅ Pass (10)| ✅ Pass (10)| ✅ Pass (10)| ✅ Pass (10)| ✅ Pass (10)| ✅ Pass (10)|
| **Multipart**| `CreateMultipart`| ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Multipart**| `UploadPart` | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Multipart**| `UploadPartCopy`| ❌ Fail (5) | ❌ Fail (5) | ❌ Fail (5) | ❌ Fail (5) | ❌ Fail (5) | ❌ Fail (5) |
| **Multipart**| `Complete` | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Multipart**| `Abort` | ✅ Pass (6) | ✅ Pass (6) | ✅ Pass (6) | ✅ Pass (6) | ✅ Pass (6) | ✅ Pass (6) |
| **Multipart**| `ListParts` | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Multipart**| `ListUploads` | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Classes** | `AWS Enums` | ❌ Fail (7) | ❌ Fail (7) | ❌ Fail (7) | ❌ Fail (7) | ❌ Fail (7) | ❌ Fail (7) |
| **Classes** | `GCS Strings` | ✅ Pass (8) | ✅ Pass (8) | ✅ Pass (8) | ✅ Pass (8) | ✅ Pass (8) | ✅ Pass (8) |

### Key to Footnotes

1. **Pass (1) - PutObject (MD5)**: Modern SDKs (Python & Java V2) may default to "Flexible Checksums" sending payload as `aws-chunked` with trailers, which GCS does not support. **Fix**: Set `AWS_REQUEST_CHECKSUM_CALCULATION=WHEN_REQUIRED`.
2. **Pass (2) - PutObject (MD5)**: Java V1 & C++ natively use standard `Content-MD5` or legacy headers which work perfectly.
3. **Fail (3) - Restore**: `RestoreObject` returns `InvalidArgument`. GCS objects are live and do not require restoration.
4. **Pass (4) - Java V2 Special**: The default client omits `Content-Length: 0` on empty `PUT`s, causing GCS to reject `CopyObject` with `411 Length Required`. **Fix**: Bind `ApacheHttpClient`.
5. **Fail (5) - UploadPartCopy**: Returns `NotImplemented`. General GCS S3 API limitation.
6. **Pass (6) - Abort Multipart**: Verified. Returns `204 No Content`.
7. **Fail (7) - AWS Enums**: `InvalidStorageClass`. GCS rejects AWS-specific strings like `STANDARD_IA`.
8. **Pass (8) - GCS Strings**: Use GCS-native strings (`"NEARLINE"`, `"ARCHIVE"`) directly.
9. **Pass (9) - Go V2 PutObject**: Similar to Python, requires disabling automated checksums or setting `WHEN_REQUIRED`.
10. **Pass (10) - GCS VersionId**: Mismatch workaround. Inject `x-amz-interop-list-objects-format: enabled` and map response headers.

## Detailed Findings

### Expected Limitations
Across all SDKs, the following operations consistently failed as expected due to limitations in the GCS S3-compatible API:
1.  **Post Object Restore (`RestoreObject`)**: Returns `400 Bad Request` (InvalidArgument). GCS does not support this S3 operation.
2.  **Upload Part Copy (`UploadPartCopy`)**: Returns `NotImplemented`. GCS does not support copying parts for multipart uploads directly.

### SDK Specific Notes

#### Python (Boto3)
- Verified with `test/python_v2_http.log`.
- Successfully performed basic operations and multipart uploads.

#### Go (V1/V2)
- Verified with `test/go_v2_http.log` and `test/go_v1_http.log`.
- Both versions successfully communicated over HTTP.

#### Java (V1/V2)
- Verified with `test/java_v2_http.log` and `test/java_v1_http.log`.
- Both versions passed. Java V1 showed successful recognition of GCS native storage classes (NEARLINE, COLDLINE, ARCHIVE).

#### C++
- Verified with `test/cpp_v2_http.log`.
- Initially failed due to empty bucket name (incorrect `.env` path in test script). After fixing the path to `../../.env`, all tests passed.

## Conclusion
Standard AWS SDK operations are viable over HTTP against the GCS interoperability layer for development and testing purposes. Production workloads should continue to enforce TLS (HTTPS) for security.
