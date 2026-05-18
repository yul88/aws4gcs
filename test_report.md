# Test Report: AWS S3 SDK with GCS Compatibility (Merged)

This report summarizes the verification tests performed across 4 SDK environments for **Legacy** cases, the **13 Expanded** operations, and **Storage Class** mapping (both AWS-style and GCS-native).

---

## 📊 Comprehensive Compatibility Matrix

| Category | Operation | Python | Java V1 | Java V2 | C++ | Go V1 | Go V2 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **Legacy** | `ListBuckets` | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Legacy** | `Presigned URL` (GET) | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Object** | `PutObject` (MD5) | ✅ Pass (1) | ✅ Pass (2) | ✅ Pass (1) | ✅ Pass (2) | ✅ Pass | ✅ Pass (9) |
| **Object** | `GetObject` | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Object** | `HeadObject` | ✅ Pass (10) | ✅ Pass (10) | ✅ Pass (10) | ✅ Pass (10) | ✅ Pass (10) | ✅ Pass (10) |
| **Object** | `DeleteObject`| ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Object** | `CopyObject` | ✅ Pass | ✅ Pass | ✅ Pass (4) | ✅ Pass | ✅ Pass | ✅ Pass |
| **Object** | `DeleteObjects` (Batch) | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Restore**| `RestoreObject`| ❌ Fail (3) | ❌ Fail (3) | ❌ Fail (3) | ❌ Fail (3) | ❌ Fail (3) | ❌ Fail (3) |
| **List** | `ListObjects` (V1) | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **List** | `ListObjectsV2` | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **List** | `ListObjectVersions` | ✅ Pass (10) | ✅ Pass (10) | ✅ Pass (10) | ✅ Pass (10) | ✅ Pass (10) | ✅ Pass (10) |
| **Multipart**| `CreateMultipart` | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Multipart**| `UploadPart` (Data) | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Multipart**| `UploadPartCopy` | ❌ Fail (5) | ❌ Fail (5) | ❌ Fail (5) | ❌ Fail (5) | ❌ Fail (5) | ❌ Fail (5) |
| **Multipart**| `CompleteMultipart` | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Multipart**| `AbortMultipart` | ✅ Pass (6) | ✅ Pass (6) | ✅ Pass (6) | ✅ Pass (6) | ✅ Pass (6) | ✅ Pass (6) |
| **Multipart**| `ListParts` | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Multipart**| `ListMultipartUploads` | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass | ✅ Pass |
| **Classes** | `AWS Storage Class (Enum)` | ❌ Fail (7) | ❌ Fail (7) | ❌ Fail (7) | ❌ Fail (7) | ❌ Fail (7) | ❌ Fail (7) |
| **Classes** | `GCS Storage Class (String)`| ✅ Pass (8) | ✅ Pass (8) | ✅ Pass (8) | ✅ Pass (8) | ✅ Pass (8) | ✅ Pass (8) |

---

## 🔍 Key Findings (Summary)

1.  **Pass (1) - PutObject (MD5) (Python & Java V2)**: `SignatureDoesNotMatch` Checksum Workarounds. If SDK defaults to "Flexible Checksums" (trailers) using algorithms like CRC32/CRC32C, it will fail because GCS does not support `aws-chunked` framing. **Fix 1 (No Code)**: Set `AWS_REQUEST_CHECKSUM_CALCULATION=WHEN_REQUIRED` environment variable to bypass checksums safely. **Fix 2 (High Integrity)**: Manually calculate MD5 and pass it explicitly via `ContentMD5`.
2.  **Pass (2) - PutObject (MD5) (Java V1 & C++)**: These SDKs natively use standard `Content-MD5` or legacy headers which work perfectly with GCS.
3.  **Fail (3) - Restore**: `InvalidArgument`. GCS objects are "live" and do not require restoration from archive.
4.  **Pass (4) - Java V2 Specials**: `411 Length Required` Bug. The default `UrlConnectionHttpClient` in the Java V2 SDK incorrectly omits the `Content-Length: 0` header on empty `PUT` requests, causing GCS to reject `CopyObject` and `UploadPartCopy` with `411 Length Required`.  **Workaround**: Explicitly binding the alternative `ApacheHttpClient` cleanly transmits the header and fully resolves the `CopyObject` compatibility! (Note: `UploadPartCopy` still hits the standard `Fail (5)` structural limitation).
5.  **Fail (5) - UploadPartCopy**: `NotImplemented`. General GCS S3 API limitation for cross-object multipart copies.
6.  **Pass (6) - Abort Multipart**: Explicitly verified with new test cases. Logs show `DELETE` requests returning `204 No Content`, confirming successful session termination across SDKs.
7.  **Fail (7) - AWS Enums**: `InvalidStorageClass`. GCS rejects AWS-specific strings like `STANDARD_IA` or `GLACIER`.
8.  **Pass (8) - GCS Strings**: Use GCS-native strings (`"NEARLINE"`, `"ARCHIVE"`, etc.) directly as strings. These are mapped correctly via the `x-amz-storage-class` header.
9.  **Pass (9) - Go V2 PutObject (MD5)**: `SignatureDoesNotMatch` Workarounds. Similar to Python/Java V2, flexible checksums will cause signature mismatch against GCS.
    *   **Reasoning & Fix**: Modern AWS SDKs wrap payloads in `aws-chunked` format when any default checksum routing is enabled. **Fix 1:** Inject `AWS_REQUEST_CHECKSUM_CALCULATION=WHEN_REQUIRED` env var. **Fix 2:** Explicitly configure the client logic to skip automatic checksums and manually compute `ContentMD5` for strict data integrity verification.
10. **Pass (10) - GCS VersionId (Interop Header) (All SDKs)**: `VersionId` / `Generation` Mismatch. GCS uses non-standard XML tags (`<Generation>`) and headers (`x-goog-generation`). 
    - **Implementation**: We have successfully implemented a header-based fix across all SDKs.
    - **Request Fix**: Injected `x-amz-interop-list-objects-format: enabled` into `ListObjectVersions` requests (forces S3-compatible XML).
    - **Response Fix**: Mapped `x-goog-generation` -> `x-amz-version-id` in response headers for all metadata operations (e.g., `HeadObject`).
    - **Status**: Completely verified and structurally authenticated within raw logs across Python, Java, C++, and Go (V1 & V2)!

## 📄 Log Files
- [python_v2.log](file:///Users/deckardy/gitlab/aws4gcs/test/python_v2.log)
- [java_v1.log](file:///Users/deckardy/gitlab/aws4gcs/test/java_v1.log)
- [java_v2.log](file:///Users/deckardy/gitlab/aws4gcs/test/java_v2.log)
- [cpp_v2.log](file:///Users/deckardy/gitlab/aws4gcs/test/cpp_v2.log)
- [go_v1.log](file:///Users/deckardy/gitlab/aws4gcs/test/go_v1.log)
- [go_v2.log](file:///Users/deckardy/gitlab/aws4gcs/test/go_v2.log)
