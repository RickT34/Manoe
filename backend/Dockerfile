FROM --platform=$BUILDPLATFORM eclipse-temurin:21-jdk-noble AS keyboard
RUN apt-get update && apt-get install -y --no-install-recommends curl unzip python3 aapt
WORKDIR /src/ime
COPY ime/build.sh ime/toolchain.lock ime/AndroidManifest.xml ./
COPY ime/src src
COPY ime/test test
COPY ime/res res
RUN --mount=type=tmpfs,target=/tmp/keys XDG_CACHE_HOME=/tmp/keys bash build.sh

FROM python:3.11-slim-bookworm
RUN apt-get update && apt-get install -y --no-install-recommends adb aapt \
    && rm -rf /var/lib/apt/lists/*
COPY --from=ghcr.io/astral-sh/uv:0.13.1 /uv /usr/local/bin/uv
WORKDIR /app
COPY backend/pyproject.toml backend/uv.lock ./
RUN uv sync --locked --no-dev
ENV PATH="/app/.venv/bin:$PATH"
COPY backend/app.py backend/start.sh ./
COPY backend/droidbox/ droidbox/
COPY --from=keyboard /src/ime/build/droidbox-ime-test.apk ./droidbox-ime.apk
EXPOSE 8000 9000 5037
CMD ["bash", "start.sh"]
