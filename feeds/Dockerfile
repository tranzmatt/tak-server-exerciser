# tak-feeds: live public-data CoT for TAK Server.  Build context is this directory.
FROM python:3.12-slim

# openssl: used to unpack .p12 client certificates.  ca-certificates: HTTPS to the public APIs.
RUN apt-get update \
 && apt-get install -y --no-install-recommends openssl ca-certificates \
 && rm -rf /var/lib/apt/lists/*

WORKDIR /app
COPY python/pyproject.toml python/README.md ./
COPY python/src ./src
RUN pip install --no-cache-dir . && rm -rf /app

# Run as an unprivileged user; configuration is mounted read-only at /config.
RUN useradd --system --uid 10001 --no-create-home tak
USER tak
WORKDIR /config
ENV PYTHONUNBUFFERED=1

ENTRYPOINT ["tak-feeds"]
CMD ["run", "-c", "/config/config.toml"]
