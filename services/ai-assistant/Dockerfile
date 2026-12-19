# ai-assistant image. Build from the REPOSITORY ROOT so the docs can be baked in:
#   docker build -f services/ai-assistant/Dockerfile -t upimesh/ai-assistant:local .
# (services/ai-assistant/Dockerfile.dockerignore limits what is sent to the builder.)
FROM python:3.15-slim

ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 PIP_NO_CACHE_DIR=1 PIP_DISABLE_PIP_VERSION_CHECK=1

RUN groupadd --gid 10001 app && useradd --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin app
WORKDIR /app

COPY services/ai-assistant/requirements.txt .
# Install the app's pinned libraries, then remove the installers: pip and setuptools
# are not needed to run the service, and pip's bundled copy of setuptools code is
# what the image scanner flagged.
RUN pip install -r requirements.txt && pip uninstall -y pip setuptools

COPY services/ai-assistant/upi_ai ./upi_ai
# The RAG knowledge base: the project's own documentation.
COPY docs ./knowledge/docs
COPY README.md ./knowledge/README.md

ENV DOCS_DIR=/app/knowledge/docs
USER 10001:10001
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=3s --start-period=20s --retries=6 \
  CMD python -c "import urllib.request,sys; sys.exit(0 if urllib.request.urlopen('http://127.0.0.1:8080/api/ai/health', timeout=2).status == 200 else 1)"

CMD ["uvicorn", "upi_ai.main:create_app_from_env", "--factory", "--host", "0.0.0.0", "--port", "8080", \
     "--proxy-headers", "--forwarded-allow-ips", "*", "--timeout-graceful-shutdown", "20", "--no-access-log"]
