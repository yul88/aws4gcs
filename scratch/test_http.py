import os
import boto3
from dotenv import load_dotenv
from botocore.client import Config

# Load environment variables from root .env
# Assuming this script is run from the root directory or scratch directory
script_dir = os.path.dirname(os.path.abspath(__file__))
load_dotenv(dotenv_path=os.path.join(script_dir, "../.env"))

ACCESS_KEY = os.getenv("AWS_ACCESS_KEY_ID")
SECRET_KEY = os.getenv("AWS_SECRET_ACCESS_KEY")
# We allow overriding the endpoint via environment variable for this test
ENDPOINT_URL = os.getenv("TEST_ENDPOINT_URL", "https://storage.googleapis.com")
REGION = os.getenv("AWS_REGION", "auto")

def main():
    print(f"Testing connection to endpoint: {ENDPOINT_URL}")
    print(f"Using Access Key: {ACCESS_KEY[:10]}...")
    
    try:
        client = boto3.client(
            's3',
            aws_access_key_id=ACCESS_KEY,
            aws_secret_access_key=SECRET_KEY,
            endpoint_url=ENDPOINT_URL,
            region_name=REGION,
            config=Config(
                signature_version='s3v4',
                request_checksum_calculation='when_required' # As recommended in README.md
            )
        )
        
        print("Attempting to list buckets...")
        response = client.list_buckets()
        print("✅ Success!")
        print(f"Found {len(response.get('Buckets', []))} buckets.")
        
    except Exception as e:
        print("❌ Failed!")
        print(f"Error: {e}")

if __name__ == "__main__":
    main()
