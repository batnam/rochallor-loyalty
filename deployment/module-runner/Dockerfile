FROM python:3.12-slim
WORKDIR /runner
COPY sdk/bank-module-sdk/requirements.txt .
RUN pip install --no-cache-dir --only-binary=:all: -r requirements.txt
COPY sdk/bank-module-sdk/module_sdk.py deployment/module-runner/server.py .
ENV WASMTIME_BACKTRACE_DETAILS=0
USER 65534:65534
CMD ["python", "-B", "/runner/server.py"]
