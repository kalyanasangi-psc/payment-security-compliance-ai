# Two images of security testing, built from security-testing/ by `make testing-images`:
#   inside    the gateway and our own check, for the containers of a test
#   practice  the practice website of `make local`
# Only Python's standard library. The first two lines are those of the parser image, so nothing more is
# downloaded where that one was built. Plain Dockerfile syntax, so that it builds without BuildKit.
FROM alpine:3.25@sha256:deacde40308b959536d03736c06b3d40e090189155a25fe244ec5c606cf9dc2e AS base
RUN apk add --no-cache python3

FROM base AS inside
COPY src/psc_testing/inside /app/inside
USER 10002:10002
ENTRYPOINT ["python3", "-I", "-B"]

FROM base AS practice
COPY practice/website.py /app/website.py
USER 10003:10003
ENTRYPOINT ["python3", "-I", "-B", "/app/website.py"]
