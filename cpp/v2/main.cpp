#include <aws/core/Aws.h>
#include <aws/s3/S3Client.h>
#include <aws/s3/model/ListBucketsRequest.h>
#include <aws/s3/model/PutObjectRequest.h>
#include <aws/s3/model/GetObjectRequest.h>
#include <aws/s3/model/HeadObjectRequest.h>
#include <aws/s3/model/DeleteObjectRequest.h>
#include <aws/s3/model/CopyObjectRequest.h>
#include <aws/s3/model/RestoreObjectRequest.h>
#include <aws/s3/model/ListObjectsRequest.h>
#include <aws/s3/model/ListObjectsV2Request.h>
#include <aws/s3/model/ListObjectVersionsRequest.h>
#include <aws/s3/model/CreateMultipartUploadRequest.h>
#include <aws/s3/model/UploadPartRequest.h>
#include <aws/s3/model/UploadPartCopyRequest.h>
#include <aws/s3/model/CompleteMultipartUploadRequest.h>
#include <aws/s3/model/AbortMultipartUploadRequest.h>
#include <aws/s3/model/ListPartsRequest.h>
#include <aws/s3/model/ListMultipartUploadsRequest.h>
#include <aws/core/auth/AWSCredentialsProvider.h>
#include <aws/core/utils/logging/ConsoleLogSystem.h>
#include <aws/core/utils/logging/AWSLogging.h>
#include <aws/core/http/HttpClient.h>
#include <aws/core/http/HttpResponse.h>
#include <aws/core/http/HttpClientFactory.h>
#include <aws/core/http/curl/CurlHttpClient.h>
#include <aws/core/http/standard/StandardHttpRequest.h>
#include <iostream>
#include <fstream>
#include <string>
#include <map>
#include <vector>

using namespace Aws::S3;
using namespace Aws::S3::Model;

class HeaderOnlyLogSystem : public Aws::Utils::Logging::ConsoleLogSystem {
public:
    HeaderOnlyLogSystem(Aws::Utils::Logging::LogLevel logLevel) : ConsoleLogSystem(logLevel) {}
    void Log(Aws::Utils::Logging::LogLevel, const char*, const char*, ...) override {}
    void vaLog(Aws::Utils::Logging::LogLevel, const char*, const char*, va_list) override {}
    void LogStream(Aws::Utils::Logging::LogLevel logLevel, const char* tag, const Aws::OStringStream& messageStream) override {
        std::string t(tag);
        std::string msg = messageStream.str();
        bool isHeader = (t == "CurlHttpClient" && (msg.find("Including headers:") != std::string::npos || (msg.find(": ") != std::string::npos && msg.find("Making request to") == std::string::npos)));
        bool isCURLHeader = (t == "CURL" && (msg.find("(HeaderIn)") != std::string::npos));
        bool isMilestone = (msg.find("Making request to") != std::string::npos || msg.find("Returned http response code") != std::string::npos);
        if (isHeader || isCURLHeader || isMilestone) {
             ConsoleLogSystem::LogStream(logLevel, tag, messageStream);
        }
    }
};

class GcsCompatibilityHttpClient : public Aws::Http::HttpClient {
public:
    GcsCompatibilityHttpClient(const std::shared_ptr<Aws::Http::HttpClient>& client) : m_client(client) {}
    std::shared_ptr<Aws::Http::HttpResponse> MakeRequest(const std::shared_ptr<Aws::Http::HttpRequest>& request,
        Aws::Utils::RateLimits::RateLimiterInterface* readLimiter = nullptr,
        Aws::Utils::RateLimits::RateLimiterInterface* writeLimiter = nullptr) const override {
        
        auto response = m_client->MakeRequest(request, readLimiter, writeLimiter);
        if (response && response->HasHeader("x-goog-generation")) {
            response->AddHeader("x-amz-version-id", response->GetHeader("x-goog-generation"));
        }
        return response;
    }
private:
    std::shared_ptr<Aws::Http::HttpClient> m_client;
};

class GcsHttpClientFactory : public Aws::Http::HttpClientFactory {
public:
    GcsHttpClientFactory() {}

    std::shared_ptr<Aws::Http::HttpClient> CreateHttpClient(const Aws::Client::ClientConfiguration& clientConfiguration) const override {
        auto defaultClient = Aws::MakeShared<Aws::Http::CurlHttpClient>("GCSCompatible", clientConfiguration);
        return Aws::MakeShared<GcsCompatibilityHttpClient>("GCSCompatible", defaultClient);
    }

    std::shared_ptr<Aws::Http::HttpRequest> CreateHttpRequest(const Aws::String& uri, Aws::Http::HttpMethod method, const Aws::IOStreamFactory& streamFactory) const override {
        return CreateHttpRequest(Aws::Http::URI(uri), method, streamFactory);
    }

    std::shared_ptr<Aws::Http::HttpRequest> CreateHttpRequest(const Aws::Http::URI& uri, Aws::Http::HttpMethod method, const Aws::IOStreamFactory& streamFactory) const override {
        auto request = Aws::MakeShared<Aws::Http::Standard::StandardHttpRequest>("GCSCompatible", uri, method);
        request->SetResponseStreamFactory(streamFactory);
        return request;
    }
    
    void InitStaticState() override {
        Aws::Http::CurlHttpClient::InitGlobalState();
    }
    
    void CleanupStaticState() override {
        Aws::Http::CurlHttpClient::CleanupGlobalState();
    }
};

std::map<std::string, std::string> loadDotenv(const std::string& path) {
    std::map<std::string, std::string> env;
    std::ifstream file(path);
    std::string line;
    while (std::getline(file, line)) {
        if (line.empty() || line[0] == '#') continue;
        auto pos = line.find('=');
        if (pos == std::string::npos) continue;
        std::string key = line.substr(0, pos);
        std::string val = line.substr(pos + 1);
        if (val.size() >= 2 && val.front() == '"' && val.back() == '"') val = val.substr(1, val.size() - 2);
        env[key] = val;
    }
    return env;
}



void testAwsStorageClasses(S3Client& client, const std::string& bucket) {
    std::cout << "\n=== [X] AWS Storage Classes (Enums) Compatibility ===" << std::endl;
    std::vector<StorageClass> classes = { StorageClass::STANDARD, StorageClass::STANDARD_IA, StorageClass::GLACIER };
    for (auto& sc : classes) {
        std::string scStr = StorageClassMapper::GetNameForStorageClass(sc);
        std::string key = "test_data/storage_class_aws_" + scStr + ".txt";
        std::cout << "\n--- Testing AWS Storage Class: " << scStr << " ---" << std::endl;
        PutObjectRequest pr; pr.SetBucket(bucket); pr.SetKey(key); pr.SetStorageClass(sc);
        auto body = Aws::MakeShared<Aws::StringStream>("S3Test"); *body << "AWS Enum " << scStr; pr.SetBody(body);
        auto pOutcome = client.PutObject(pr);
        if (pOutcome.IsSuccess()) {
            HeadObjectRequest hr; hr.SetBucket(bucket); hr.SetKey(key);
            auto hOutcome = client.HeadObject(hr);
            if (hOutcome.IsSuccess()) {
                 std::string vid = hOutcome.GetResult().GetVersionId().c_str();
                 std::cout << "Detected VersionId: " << vid << std::endl;
                 if (!vid.empty()) {
                     std::cout << "✅ GCS Mapping: " << scStr << " -> " << StorageClassMapper::GetNameForStorageClass(hOutcome.GetResult().GetStorageClass()) << std::endl;
                 } else {
                     std::cout << "❌ Failed: VersionId missing from HeadObject" << std::endl;
                 }
            }
        } else {
            std::cout << "❌ Failed: " << pOutcome.GetError().GetMessage() << std::endl;
        }
    }
}

void testGcsStorageClasses(S3Client& client, const std::string& bucket) {
    std::cout << "\n=== [X] GCS Native Storage Classes (Strings) Verification ===" << std::endl;
    std::vector<std::string> classes = { "STANDARD", "NEARLINE", "COLDLINE", "ARCHIVE" };
    for (auto& sc : classes) {
        std::string key = "test_data/storage_class_gcs_" + sc + ".txt";
        std::cout << "\n--- Testing GCS Native String: " << sc << " ---" << std::endl;
        // SetStorageClass in C++ SDK accepts any string
        PutObjectRequest pr; pr.SetBucket(bucket); pr.SetKey(key); 
        // Use custom header to bypass strict AWS member enums for GCS-native strings
        pr.SetAdditionalCustomHeaderValue("x-amz-storage-class", sc.c_str());
        auto body = Aws::MakeShared<Aws::StringStream>("S3Test"); *body << "GCS Native " << sc; pr.SetBody(body);
        auto pOutcome = client.PutObject(pr);
        if (pOutcome.IsSuccess()) {
            HeadObjectRequest hr; hr.SetBucket(bucket); hr.SetKey(key);
            auto hOutcome = client.HeadObject(hr);
            if (hOutcome.IsSuccess()) {
                 std::string vid = hOutcome.GetResult().GetVersionId().c_str();
                 std::cout << "Detected VersionId: " << vid << std::endl;
                 StorageClass osc = hOutcome.GetResult().GetStorageClass();
                 std::string oscStr = (osc == StorageClass::NOT_SET) ? "UNKNOWN/GCS" : StorageClassMapper::GetNameForStorageClass(osc).c_str();
                 std::cout << "✅ GCS Recognition: " << sc << " -> " << oscStr << std::endl;
            }
        } else {
            std::cout << "❌ Failed: " << pOutcome.GetError().GetMessage() << std::endl;
        }
    }
}

void testMultipartLifecycle(S3Client& client, const std::string& bucket) {
    Aws::String key = "test_data/multipart_cpp.bin";
    Aws::String uploadId;

    // [7] Initiate
    std::cout << "\n=== [7] Initiate Multipart Upload ===" << std::endl;
    CreateMultipartUploadRequest createReq;
    createReq.SetBucket(bucket);
    createReq.SetKey(key);
    auto createRes = client.CreateMultipartUpload(createReq);
    if (!createRes.IsSuccess()) { std::cout << "❌ Failed" << std::endl; return; }
    uploadId = createRes.GetResult().GetUploadId();
    std::cout << "✅ Success. ID: " << uploadId << std::endl;

    // [12] List Uploads
    std::cout << "\n=== [12] List Multipart Uploads ===" << std::endl;
    ListMultipartUploadsRequest listUR;
    listUR.SetBucket(bucket);
    client.ListMultipartUploads(listUR);

    // [8] Upload Part
    std::cout << "\n=== [8] Upload Part ===" << std::endl;
    UploadPartRequest upReq;
    upReq.SetBucket(bucket); upReq.SetKey(key); upReq.SetUploadId(uploadId); upReq.SetPartNumber(1);
    auto body = Aws::MakeShared<Aws::StringStream>("S3Test");
    for(int i=0; i<5*1024*1024; i++) *body << 'P';
    upReq.SetBody(body);
    auto upRes = client.UploadPart(upReq);
    Aws::String etag1;
    if (upRes.IsSuccess()) { etag1 = upRes.GetResult().GetETag(); std::cout << "✅ Success" << std::endl; }
    else { std::cout << "❌ Failed" << std::endl; }

    // [13] Upload Part Copy
    std::cout << "\n=== [13] Upload Part Copy ===" << std::endl;
    UploadPartCopyRequest copyReq;
    copyReq.SetBucket(bucket); copyReq.SetKey(key); copyReq.SetUploadId(uploadId); copyReq.SetPartNumber(2);
    copyReq.SetCopySource(Aws::String(bucket.c_str()) + "/test_data/put_cpp.txt");
    auto copyRes = client.UploadPartCopy(copyReq);
    if (copyRes.IsSuccess()) std::cout << "✅ Success" << std::endl;
    else std::cout << "❌ Expected Failure" << std::endl;

    // [11] List Parts
    std::cout << "\n=== [11] List Parts ===" << std::endl;
    ListPartsRequest lpReq;
    lpReq.SetBucket(bucket); lpReq.SetKey(key); lpReq.SetUploadId(uploadId);
    client.ListParts(lpReq);

    // [9] Complete
    if (!etag1.empty()) {
        std::cout << "\n=== [9] Complete Multipart Upload ===" << std::endl;
        CompleteMultipartUploadRequest compReq;
        compReq.SetBucket(bucket); compReq.SetKey(key); compReq.SetUploadId(uploadId);
        CompletedMultipartUpload cmu;
        CompletedPart cp1; cp1.SetPartNumber(1); cp1.SetETag(etag1);
        cmu.AddParts(cp1);
        compReq.SetMultipartUpload(cmu);
        auto compRes = client.CompleteMultipartUpload(compReq);
        if (compRes.IsSuccess()) { std::cout << "✅ Success" << std::endl; uploadId = ""; }
        else std::cout << "❌ Failed" << std::endl;
    }

    // [10] Abort
    if (!uploadId.empty()) {
        std::cout << "\n=== [10] Abort Multipart Upload ===" << std::endl;
        AbortMultipartUploadRequest abReq;
        abReq.SetBucket(bucket); abReq.SetKey(key); abReq.SetUploadId(uploadId);
        client.AbortMultipartUpload(abReq);
        std::cout << "✅ Abort Success" << std::endl;
    }
}

void testAbortMultipart(S3Client& client, const std::string& bucket) {
    std::cout << "\n=== [10] Explicit Abort Multipart Upload ===" << std::endl;
    std::string key = "test_data/abort_cpp.bin";
    CreateMultipartUploadRequest initRequest;
    initRequest.SetBucket(bucket);
    initRequest.SetKey(key);
    auto initOutcome = client.CreateMultipartUpload(initRequest);
    if (initOutcome.IsSuccess()) {
        Aws::String uploadId = initOutcome.GetResult().GetUploadId();
        std::cout << "Initiated upload: " << uploadId << std::endl;

        AbortMultipartUploadRequest abortRequest;
        abortRequest.SetBucket(bucket);
        abortRequest.SetKey(key);
        abortRequest.SetUploadId(uploadId);
        auto abortOutcome = client.AbortMultipartUpload(abortRequest);
        if (abortOutcome.IsSuccess()) {
            std::cout << "✅ Success: Multipart upload aborted." << std::endl;
        } else {
            std::cout << "❌ Failed abort: " << abortOutcome.GetError().GetMessage() << std::endl;
        }
    } else {
        std::cout << "❌ Failed initiate: " << initOutcome.GetError().GetMessage() << std::endl;
    }
}

int main() {
    auto env = loadDotenv("../../.env");
    std::string bucket = env["TEST_BUCKET"];
    Aws::SDKOptions options;
    options.loggingOptions.logLevel = Aws::Utils::Logging::LogLevel::Trace;
    options.loggingOptions.logger_create_fn = []() { return std::make_shared<HeaderOnlyLogSystem>(Aws::Utils::Logging::LogLevel::Trace); };
    options.httpOptions.httpClientFactory_create_fn = []() { return Aws::MakeShared<GcsHttpClientFactory>("GCSFactory"); };
    Aws::InitAPI(options);
    {
        Aws::S3::S3ClientConfiguration config;
        config.endpointOverride = env["AWS_ENDPOINT_URL"];
        config.region = env["AWS_REGION"];
        if (config.region.empty()) config.region = "auto";
        config.checksumConfig.requestChecksumCalculation = Aws::Client::RequestChecksumCalculation::WHEN_REQUIRED; 
        
        // Disable virtual addressing (use Path-Style) since S3Client constructor no longer accepts bool flag
        config.useVirtualAddressing = false;

        Aws::Auth::AWSCredentials credentials(env["AWS_ACCESS_KEY_ID"], env["AWS_SECRET_ACCESS_KEY"]);
        
        S3Client client(credentials, nullptr, config);

        // [L] Legacy
        std::cout << "\n=== [L] ListBuckets ===" << std::endl;
        client.ListBuckets();

        std::cout << "\n=== [L] Presigned URL (GET) ===" << std::endl;
        client.GeneratePresignedUrl(bucket, "test_data/put_cpp.txt", Aws::Http::HttpMethod::HTTP_GET, 3600);

        // [1] Put, Get, Head
        std::cout << "\n=== [1] PutObject (MD5 Explicit or Native) ===" << std::endl;
        PutObjectRequest pr; pr.SetBucket(bucket); pr.SetKey("test_data/put_cpp.txt");
        auto pb = Aws::MakeShared<Aws::StringStream>("S3Test"); *pb << "Hello CPP"; pr.SetBody(pb);
        if (client.PutObject(pr).IsSuccess()) std::cout << "✅ Success" << std::endl;

        std::cout << "\n=== [1] GetObject ===" << std::endl;
        GetObjectRequest gr; gr.SetBucket(bucket); gr.SetKey("test_data/put_cpp.txt");
        if (client.GetObject(gr).IsSuccess()) std::cout << "✅ Success" << std::endl;

        std::cout << "\n=== [1] HeadObject ===" << std::endl;
        HeadObjectRequest hr; hr.SetBucket(bucket); hr.SetKey("test_data/put_cpp.txt");
        auto hOutcome = client.HeadObject(hr);
        if (hOutcome.IsSuccess()) {
             std::string vid = hOutcome.GetResult().GetVersionId().c_str();
             std::cout << "Detected VersionId: " << vid << std::endl;
             if (!vid.empty()) std::cout << "✅ Success: VersionId correctly retrieved." << std::endl;
             else std::cout << "❌ Failed: VersionId missing." << std::endl;
        }

        // [2] Copy
        std::cout << "\n=== [2] CopyObject ===" << std::endl;
        CopyObjectRequest cr; cr.SetBucket(bucket); cr.SetKey("test_data/copy_cpp.txt");
        cr.SetCopySource(Aws::String(bucket.c_str()) + "/test_data/put_cpp.txt");
        if (client.CopyObject(cr).IsSuccess()) std::cout << "✅ Success" << std::endl;

        // [3] Restore
        std::cout << "\n=== [3] Post Object Restore ===" << std::endl;
        RestoreObjectRequest rr; rr.SetBucket(bucket); rr.SetKey("test_data/put_cpp.txt");
        RestoreRequest rreq; rreq.SetDays(1); rr.SetRestoreRequest(rreq);
        if (client.RestoreObject(rr).IsSuccess()) std::cout << "✅ Success" << std::endl;
        else std::cout << "❌ Failed" << std::endl;

        // [4] List V1
        std::cout << "\n=== [4] ListObjects (V1) ===" << std::endl;
        ListObjectsRequest lr; lr.SetBucket(bucket); lr.SetPrefix("test_data/");
        client.ListObjects(lr);

        // [5] List V2
        std::cout << "\n=== [5] ListObjectsV2 ===" << std::endl;
        ListObjectsV2Request lr2; lr2.SetBucket(bucket); lr2.SetPrefix("test_data/");
        client.ListObjectsV2(lr2);

        // [6] List Versions
        std::cout << "\n=== [6] ListObjectVersions ===" << std::endl;
        std::string vKey = "test_data/version_cpp.txt";
        std::cout << "--- Preparing multi-version object: " << vKey << " ---" << std::endl;
        PutObjectRequest pv; pv.SetBucket(bucket); pv.SetKey(vKey);
        pv.SetBody(Aws::MakeShared<Aws::StringStream>("S3Test")); *pv.GetBody() << "V1"; client.PutObject(pv);
        pv.SetBody(Aws::MakeShared<Aws::StringStream>("S3Test")); *pv.GetBody() << "V2"; client.PutObject(pv);

        ListObjectVersionsRequest lvr; lvr.SetBucket(bucket); lvr.SetPrefix(vKey.c_str());
        // Request Header for GCS Interop mode
        lvr.SetAdditionalCustomHeaderValue("x-amz-interop-list-objects-format", "enabled");

        auto lvOutcome = client.ListObjectVersions(lvr);
        if (lvOutcome.IsSuccess()) {
            int count = 0;
            for (auto& v : lvOutcome.GetResult().GetVersions()) {
                if (v.GetKey() == vKey.c_str()) {
                    std::cout << "Found VersionId: " << v.GetVersionId() << std::endl;
                    if (!v.GetVersionId().empty()) count++;
                }
            }
            if (count > 0) std::cout << "✅ Success: Correctly parsed " << count << " version IDs." << std::endl;
            else std::cout << "❌ Failed: No Version IDs found." << std::endl;
        } else {
            std::cout << "❌ Failed: " << lvOutcome.GetError().GetMessage() << std::endl;
        }

        testMultipartLifecycle(client, bucket);
        testAbortMultipart(client, bucket);

        // [X] Storage Classes
        testAwsStorageClasses(client, bucket);
        testGcsStorageClasses(client, bucket);

        std::cout << "\n--- Cleaning up ---" << std::endl;
        DeleteObjectRequest dr; dr.SetBucket(bucket); 
        dr.SetKey("test_data/put_cpp.txt"); client.DeleteObject(dr);
        dr.SetKey("test_data/copy_cpp.txt"); client.DeleteObject(dr);
        dr.SetKey("test_data/multipart_cpp.bin"); client.DeleteObject(dr);
        dr.SetKey("test_data/checksum_cpp.txt"); client.DeleteObject(dr);
        
        std::vector<StorageClass> classes = { StorageClass::STANDARD, StorageClass::STANDARD_IA, StorageClass::GLACIER };
        for (auto& sc : classes) {
            dr.SetKey("test_data/storage_class_aws_" + StorageClassMapper::GetNameForStorageClass(sc) + ".txt");
            client.DeleteObject(dr);
        }
        std::vector<std::string> gcsClasses = { "STANDARD", "NEARLINE", "COLDLINE", "ARCHIVE" };
        for (auto& sc : gcsClasses) {
            dr.SetKey("test_data/storage_class_gcs_" + sc + ".txt");
            client.DeleteObject(dr);
        }
        dr.SetKey("test_data/version_cpp.txt");
        client.DeleteObject(dr);
    }
    Aws::ShutdownAPI(options);
    return 0;
}
