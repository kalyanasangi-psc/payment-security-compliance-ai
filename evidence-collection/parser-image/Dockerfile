# The image of the isolated parser tasks (ADR-0010 amendment 14). Built from evidence-collection/ by
# `make parser-image`. It holds the locked Alpine packages, pypdf and our parser modules, and nothing
# else: no shell, no package manager. ci-cd/scripts/parser_image_check.py checks the result.
# Plain Dockerfile syntax only, so that it also builds without BuildKit.
FROM alpine:3.25@sha256:deacde40308b959536d03736c06b3d40e090189155a25fe244ec5c606cf9dc2e AS base
RUN apk add --no-cache python3
COPY uv.lock parser-image/assemble.py parser-image/packages.lock parser-image/modules.txt /build/

FROM base AS build
COPY src/psc_evidence /build/src/psc_evidence
# The packages' scripts are not run (--no-scripts): they would only set up tools that are not kept.
RUN mkdir -p /image/etc/apk \
  && cp -r /etc/apk/keys /etc/apk/repositories /image/etc/apk/ \
  && apk add --root /image --initdb --no-cache --no-scripts \
       alpine-release ca-certificates-bundle python3 tesseract-ocr tesseract-ocr-data-eng \
  && python3 -I /build/assemble.py image /image

FROM scratch AS parser
COPY --from=build /image/ /
ENV PATH=/usr/bin TMPDIR=/work
USER 10001:10001
# Fargate gives a mounted folder the owner it has here only if it is declared as a volume.
VOLUME ["/work"]
ENTRYPOINT ["python", "-I", "-m", "psc_evidence.pipeline.parser_task"]

# Never shipped: the image above plus the tests, which `make parser-image` runs in it.
FROM build AS test-tools
RUN mkdir /tools && python3 -I /build/assemble.py tests /tools

FROM parser AS test
COPY --from=test-tools /tools /test/tools
COPY clamav/clamd.conf /test/clamav/
COPY tests/pipeline/malicious_corpus.py tests/pipeline/synthetic_docs.py /test/tests/pipeline/
COPY tests/pipeline/test_parser_documents.py tests/pipeline/test_parser_limits.py /test/tests/pipeline/
COPY tests/pipeline/test_parser_task.py /test/tests/pipeline/
COPY tests/parser_image /test/tests/parser_image
ENTRYPOINT ["python", "-I", "/test/tests/parser_image/run.py"]

# Prints packages.sha256 for both architectures (`make parser-image-hashes`). No program of the other
# architecture runs. An x86 build in CI and this one must come to the same list.
FROM base AS hashes
RUN for arch in aarch64 x86_64; do \
    mkdir -p /lists/$arch/etc/apk/keys \
    && cp -L /usr/share/apk/keys/$arch/*.rsa.pub /lists/$arch/etc/apk/keys/ \
    && cp /etc/apk/repositories /lists/$arch/etc/apk/ \
    && apk add --root /lists/$arch --arch $arch --initdb --no-cache --no-scripts \
       alpine-release ca-certificates-bundle python3 tesseract-ocr tesseract-ocr-data-eng || exit 1; done
RUN python3 -I /build/assemble.py lists /lists > /packages.sha256
CMD ["cat", "/packages.sha256"]
