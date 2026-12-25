# The parser image

The image of the isolated parser tasks (ADR-0010 amendment 14). `make parser-image` builds, checks, tests and scans it. Nothing
pushes or signs it yet.

**What is in it:** 29 Alpine packages at the versions of `packages.lock` (Python 3.14, Tesseract and the libraries they need),
`pypdf` from `uv.lock`, and the modules of `modules.txt`. The final stage starts from nothing. So there is no shell, no package manager and no
other tool. `assemble.py` puts the files together; `ci-cd/scripts/parser_image_check.py` accepts only the expected result (its limits: amendment 14, residuals).

**What it needs to run:** the settings of the task definition in `infrastructure/modules/parser`: read-only file system, no
capabilities, user 10001, `/work` as a volume. The check compares user, start command, volume and environment.

## Updating

Alpine removes a package's old version when it publishes a new one. Then the build stops and names the difference.

1. Look at why Alpine changed it, mostly a security fix.
2. Put the new version into `packages.lock`. If the package has an entry in `ci-cd/licence-exceptions.json`, look at its licence again
   and change the version there.
3. **Look up the known weaknesses without a fix** for `libexpat`, `tiff`, `libpng`, `libjpeg-turbo`, `libwebp`, `leptonica`, `tesseract-ocr` and
   `python3`. The scanner does not show them for Alpine.
4. Run `make parser-image-hashes` and put its two lines into `packages.sha256`. It computes the package lists for ARM and x86 from
   Alpine's packages, without running anything of the other architecture. CI builds for x86 independently and must come to the same.
   Nothing checks the ARM line independently; only local builds use it. The full lists are in `build/parser-image/packages-*.txt`.
   A hash says nothing to a reviewer, so put the difference to the old x86 list into the pull request. The old list is in the artifact `parser-image-sbom`
   of the last weekly run on `main`, kept for 90 days; it cannot be made again once Alpine has removed a package.
5. Run `make parser-image`.

The weekly run on `main` shows new findings. The security lead (gate #24) receives them and acts within the times of NFR-SEC-05: Critical 7 days,
High 30 days. GitHub notifies whoever last changed the schedule; that person passes a failure on.

A new Alpine release (3.26 and later) means a new base digest and may mean another Python: then also `python3.14` in `assemble.py`, the check
and the tests. Alpine 3.25 is supported until November 2028.

If the parser's output changes, `PARSER_TOOL_VERSION` in `parser.py` must change too. The launcher refuses another version, so deploy image
and launcher together.

## If the build cannot find a server

Alpine's name lookup fails in some local Docker setups. Give it the addresses:
`make parser-image DOCKER_BUILD_FLAGS="--add-host cdn.alpinelinux.org:<address> --add-host files.pythonhosted.org:<address>"`.
Downloads are still checked, by Alpine's signatures and the hash in `uv.lock`.
