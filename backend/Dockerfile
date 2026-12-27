FROM python:3.11-slim-bookworm
RUN apt-get update && apt-get install -y --no-install-recommends adb \
    && rm -rf /var/lib/apt/lists/*
COPY --from=ghcr.io/astral-sh/uv:0.13.1 /uv /usr/local/bin/uv
WORKDIR /app
COPY pyproject.toml uv.lock ./
RUN uv sync --locked --no-dev
ENV PATH="/app/.venv/bin:$PATH"
COPY app.py start.sh ./
COPY droidbox/ droidbox/
EXPOSE 8000 9000 5037
CMD ["bash", "start.sh"]
