# The campaign's Python side: the HTTP worker (on the published Python worker SDK) and the HTTP_CALL target.
FROM python:3.12-alpine
COPY sdks/python/eventconductor-worker/src/eventconductor_worker /opt/sdk/eventconductor_worker
COPY modules/workflow-chaos/campaign/worker.py modules/workflow-chaos/campaign/target.py /campaign/
ENV PYTHONPATH=/opt/sdk PYTHONUNBUFFERED=1
RUN pip install --no-cache-dir "pyjwt[crypto]==2.10.1"
