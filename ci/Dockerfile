FROM ubuntu:22.04
ENV DEBIAN_FRONTEND=noninteractive
RUN apt-get update && apt-get install -y --no-install-recommends \
    python3.10 python3.10-dev python3-pip libc++-dev libc++abi-dev \
    libatomic1 clang make g++ unzip ffmpeg ca-certificates curl \
    && python3 -m pip install 'numpy==1.26.4' 'onnx==1.16.2' 'protobuf<5' \
        'pandas<3' pyyaml packaging six tqdm tabulate 'onnxsim==0.4.36' onnxruntime
