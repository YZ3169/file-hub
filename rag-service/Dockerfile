FROM python:3.11-slim

RUN addgroup --system rag && adduser --system --ingroup rag --home /app rag \
    && mkdir -p /data && chown -R rag:rag /data /app

WORKDIR /app
COPY requirements.txt ./
RUN pip install --no-cache-dir -r requirements.txt

COPY app ./app

ENV PYTHONUNBUFFERED=1 \
    SQLITE_PATH=/data/rag.db \
    HOST=0.0.0.0 \
    PORT=8090

USER rag
EXPOSE 8090
VOLUME ["/data"]

HEALTHCHECK --interval=15s --timeout=5s --start-period=20s --retries=5 \
  CMD python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8090/health', timeout=3)"

CMD ["uvicorn", "app.main:create_app", "--factory", "--host", "0.0.0.0", "--port", "8090"]
