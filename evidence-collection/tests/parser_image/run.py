"""Runs the parser's tests inside the parser image (Dockerfile, stage ``test``), on its own Python and
Tesseract and under Docker's equivalents of the task's limits. ``make parser-image`` starts it."""

from __future__ import annotations

import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
TESTS = HERE.parent / "pipeline"
sys.path[:0] = [str(TESTS), str(HERE.parents[1] / "tools")]

import pytest  # noqa: E402

# These two test the launcher and the DLP stage as well, which are not in the image. They run in the
# normal suite.
NOT_HERE = ("test_the_time_for_a_file_fits_into_its_links", "test_envelope_ocr_member_is_validated")


class Nothing:
    """A test that is skipped here would be missed: the image has all that they need."""

    skipped = 0
    left_out = 0

    def pytest_runtest_logreport(self, report: pytest.TestReport) -> None:
        self.skipped += report.skipped

    def pytest_collectreport(self, report: pytest.CollectReport) -> None:
        self.skipped += report.skipped

    def pytest_deselected(self, items: list[pytest.Item]) -> None:
        self.left_out += len(items)


def main() -> int:
    nothing = Nothing()
    files = [*sorted(str(p) for p in TESTS.glob("test_parser_*.py")), str(HERE / "in_image.py")]
    # -o: the image has no configuration file; the file system is read-only.
    options = ["-q", "-rs", "-p", "no:cacheprovider", "-o", "python_files=*.py", f"--rootdir={HERE}"]
    code = pytest.main(
        [*options, "-k", " and ".join(f"not {name}" for name in NOT_HERE), *files], plugins=[nothing]
    )
    if nothing.skipped or nothing.left_out != len(NOT_HERE):
        print(
            f"{nothing.skipped} skipped, {nothing.left_out} left out: every other test must run in the image"
        )
        return 1
    return int(code)


if __name__ == "__main__":
    sys.exit(main())
