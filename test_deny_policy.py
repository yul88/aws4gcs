import os
import json
import boto3
from botocore.exceptions import ClientError
from botocore.client import Config
from dotenv import load_dotenv

# 加载根目录的 .env 文件
script_dir = os.path.dirname(os.path.abspath(__file__))
load_dotenv(dotenv_path=os.path.join(script_dir, ".env"))

# 遵循配置提取最佳实践，优先从环境变量获取配置
ACCESS_KEY = os.getenv("AWS_ACCESS_KEY_ID")
SECRET_KEY = os.getenv("AWS_SECRET_ACCESS_KEY")
ENDPOINT_URL = os.getenv("AWS_ENDPOINT_URL")
REGION = os.getenv("AWS_REGION", "auto")
# 优先使用 TEST_BUCKET_NAME，如果没有则回退到 TEST_BUCKET，最后是默认值
BUCKET_NAME = os.getenv("TEST_BUCKET_NAME", os.getenv("TEST_BUCKET", "deckardy_tag_policy_test"))
TEST_BLOB_NAME = "deny_policy_test_file.txt"

def print_error_details(e: ClientError):
    print("  [📄 Server Error Details]:")
    # 将字典格式化输出，并增加缩进
    formatted_json = json.dumps(e.response, indent=4, ensure_ascii=False)
    for line in formatted_json.splitlines():
        print(f"    {line}")

def test_deny_policy(bucket_name: str) -> None:
    print(f"🔍 开始测试目标 Bucket (AWS SDK): {bucket_name}\n")
    
    try:
        # 初始化 Boto3 客户端
        client = boto3.client(
            's3',
            aws_access_key_id=ACCESS_KEY,
            aws_secret_access_key=SECRET_KEY,
            endpoint_url=ENDPOINT_URL,
            region_name=REGION,
            config=Config(
                signature_version='s3v4',
                request_checksum_calculation='when_required'
            )
        )
    except Exception as e:
        print(f"初始化 Boto3 客户端失败 (请检查 .env 配置): {e}")
        return

    # ==========================================
    # 测试 1: List Objects (列出对象)
    # ==========================================
    print("▶️ 测试 1: 尝试列出 Bucket 中的对象 (ListObjectsV2)")
    try:
        client.list_objects_v2(Bucket=bucket_name, MaxKeys=1)
        print("  [❌ 策略未拦截] 操作成功：能够列出文件列表。")
    except ClientError as e:
        if e.response['Error']['Code'] in ['403', 'AccessDenied']:
            print(f"  [✅ 策略已生效] 403 Forbidden 成功拦截 List 操作。详情: {e.response['Error'].get('Message', e)}")
            print_error_details(e)
        else:
            print(f"  [⚠️ 异常报错] {e}")
            print_error_details(e)
    except Exception as e:
        print(f"  [⚠️ 异常报错] {e}")

    # ==========================================
    # 测试 2: Put Object (上传对象)
    # ==========================================
    print("\n▶️ 测试 2: 尝试上传测试文件 (PutObject)")
    try:
        client.put_object(Bucket=bucket_name, Key=TEST_BLOB_NAME, Body=b"Test content for deny policy evaluation.")
        print("  [❌ 策略未拦截] 操作成功：文件已成功上传。")
    except ClientError as e:
        if e.response['Error']['Code'] in ['403', 'AccessDenied']:
            print(f"  [✅ 策略已生效] 403 Forbidden 成功拦截 Upload 操作。详情: {e.response['Error'].get('Message', e)}")
            print_error_details(e)
        else:
            print(f"  [⚠️ 异常报错] {e}")
            print_error_details(e)
    except Exception as e:
        print(f"  [⚠️ 异常报错] {e}")

    # ==========================================
    # 测试 3: Get Object (下载对象)
    # ==========================================
    print("\n▶️ 测试 3: 尝试读取测试文件 (GetObject)")
    try:
        client.get_object(Bucket=bucket_name, Key=TEST_BLOB_NAME)
        print("  [❌ 策略未拦截] 操作成功：能够读取文件内容。")
    except ClientError as e:
        error_code = e.response['Error']['Code']
        if error_code in ['403', 'AccessDenied']:
            print(f"  [✅ 策略已生效] 403 Forbidden 成功拦截 Read 操作。详情: {e.response['Error'].get('Message', e)}")
            print_error_details(e)
        elif error_code in ['404', 'NoSuchKey']:
            print("  [💡 说明] 文件不存在，跳过读取测试（可能是上传步骤被 Deny 拦截了）。")
            print_error_details(e)
        else:
            print(f"  [⚠️ 异常报错] {e}")
            print_error_details(e)
    except Exception as e:
        print(f"  [⚠️ 异常报错] {e}")

    # ==========================================
    # 测试 4: Delete Object (删除对象)
    # ==========================================
    print("\n▶️ 测试 4: 尝试删除测试文件 (DeleteObject)")
    try:
        client.delete_object(Bucket=bucket_name, Key=TEST_BLOB_NAME)
        print("  [❌ 策略未拦截] 操作成功：文件删除请求已发送。")
    except ClientError as e:
        error_code = e.response['Error']['Code']
        if error_code in ['403', 'AccessDenied']:
            print(f"  [✅ 策略已生效] 403 Forbidden 成功拦截 Delete 操作。详情: {e.response['Error'].get('Message', e)}")
            print_error_details(e)
        elif error_code in ['404', 'NoSuchKey']:
            print("  [💡 说明] 文件不存在，跳过删除测试。")
            print_error_details(e)
        else:
            print(f"  [⚠️ 异常报错] {e}")
            print_error_details(e)
    except Exception as e:
        print(f"  [⚠️ 异常报错] {e}")

    print("\n🏁 测试结束。")

if __name__ == "__main__":
    test_deny_policy(BUCKET_NAME)
