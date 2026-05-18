import os
import boto3
import requests
import time
from dotenv import load_dotenv
from botocore.client import Config
from botocore.exceptions import ClientError

# Load environment variables from root .env
script_dir = os.path.dirname(os.path.abspath(__file__))
load_dotenv(dotenv_path=os.path.join(script_dir, "../../.env"))

ACCESS_KEY = os.getenv("AWS_ACCESS_KEY_ID")
SECRET_KEY = os.getenv("AWS_SECRET_ACCESS_KEY")
ENDPOINT_URL = os.getenv("AWS_ENDPOINT_URL")
REGION = os.getenv("AWS_REGION", "auto")
BUCKET = os.getenv("TEST_BUCKET")

def log_request(request, **kwargs):
    """Event hook to log request headers."""
    print(f"\n--- 📤 Request Headers ---")
    print(f"Method: {request.method}")
    print(f"URL: {request.url}")
    for k, v in request.headers.items():
        print(f"  {k}: {v}")

def print_response_headers(response):
    """Helper to print response headers from metadata."""
    if isinstance(response, Exception):
        print(f"❌ Error: {response}")
        return
    print(f"\n--- 📥 Response Headers (Status: {response.get('ResponseMetadata', {}).get('HTTPStatusCode')}) ---")
    headers = response.get('ResponseMetadata', {}).get('HTTPHeaders', {})
    for k, v in headers.items():
        print(f"  {k}: {v}")

def patch_s3_client_for_gcs(s3_client):
    """
    Registers event handlers to fix GCS vs S3 compatibility gaps in botocore.
    Uses the GCS interoperability header for ListObjectVersions to avoid XML patching.
    Maps x-goog-generation to x-amz-version-id for all response headers.
    """
    def _add_interop_header(request, **kwargs):
        # Inject the compatibility header for ListObjectVersions
        # This tells GCS to return standard <VersionId> tags in XML.
        request.headers['x-amz-interop-list-objects-format'] = 'enabled'

    def _map_generation_header(operation_model, response_dict, **kwargs):
        # Map 'x-goog-generation' header to 'x-amz-version-id' 
        # This fixes VersionId for HeadObject, GetObject, DeleteObject, etc.
        headers = response_dict.get('headers', {})
        if 'x-goog-generation' in headers:
            headers['x-amz-version-id'] = headers['x-goog-generation']

    # 1. Register for ListObjectVersions request creation
    s3_client.meta.events.register('request-created.s3.ListObjectVersions', _add_interop_header)

    # 2. Register for all S3 operations response parsing
    s3_client.meta.events.register('before-parse.s3', _map_generation_header)

def get_s3_client():
    """Initialize and return the S3 client."""
    client = boto3.client(
        's3',
        aws_access_key_id=ACCESS_KEY,
        aws_secret_access_key=SECRET_KEY,
        endpoint_url=ENDPOINT_URL,
        region_name=REGION,
        config=Config(
            signature_version='s3v4',
            request_checksum_calculation='when_required' # Disable default flexible checksums for GCS compatibility
        )
    )
    # Apply GCS compatibility patches
    patch_s3_client_for_gcs(client)

    client.meta.events.register('before-send', log_request)
    return client

# --- [LEGACY] ---

def test_list_buckets(client):
    print("\n=== [L] ListBuckets ===")
    try:
        response = client.list_buckets()
        print(f"✅ Success: Found {len(response['Buckets'])} buckets.")
        print_response_headers(response)
        return True
    except Exception as e:
        print_response_headers(e)
        return False



def test_presigned_url(client):
    print("\n=== [L] Presigned URL (GET) ===")
    try:
        key = "test_data/presigned_python.txt"
        client.put_object(Bucket=BUCKET, Key=key, Body="Presigned Content")
        
        url = client.generate_presigned_url('get_object', Params={'Bucket': BUCKET, 'Key': key}, ExpiresIn=3600)
        print(f"Generated URL: {url}")
        
        r = requests.get(url)
        print(f"HTTP GET Status: {r.status_code}")
        if r.status_code == 200:
            print("✅ Success: Presigned URL validated.")
            return True
        else:
            print("❌ Failed")
            return False
    except Exception as e:
        print_response_headers(e)
        return False

# --- [CUSTOMER 13] ---

def test_put_object(client):
    print("\n=== [1] PutObject (MD5) ===")
    import hashlib
    import base64
    body = b"Hello GCS with MD5"
    md5_hash = hashlib.md5(body).digest()
    md5_base64 = base64.b64encode(md5_hash).decode('utf-8')
    try:
        response = client.put_object(
            Bucket=BUCKET, 
            Key="test_data/put_test.txt", 
            Body=body, 
            Metadata={'test-meta': 'v1'},
            ContentMD5=md5_base64
        )
        print_response_headers(response)
        return True
    except Exception as e:
        print_response_headers(e)
        return False

def test_get_object(client):
    print("\n=== [1] GetObject ===")
    try:
        response = client.get_object(Bucket=BUCKET, Key="test_data/put_test.txt")
        response['Body'].read()
        print_response_headers(response)
        return True
    except Exception as e:
        print_response_headers(e)
        return False

def test_head_object(client):
    print("\n=== [1] HeadObject ===")
    try:
        response = client.head_object(Bucket=BUCKET, Key="test_data/put_test.txt")
        print_response_headers(response)
        vid = response.get('VersionId')
        print(f"Detected VersionId: {vid}")
        if vid:
            print("✅ Success: VersionId correctly retrieved from headers.")
            return True
        else:
            print("❌ Failed: VersionId missing from HeadObject response.")
            return False
    except Exception as e:
        print_response_headers(e)
        return False

def test_delete_object(client, key="test_data/put_test.txt"):
    print(f"\n=== [1] DeleteObject ({key}) ===")
    try:
        response = client.delete_object(Bucket=BUCKET, Key=key)
        print_response_headers(response)
        return True
    except Exception as e:
        # print_response_headers(e)
        return False

def test_copy_object(client):
    print("\n=== [2] CopyObject ===")
    try:
        client.put_object(Bucket=BUCKET, Key="test_data/source_copy.txt", Body="Source Content")
        response = client.copy_object(
            Bucket=BUCKET,
            Key="test_data/dest_copy.txt",
            CopySource={'Bucket': BUCKET, 'Key': 'test_data/source_copy.txt'}
        )
        print_response_headers(response)
        return True
    except Exception as e:
        print_response_headers(e)
        return False

def test_restore_object(client):
    print("\n=== [3] Post Object Restore ===")
    try:
        response = client.restore_object(
            Bucket=BUCKET,
            Key="test_data/put_test.txt",
            RestoreRequest={'Days': 1}
        )
        print_response_headers(response)
        return True
    except Exception as e:
        print_response_headers(e)
        return False

def test_list_objects_v1(client):
    print("\n=== [4] ListObjects (V1) ===")
    try:
        response = client.list_objects(Bucket=BUCKET, Prefix="test_data/", MaxKeys=5)
        print_response_headers(response)
        return True
    except Exception as e:
        print_response_headers(e)
        return False

def test_list_objects_v2(client):
    print("\n=== [5] ListObjectsV2 ===")
    try:
        response = client.list_objects_v2(Bucket=BUCKET, Prefix="test_data/", MaxKeys=5)
        print_response_headers(response)
        return True
    except Exception as e:
        print_response_headers(e)
        return False

def test_list_object_versions(client):
    print("\n=== [6] ListObjectIdentifiers (Versions) ===")
    try:
        # Create multiple versions to verify list result
        key = "test_data/version_python.txt"
        print(f"--- Preparing multi-version object: {key} ---")
        client.put_object(Bucket=BUCKET, Key=key, Body="V1")
        client.put_object(Bucket=BUCKET, Key=key, Body="V2")

        response = client.list_object_versions(Bucket=BUCKET, Prefix=key)
        print_response_headers(response)
        
        found_vids = []
        if 'Versions' in response:
            for v in response['Versions']:
                if v['Key'] == key:
                    vid = v.get('VersionId')
                    print(f"Found VersionId: {vid}")
                    if vid: found_vids.append(vid)
        
        if found_vids:
            print(f"✅ Success: Correctly parsed {len(found_vids)} version IDs from GCS S3 XML.")
            return True
        else:
            print("❌ Failed: No Version IDs found in ListObjectVersions response.")
            return False
    except Exception as e:
        print_response_headers(e)
        return False

def test_multipart_lifecycle(client):
    key = "test_data/multipart_test.bin"
    upload_id = None
    results = {}
    
    # 7. Initiate
    print("\n=== [7] Initiate Multipart Upload ===")
    try:
        response = client.create_multipart_upload(Bucket=BUCKET, Key=key)
        upload_id = response['UploadId']
        print_response_headers(response)
        results['Initiate'] = True
    except Exception as e:
        print_response_headers(e)
        return results

    # 12. List Multipart Uploads
    print("\n=== [12] List Multipart Uploads ===")
    try:
        response = client.list_multipart_uploads(Bucket=BUCKET)
        print_response_headers(response)
        results['ListUploads'] = True
    except Exception as e:
        print_response_headers(e)

    # 8. Upload Part
    print("\n=== [8] Upload Part ===")
    try:
        part_content = b"P" * (5 * 1024 * 1024) 
        response = client.upload_part(Bucket=BUCKET, Key=key, PartNumber=1, UploadId=upload_id, Body=part_content)
        etag = response['ETag']
        print_response_headers(response)
        results['UploadPart'] = True
    except Exception as e:
        print_response_headers(e)

    # 13. Upload Part Copy
    print("\n=== [13] Upload Part Copy ===")
    try:
        client.put_object(Bucket=BUCKET, Key="test_data/copy_source_part.bin", Body=b"C"*5242880)
        response = client.upload_part_copy(
            Bucket=BUCKET, Key=key, PartNumber=2, UploadId=upload_id,
            CopySource={'Bucket': BUCKET, 'Key': 'test_data/copy_source_part.bin'}
        )
        print_response_headers(response)
        results['UploadPartCopy'] = True
    except Exception as e:
        print_response_headers(e)

    # 11. List Parts
    print("\n=== [11] List Parts ===")
    try:
        response = client.list_parts(Bucket=BUCKET, Key=key, UploadId=upload_id)
        print_response_headers(response)
        results['ListParts'] = True
    except Exception as e:
        print_response_headers(e)

    # 9. Complete Multipart Upload
    if results.get('UploadPart'):
        print("\n=== [9] Complete Multipart Upload ===")
        try:
            parts = [{'ETag': etag, 'PartNumber': 1}]
            response = client.complete_multipart_upload(
                Bucket=BUCKET, Key=key, UploadId=upload_id,
                MultipartUpload={'Parts': parts}
            )
            print_response_headers(response)
            results['Complete'] = True
            upload_id = None
        except Exception as e:
            print_response_headers(e)

    # 10. Abort Multipart Upload
    if upload_id:
        print("\n=== [10] Abort Multipart Upload ===")
        try:
            response = client.abort_multipart_upload(Bucket=BUCKET, Key=key, UploadId=upload_id)
            print_response_headers(response)
            results['Abort'] = True
        except Exception as e:
            print_response_headers(e)

    return results

def test_multipart_abort(client):
    print("\n=== [10] Explicit Abort Multipart Upload ===")
    key = "test_data/abort_test.bin"
    try:
        response = client.create_multipart_upload(Bucket=BUCKET, Key=key)
        upload_id = response['UploadId']
        print(f"Initiated upload: {upload_id}")
        
        response = client.abort_multipart_upload(Bucket=BUCKET, Key=key, UploadId=upload_id)
        print_response_headers(response)
        print("✅ Success: Multipart upload aborted.")
        return True
    except Exception as e:
        print_response_headers(e)
        return False

# --- [OBJECT CLASSES] ---

def test_aws_storage_classes(client):
    print("\n=== [X] AWS Storage Classes (Enums) Compatibility ===")
    classes = ['STANDARD', 'STANDARD_IA', 'GLACIER']
    for sc in classes:
        key = f"test_data/storage_class_aws_{sc}.txt"
        print(f"\n--- Testing AWS Storage Class: {sc} ---")
        try:
            client.put_object(Bucket=BUCKET, Key=key, Body=f"AWS Enum {sc}", StorageClass=sc)
            response = client.head_object(Bucket=BUCKET, Key=key)
            mapped_sc = response.get('StorageClass', 'STANDARD (Inherited)')
            print(f"✅ GCS Mapping: {sc} -> {mapped_sc}")
        except Exception as e:
            print(f"❌ Failed for {sc}: {str(e)[:100]}")

def test_gcs_storage_classes(client):
    print("\n=== [X] GCS Native Storage Classes (Strings) Verification ===")
    classes = ['STANDARD', 'NEARLINE', 'COLDLINE', 'ARCHIVE']
    for sc in classes:
        key = f"test_data/storage_class_gcs_{sc}.txt"
        print(f"\n--- Testing GCS Native String: {sc} ---")
        try:
            response = client.put_object(Bucket=BUCKET, Key=key, Body=f"GCS Native {sc}", StorageClass=sc)
            print_response_headers(response)
            
            response = client.head_object(Bucket=BUCKET, Key=key)
            print_response_headers(response)
            
            # Check both S3 and GCS specific headers
            s3_sc = response.get('StorageClass')
            gcs_sc = response.get('ResponseMetadata', {}).get('HTTPHeaders', {}).get('x-goog-storage-class')
            
            mapped_sc = s3_sc or gcs_sc or 'STANDARD (Inherited)'
            print(f"✅ GCS Recognition: {sc} -> {mapped_sc}")
            if mapped_sc == sc:
                print(f"✅ PASS: Native string work via S3 SDK")
        except Exception as e:
            print(f"❌ Failed for {sc}: {str(e)[:100]}")

def test_multi_object_delete(client):
    print("\n=== [NEW] Multi-Object Delete ===")
    keys = [
        "test_data/multi_del_1.txt",
        "test_data/multi_del_2.txt",
        "test_data/multi_del_3.txt"
    ]
    
    # 1. Seed Objects
    print("--- Seeding objects for batch deletion ---")
    for k in keys:
        client.put_object(Bucket=BUCKET, Key=k, Body="DeleteMe")
        
    # 2. Execute DeleteObjects
    delete_payload = {
        'Objects': [{'Key': k} for k in keys],
        'Quiet': False
    }
    
    try:
        response = client.delete_objects(Bucket=BUCKET, Delete=delete_payload)
        
        deleted = response.get('Deleted', [])
        errors = response.get('Errors', [])
        
        print(f"Response Details: Deleted {len(deleted)} objects, encountered {len(errors)} errors.")
        
        if len(deleted) == len(keys) and len(errors) == 0:
            print("✅ Success: Multi-Object Delete (DeleteObjects) fully supported by GCS.")
            return True
        else:
            print(f"❌ Failed: Batch deletion reported incomplete status. Errors: {errors}")
            return False
            
    except Exception as e:
        print(f"❌ Failed: Operation rejected. Exception: {e}")
        return False

def main():
    print(f"🐍 Python SDK Version (Boto3): {boto3.__version__}")
    client = get_s3_client()
    
    # 1. Legacy
    test_list_buckets(client)

    test_presigned_url(client)

    # 2. Expanded 13
    test_put_object(client)
    test_get_object(client)
    test_head_object(client)
    test_copy_object(client)
    test_restore_object(client)
    test_list_objects_v1(client)
    test_list_objects_v2(client)
    test_list_object_versions(client)
    test_multipart_lifecycle(client)
    test_multipart_abort(client)
    test_multi_object_delete(client)
    
    # 3. Storage Classes
    test_aws_storage_classes(client)
    test_gcs_storage_classes(client)

    # Final Delete
    print("\n--- Cleaning up ---")
    test_delete_object(client, "test_data/put_test.txt")
    test_delete_object(client, "test_data/dest_copy.txt")
    test_delete_object(client, "test_data/source_copy.txt")
    test_delete_object(client, "test_data/multipart_test.bin")
    test_delete_object(client, "test_data/copy_source_part.bin")
    test_delete_object(client, "test_data/checksum_python.txt")
    test_delete_object(client, "test_data/presigned_python.txt")
    test_delete_object(client, "test_data/version_python.txt")
    for sc in ['STANDARD', 'STANDARD_IA', 'GLACIER']:
        test_delete_object(client, f"test_data/storage_class_aws_{sc}.txt")
    for sc in ['STANDARD', 'NEARLINE', 'COLDLINE', 'ARCHIVE']:
        test_delete_object(client, f"test_data/storage_class_gcs_{sc}.txt")

if __name__ == "__main__":
    main()
