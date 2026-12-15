"""Seam scanning (engine 1.1.0, increment 1.5d): a value split across pages, chunks, CSV cells
or message parts is redacted on each side; values inside one part are left to the per-part scan.

Synthetic data only: the test PAN 4111 1111 1111 1111 and Luhn-invalid numbers."""

from __future__ import annotations

import json

from psc_dlp import ENGINE_VERSION, SEAM_CHARS, load, scan_seams, scan_structured, scan_text

PAN = "4111111111111111"
MARKER = "[REDACTED:pan]"


def _no_pan(*texts: object) -> bool:
    joined = json.dumps(texts)
    return all(PAN[i : i + 6] not in joined for i in range(len(PAN) - 5))


def test_engine_version_is_bumped_and_the_rule_set_is_unchanged() -> None:
    assert ENGINE_VERSION == "1.1.0"
    assert load().version == "1.0.0"
    assert SEAM_CHARS >= 19 + 18 * 4  # the longest PAN the rule set accepts


def test_a_pan_split_across_two_pages_is_redacted_on_each_side() -> None:
    page_1, page_2 = "Card on file: 4111 1111", "1111 1111 (expires soon)"
    assert scan_text(page_1).outcome == "clean" and scan_text(page_2).outcome == "clean"
    result = scan_seams([page_1, page_2])
    assert result.outcome == "redacted"
    assert result.content == (f"Card on file: {MARKER}", f"{MARKER} (expires soon)")
    assert {f.path for f in result.findings} == {"[0]", "[1]"}
    assert result.categories == ("pan",)
    assert result.ruleset_version == load().version
    assert _no_pan(result.content)
    assert all(not hasattr(f, "value") for f in result.findings)


def test_a_pan_split_at_a_chunk_cut_after_a_newline() -> None:
    # A chunk cut falls right after a "\n", which the PAN rule accepts as a separator: the two
    # chunks are contiguous text (no separator added).
    chunk_1, chunk_2 = "line one\nref 4111 1111\n", "1111 1111\nline three\n"
    result = scan_seams([chunk_1, chunk_2], separator="")
    assert result.outcome == "redacted"
    assert _no_pan(result.content)
    assert "".join(result.content).count(MARKER) == 2  # type: ignore[arg-type]
    assert str(result.content[1]).endswith("\nline three\n")  # type: ignore[index]


def test_a_pan_across_several_short_parts() -> None:
    result = scan_seams(["card 4111", "1111", "1111", "1111 end"])
    assert result.outcome == "redacted"
    assert result.content == (f"card {MARKER}", MARKER, MARKER, f"{MARKER} end")


def test_values_inside_one_part_are_left_to_the_per_part_scan() -> None:
    parts = [f"card {PAN}", "nothing here"]
    result = scan_seams(parts)
    assert result.outcome == "clean"
    assert result.content == tuple(parts)


def test_numbers_that_only_meet_at_a_seam_but_are_not_cards_stay_clean() -> None:
    parts = ["order 4111 1111", "1111 1112 shipped", "+44 20 7946", "0958 ext 12"]
    assert scan_seams(parts).outcome == "clean"
    # A long run cut by the window edge never yields a card that the whole text does not hold.
    long_run = "x " + "0" * (SEAM_CHARS + 40) + "41111111"
    assert scan_seams([long_run, "11111111 y"]).outcome == "clean"
    assert scan_text(long_run + "\n11111111 y").outcome == "clean"


def test_a_rejecting_value_across_a_seam_rejects_the_whole_input() -> None:
    result = scan_seams([f"track ;{PAN}", "=2512101123456789?"], separator="")
    assert result.outcome == "rejected"
    assert result.content is None
    assert result.categories == ("track_data",)


def test_an_encoded_value_across_a_contiguous_seam_is_rejected() -> None:
    encoded = "%20".join(["4111", "1111", "1111", "1111"])
    result = scan_seams([f"GET /pay?card={encoded[:13]}", f"{encoded[13:]}&x=1"], separator="")
    assert result.outcome == "rejected"
    assert result.reason == "prohibited content in encoded form"


def test_context_from_across_the_seam_counts() -> None:
    result = scan_seams(["request header Authorization:", "Basic dXNlcjpwYXNzd29yZDEyMw=="])
    assert result.outcome == "redacted"
    assert result.content == ("request header Authorization:", "Basic [REDACTED:token]")


def test_bad_input_fails_closed() -> None:
    assert scan_seams("not a list").outcome == "rejected"  # type: ignore[arg-type]
    assert scan_seams(["ok", 3]).outcome == "rejected"  # type: ignore[list-item]
    assert scan_seams([]).outcome == "clean"
    assert scan_seams(["only one"]).outcome == "clean"


def test_a_pan_split_across_two_csv_cells_is_redacted_in_each_cell() -> None:
    rows = [["id", "note", "amount"], ["1", "card 4111 1111", "1111 1111"], ["2", "fine", "10.00"]]
    result = scan_structured(rows)
    assert result.outcome == "redacted"
    assert result.content == [
        ["id", "note", "amount"],
        ["1", f"card {MARKER}", MARKER],
        ["2", "fine", "10.00"],
    ]
    assert {f.path for f in result.findings} == {"[1][1]", "[1][2]"}
    assert _no_pan(result.content)


def test_csv_cells_split_four_ways_and_numbers_in_cells() -> None:
    rows: list[list[object]] = [["a", "b", "c", "d", "e"], ["4111", 1111, "1111", "1111", "x"]]
    result = scan_structured(rows)
    assert result.outcome == "redacted"
    assert result.content == [["a", "b", "c", "d", "e"], [MARKER, MARKER, MARKER, MARKER, "x"]]


def test_csv_row_pass_leaves_clean_rows_and_breaks_at_non_scalars() -> None:
    clean = [["id", "a", "b"], ["1", "4111 1111", "1111 1112"]]
    assert scan_structured(clean).outcome == "clean"
    split_by_null = [["a", "b", "c"], ["4111 1111", None, "1111 1111"]]
    assert scan_structured(split_by_null).outcome == "clean"


def test_csv_row_pass_rejects_a_rejecting_value_across_cells() -> None:
    rows = [["a", "b"], ["-----BEGIN RSA", "PRIVATE KEY-----"]]
    assert scan_structured([rows[0], [rows[1][0]]]).outcome == "clean"
    result = scan_structured(rows)
    assert result.outcome == "rejected"
    assert result.content is None
    assert result.categories == ("private_key",)
