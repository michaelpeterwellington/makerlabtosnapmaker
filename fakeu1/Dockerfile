FROM python:3.12-slim
ENV PYTHONUNBUFFERED=1 FAKE_DATA_DIR=/tmp/fakeu1
WORKDIR /srv
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY fakeu1.py page.html ./
EXPOSE 7125
CMD ["sh", "-c", "exec uvicorn fakeu1:app --host 0.0.0.0 --port ${PORT:-7125}"]
