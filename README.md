# AWS S3 SDK with GCS Compatibility Tests

This project verifies the compatibility of AWS S3 SDKs (Python and Java) with the Google Cloud Storage (GCS) S3-compatible API.

## Purpose

While GCS is compatible with core S3 APIs, modern AWS SDKs often introduce features (e.g., **Flexible Checksums**, Signature V4 improvements) that may behave differently with GCS. 

This suite tests:
1.  **Core Operations**: Uploads, Downloads, Metadata, Listing.
2.  **Presigned URLs**: Generating and verifying access.
3.  **Data Integrity**: How SDKs calculate and verify checksums (e.g., MD5, CRC32) vs GCS structure.
4.  **Debug-ability**: Logging Request and Response headers to intercept signature or schema mismatches.

---

## Directory Structure

*   `python/`
    *   `v2/`: Python AWS SDK (Boto3) implementation.
*   `java/`
    *   `v1/`: Java AWS SDK 1.x implementation.
    *   `v2/`: Java AWS SDK 2.x implementation.
*   `cpp/`
    *   `v2/`: C++ AWS SDK implementation.
*   `go/`
    *   `v1/`: Go AWS SDK v1 implementation.
    *   `v2/`: Go AWS SDK v2 implementation.

---

## Test Plan Operation Matrix (13 Core Areas)

| Category | Operation | Verification Goal | GCS Compatibility Detail |
| :--- | :--- | :--- | :--- |
| **Legacy** | `ListBuckets` | Account-level access | Standard |
| **Legacy** | `Presigned URL` (GET) | Signed access | Signature version matters |
| **Object** | `PutObject` (MD5) | Integrity verification | AWS defaults vs GCS configuration |
| **Object** | `GetObject` | Basic download | Standard |
| **Object** | `HeadObject` | Metadata inspection | Standard |
| **Object** | `DeleteObject`| Clean up | Standard |
| **Object** | `CopyObject` | Server-side cloning | Supported internally |
| **Restore** | `RestoreObject` | Archive retrieval | **Incompatible**: GCS objects are instantly accessible |
| **List** | `ListObjects` (V1) | Older listing API | Supported |
| **List** | `ListObjectsV2` | Modern listing API | Supported (Recommended) |
| **List** | `ListObjectVersions` | Generation/History | Supported |
| **Multipart** | `CreateMultipartUpload`| Initiate session | Supported |
| **Multipart** | `UploadPart` | Upload data chunk | Supported |
| **Multipart** | `UploadPartCopy` | Copy object to part | **Not Supported** in GCS S3 API |
| **Multipart** | `CompleteMultipartUpload`| Finalize session | Supported |
| **Multipart** | `AbortMultipartUpload` | Cancel session | Supported |
| **Multipart** | `ListParts` | View pending parts | Supported |
| **Multipart** | `ListMultipartUploads` | View active sessions | Supported |
| **Classes** | `AWS Storage Class (Enum)` | Enum compatibility | **Incompatible**: GCS rejects AWS enums like `STANDARD_IA` |
| **Classes** | `GCS Storage Class (String)`| Native string compatibility| ✅ **Pass**: Use strings like `"NEARLINE"` via S3 SDK |

---

## 🛠️ Key Technical Findings (Workarounds)

### 1. Flexible Checksums (AWS SDK v2+)
Modern SDKs (Python Boto3, Java V2, C++) often default to "Flexible Checksums" which use `aws-chunked` encoding and trailers. GCS's S3 API does not support this and will return a **Signature Mismatch**.
- **Fix**: Set `requestChecksumCalculation` to `WHEN_REQUIRED` or disable it to avoid header/payload wrapping.

### 2. Path-Style Access
GCS often requires path-style access (`endpoint.com/bucket/key`) rather than virtual-hosted style (`bucket.endpoint.com/key`) depending on the DNS setup.
- **Fix**: Enable `.withPathStyleAccessEnabled(true)` (Java) or `useVirtualAddressing = false` (C++).

### 3. Storage Class Strings vs Enums
Standard AWS SDK Enums (e.g., `StorageClass.StandardIa`, `StorageClass.Glacier`) translate to AWS-specific strings that GCS rejects as `InvalidStorageClass`.
- **Fix**: Pass GCS-native strings directly as the `StorageClass` parameter (e.g., `"NEARLINE"`, `"COLDLINE"`, `"ARCHIVE"`).

### 4. Versioning Compatibility (Interop Header)
GCS uses `<Generation>` tags and `x-goog-generation` headers, while S3 expects `<VersionId>` and `x-amz-version-id`. 

**Solution**:
- **Request**: Inject `x-amz-interop-list-objects-format: enabled` into `ListObjectVersions` requests.
- **Response**: Map `x-goog-generation` -> `x-amz-version-id` in response headers.

We have implemented this fix across all target SDKs:
- **Python (Boto3)**: Registered `request-created` and `before-parse` event handlers.
- **Java V2**: Implemented `ExecutionInterceptor` (ModifyHttpRequest/ModifyHttpResponse).
- **Java V1**: Implemented `RequestHandler2` (beforeRequest/afterResponse).
- **Go V2**: Added `smithy` middleware to the `APIOptions` stack (Build phase for Request, custom HTTP client wrapper for Response).
- **Go V1**: Added custom `request.Handlers` to the session.
- **C++**: Implemented a custom `HttpClientFactory` bound to `SDKOptions` to proxy responses natively at the libcurl level.

---

## Best Practices for AWS-to-GCS Code

Based on standard migration patterns:

1.  **Force Path-Style Access**:
    *   AWS defaults to virtual-hosted style (`bucket.s3.amazonaws.com`).
    *   GCS frequently requires Path-Style Access (`storage.googleapis.com/bucket`).
    *   *Config*: `pathStyleAccessEnabled` (Java), `Config(signature_version='s3v4')` (Boto3 handles this better).

2.  **Endpoints**:
    *   Always explicit: `https://storage.googleapis.com`

3.  **Checksums**:
    *   Be careful with flexible checksums. If the SDK defaults to CRC32, ensure the server side supports it. GCS supports MD5 and CRC32c.

4.  **Logging Strategy**:
    *   Always configure interceptors to log `x-amz-request-id` and response status for troubleshooting.

---

## Findings & Compatibility Workarounds

### 📌 Python (Boto3)

#### 1. PutObject Signature Match Error
*   **Symptom**: `PutObject` fails with `SignatureDoesNotMatch: Invalid argument`.
*   **Cause**: Boto3 enables default checksum calculations (e.g., CRC32) sending `x-amz-sdk-checksum-algorithm` and enabling `aws-chunked` content encoding for streaming trailers, which GCS rejects for signature verification.
*   **Fix (Two Recommended Approaches)**:

#### Approach 1: Zero-Code Environment Override (Recommended)
You can entirely bypass the GCS chunking incompatibility without modifying a single line of business code by globally disabling the AWS SDK's flexible checksums via the runtime environment:
```bash
export AWS_REQUEST_CHECKSUM_CALCULATION=WHEN_REQUIRED
```

#### Approach 2: Explicit Code Configuration & High-Integrity MD5
If your business or logging requirements strictly mandate Application-Layer Hash Validation, you must explicitly disable the flexible "aws-chunked" wrapper in the client configuration, and manually inject the raw MD5 as a `Content-MD5` header:

```python
from botocore.client import Config
import hashlib, base64

# 1. Disable Flexible Checksums
client = boto3.client(
    's3',
    endpoint_url="https://storage.googleapis.com",
    config=Config(
        signature_version='s3v4',
        request_checksum_calculation='when_required' # <-- CRITICAL
    )
)

# 2. Explicit MD5 Checksum Implementation
body = b"Test Data"
md5_hash = hashlib.md5(body).digest()
md5_base64 = base64.b64encode(md5_hash).decode('utf-8')

client.put_object(
    Bucket=BUCKET, 
    Key="test.txt", 
    Body=body,
    ContentMD5=md5_base64 # Standard S3 Protocol Header
)
```

#### Explicit Checksum Incompatibility (Notes on Workarounds)
*   **Symptom**: Passing `ChecksumAlgorithm='CRC32'` or `'CRC32C'` explicitly fails with `SignatureDoesNotMatch`.
*   **Cause**: Explicit flexible checksum modes trigger the SDK to wrap the payload in an `aws-chunked` format to send the checksum as an HTTP trailer. GCS S3 API fundamentally rejects `aws-chunked` wrappers.
*   **Workaround**: Stick to standard MD5 content integrity checks using Approach 2 above. Explicitly calculate the MD5 hash and pass it via the `ContentMD5` parameter. This securely sends the data and signature flawlessly cleanly against legacy backend infrastructure.

#### 3. Multipart UploadPartCopy NotImplemented
*   **Symptom**: `UploadPartCopy` fails with `NotImplemented: A header or query you provided requested a function that is not implemented.`
*   **Conclusion**: Copying parts from an existing object in a Multipart upload is **not supported** by the GCS S3-compatible endpoint.
*   **Workaround**: Explicitly download the source data and upload it as a standard part using `UploadPart`.

#### 4. Presigned URLs
*   **Status**: ✅ **Pass**. URL generation and access verified.

#### 5. Multi-Object Delete (DeleteObjects)
*   **Symptom**: Needs to ensure batch deletions work correctly across S3 protocols.
*   **Status**: **Fully Supported (All SDKs)**. GCS natively accepts standard S3 `<Delete>` XML payloads and successfully removes objects in batch without requiring code-layer changes. Fully compatible across Python, Java (V1/V2), and Go (V1/V2).

#### 6. Multipart Abort
*   **AbortMultipartUpload**: ✅ **Supported**. Successfully deletes any previously uploaded parts and frees storage.

#### 7. Storage Classes
*   **AWS Enums**: ❌ **Fail**. `STANDARD_IA` and `GLACIER` return `InvalidStorageClass`.
*   **GCS Strings**: ✅ **Pass**. Using `StorageClass='NEARLINE'` (etc.) works perfectly through the Boto3 client.

---

### 📌 Java V1 (1.x)

#### 1. PutObject with Checksum (MD5)
*   **Conclusion**: Standard `Content-MD5` integrity verification **succeeds** correctly.
*   **Best Practice**: When uploading via InputStream, you **must** explicitly set `metadata.setContentLength(length)` to prevent the SDK from resetting offsets buffers during calculation, which triggers digestive resets corruption bugs.

#### 2. Presigned URLs
*   **Status**: ✅ **Pass**. URL generation and GET access work as expected.

#### 3. Multipart Operations
*   **UploadPartCopy**: ❌ **Fail**. Returns `NotImplemented`. General GCS S3 API limitation for cross-object copies.
*   **AbortMultipartUpload**: ✅ **Pass**. Explicitly verified with dedicated test cases. Returns `204 No Content`.

#### 4. Storage Classes
*   **AWS Enums**: ❌ **Fail**. GCS rejects `STANDARD_IA`.
*   **GCS Strings**: ✅ **Pass**. Use `.withStorageClass("NEARLINE")` on the put request.

---

### 📌 Java V2 (2.x)

#### 1. PutObject Checksum Incompatibility (MD5 Workaround)
*   **Symptom**: `403 Invalid Argument` or `SignatureDoesNotMatch`.
*   **Cause**: Explicitly passing `.checksumAlgorithm(ChecksumAlgorithm.CRC32)` (or `CRC32_C`) triggers the SDK to send the payload as `aws-chunked` with HTTP trailers. GCS does not support this structure.
*   **Workaround**: Explicitly generate a Base64 MD5 string and pass it via `.contentMD5(base64Md5)` in the `PutObjectRequest` builder. This bypasses chunking and uses standard header verification.

**Explicit MD5 Checksum Implementation:**
```java
String base64Md5 = java.util.Base64.getEncoder().encodeToString(
        java.security.MessageDigest.getInstance("MD5").digest("Test".getBytes())
);
client.putObject(PutObjectRequest.builder()
        .bucket(BUCKET)
        .key("test.txt")
        .contentMD5(base64Md5).build(), RequestBody.fromString("Test"));
```

#### 2. Presigned URLs
*   **Status**: ✅ **Pass**.
*   **Note**: Requires the correctly mapped `S3Presigner` from the `software.amazon.awssdk.services.s3.presigner` package.

#### 3. CopyObject 411 Length Required Bug (ApacheHttpClient Workaround)
*   **Symptom**: `411 Length Required`.
*   **Cause**: The default Java V2 SDK (`UrlConnectionHttpClient`) omits the `Content-Length: 0` header for requests with empty bodies. GCS strictly requires this header for `PUT` and `POST` requests, meaning `CopyObject` and `UploadPartCopy` will consistently fail.
*   **Workaround**: Bypass the default connection client by explicitly binding the `ApacheHttpClient`. 
*   **Status**: ✅ **Pass (With Workaround)**. (`UploadPartCopy` still naturally fails via standard `NotImplemented` constraints).

**Explicit Client Binding:**
```xml
<dependency>
    <groupId>software.amazon.awssdk</groupId>
    <artifactId>apache-client</artifactId>
    <version>${aws.sdk.version}</version>
</dependency>
```

```java
S3Client client = S3Client.builder()
        // ... configurations
        .httpClient(software.amazon.awssdk.http.apache.ApacheHttpClient.create())
        .build();
```

#### 4. AbortMultipartUpload
*   **Status**: ✅ **Pass**. Explicitly verified with dedicated test cases. Returns `204 No Content`.

#### 5. Storage Classes
*   **AWS Enums**: ❌ **Fail**. GCS rejects `STANDARD_IA`.
*   **GCS Strings**: ✅ **Pass**. Directly passing the String `"NEARLINE"` to the request builder succeeds.

---

### 📌 C++ SDK

#### 1. PutObject
*   **Status**: ✅ **Pass**.
*   **Note**: Successful when `requestChecksumCalculation` is set to `WHEN_REQUIRED`.

#### 2. Presigned URL
*   **Status**: ✅ **Pass**.

#### 3. Multipart
*   **UploadPartCopy**: ❌ **Fail**. GCS S3 API returns `NotImplemented`.
*   **AbortMultipartUpload**: ✅ **Pass**. Explicitly verified with dedicated test cases. Returns `204 No Content`.

#### 4. Storage Classes
*   **AWS Enums**: ❌ **Fail**. GCS rejects `STANDARD_IA` enum string mappings.
*   **GCS Strings**: ✅ **Pass**. Using strings like `"NEARLINE"`, `"COLDLINE"`, or `"ARCHIVE"` works. In the C++ SDK, this requires using `SetAdditionalCustomHeaderValue("x-amz-storage-class", "NEARLINE")` to bypass the SDK's strict enum type validation.

#### 5. Object Versioning
*   **Status**: ✅ **Pass**.
*   **Fix**: Bound a native libcurl `HttpClientFactory` wrapper (`GcsHttpClientFactory`) to `options.httpOptions.httpClientFactory_create_fn` to proxy the `x-goog-generation` header inside the raw HTTP Response, and used `SetAdditionalCustomHeaderValue` for `x-amz-interop-list-objects-format`.

---

### 📌 Go V1 SDK
*   **Status**: ✅ **Pass**.
*   **Key Features**: Reliability across all core S3 operations and multipart lifecycles. Correctly supports GCS-native storage class strings.

---

### 📌 Go V2 SDK
*   **Status**: ✅ **Pass (With Configuration)**.
*   **Key Features**: Fully compatible with GCS S3 API for all core operations, providing modern Go context support. 
*   **Required Fix**: The SDK must be configured to remove the `Accept-Encoding: identity` middleware.
*   **Checksum Workaround**: Do not use `ChecksumAlgorithm: types.ChecksumAlgorithmCrc32c` on `PutObjectInput`, as this triggers incompatible `aws-chunked` encoding. Instead, compute the MD5 manually using `crypto/md5` and pass it via `ContentMD5: aws.String(md5Base64)`.

**Explicit MD5 Checksum Implementation:**
```go
hasher := md5.New()
hasher.Write([]byte("Test"))
md5Base64 := base64.StdEncoding.EncodeToString(hasher.Sum(nil))

_, err := svc.PutObject(context.TODO(), &s3.PutObjectInput{
    Bucket:     aws.String(bucket),
    Key:        aws.String("test.txt"),
    Body:       strings.NewReader("Test"),
    ContentMD5: aws.String(md5Base64),
})
```

**Required Go V2 Configuration Setup:**
```go
cfg, _ := config.LoadDefaultConfig(context.TODO(),
    // 1. Disable automated CRC32 trailer checksums (aws-chunked)
    config.WithRequestChecksumCalculation(aws.RequestChecksumCalculationWhenRequired),
    config.WithResponseChecksumValidation(aws.ResponseChecksumValidationWhenRequired),
)

svc := s3.NewFromConfig(cfg, func(o *s3.Options) {
    o.BaseEndpoint = aws.String("https://storage.googleapis.com")
    o.UsePathStyle = true
    
    o.APIOptions = append(o.APIOptions, func(stack *middleware.Stack) error {
        // 2. Remove Accept-Encoding middleware to fix Signature Mismatch
        _, _ = stack.Finalize.Remove("DisableAcceptEncodingGzip")

        // 3. Inject interop header for Listing before Signature calculation
        if err := stack.Build.Add(middleware.BuildMiddlewareFunc("GCSVersionInterop", func(
            ctx context.Context, in middleware.BuildInput, next middleware.BuildHandler,
        ) (out middleware.BuildOutput, metadata middleware.Metadata, err error) {
            opName := middleware.GetOperationName(ctx)
            if req, ok := in.Request.(*smithy_http.Request); ok {
                if opName == "ListObjectVersions" {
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

*Note: For Response Header mapping (Generation to VersionId), wrap `cfg.HTTPClient` utilizing an interop `http.RoundTripper` before `NewFromConfig`.*
```

---

## Language-Specific Environment Patches

### Java V2 Classpath Conflict
If getting `Multiple HTTP implementations found on classpath` errors during launchers:
Explicitly bind `.httpClient(UrlConnectionHttpClient.create())` in builder chains configuration avoids load ambiguity transparently.

---

## Execution
Refer to [Walkthrough](walkthrough.md) or the specific folder structure for execution commands. 
Requires a populated `.env` file in the root.

---

## References
*   [AWS SDK Data Integrity Guide](https://docs.aws.amazon.com/sdkref/latest/guide/feature-dataintegrity.html)
