cmake_minimum_required(VERSION 3.10)
project(aws4gcs-cpp-v2)

set(CMAKE_CXX_STANDARD 11)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Find AWS SDK for C++
# Use the brew prefix as a hint
set(AWSSDK_ROOT "/opt/homebrew/opt/aws-sdk-cpp")
list(APPEND CMAKE_PREFIX_PATH "${AWSSDK_ROOT}/lib/cmake")

find_package(AWSSDK REQUIRED COMPONENTS s3 core)

add_executable(aws4gcs_test_v2 main.cpp)

target_link_libraries(aws4gcs_test_v2 ${AWSSDK_LINK_LIBRARIES})
