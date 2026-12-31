"""Unit tests for the DLP rule set, validators, normalisation and engine guarantees."""

from __future__ import annotations

import base64
import json
import time
from dataclasses import replace
from pathlib import Path

import pytest
from corpus import Gen, luhn_digit

from psc_dlp import Limits, RulesetError, load, scan_seams, scan_structured, scan_text, validators
from psc_dlp import rules as rules_module
from psc_dlp.normalise import normalise

PAN = "4111111111111111"


# ---------- rule set ----------


def test_the_packaged_rule_set_is_valid_versioned_and_bounded() -> None:
    ruleset = load()
    assert len(ruleset.digest) == 64
    assert {r.category for r in ruleset.rules} == rules_module.CATEGORIES
    assert any(r.log_scrub for r in ruleset.rules)


# Every released rule-set version and its digest. A change to the rule file must bump the version
# and add a line here, so two different rule sets never carry the same version (review 1.5a).
RELEASED = {
    "1.0.0": "05755b0d114f8fff58f24c2895c59ef8a034645d303def9ee8c231052d6be1f9",
    "1.1.0": "e098350400865076f5a4cff5f3b0052d79601a4fdfd1ecec07e03d161a9a18da",
    "1.2.0": "f3a4bd0eb07b37328e8e512d0de6648bee57beff6888e178ee38ba1bef12ad52",
}


def test_a_changed_rule_set_needs_a_new_version() -> None:
    ruleset = load()
    assert RELEASED.get(ruleset.version) == ruleset.digest, (
        f"rule set {ruleset.version} has digest {ruleset.digest}: bump the version and record it"
    )


def test_the_documented_schema_matches_the_loader() -> None:
    root = Path(__file__).resolve().parents[4]  # libs/psc-dlp/tests/dlp -> repository root
    schema_path = root / "documentation/architecture/schemas/dlp-ruleset.schema.json"
    schema = json.loads(schema_path.read_text("utf-8"))
    rule = schema["properties"]["rules"]["items"]["properties"]
    assert set(rule["category"]["enum"]) == rules_module.CATEGORIES
    assert set(rule["validator"]["enum"]) == rules_module.VALIDATORS
    assert set(rule["action"]["enum"]) == rules_module.ACTIONS
    assert schema["properties"]["schema"]["const"] == rules_module.SCHEMA


@pytest.mark.parametrize(
    "pattern",
    ["[0-9]+", "(?:ab)*", "a{2,}", "(?:[0-9]{1,3})+", "x.*y"],
)
def test_unbounded_quantifiers_are_refused(pattern: str) -> None:
    document = {
        "schema": rules_module.SCHEMA,
        "version": "1.0.0",
        "rules": [{"id": "x", "category": "pan", "action": "redact", "pattern": pattern}],
    }
    with pytest.raises(RulesetError, match="unbounded"):
        rules_module.parse(document)


def test_malformed_rule_sets_are_refused() -> None:
    base = {"id": "x", "category": "pan", "action": "redact", "pattern": "[0-9]{4}"}
    for change in (
        {"category": "names"},
        {"action": "allow"},
        {"validator": "eval"},
        {"group": 3},
        {"context": ["kty"]},
        {"extra": 1},
    ):
        with pytest.raises(RulesetError):
            rules_module.parse(
                {"schema": rules_module.SCHEMA, "version": "1.0.0", "rules": [{**base, **change}]}
            )
    with pytest.raises(RulesetError):
        rules_module.parse({"schema": "other", "version": "1.0.0", "rules": [base]})
    with pytest.raises(RulesetError):
        rules_module.parse({"schema": rules_module.SCHEMA, "version": "1", "rules": [base]})


def test_the_digest_is_canonical() -> None:
    a = {"schema": "s", "version": "1.0.0", "rules": [{"b": 1, "a": 2}]}
    b = {"rules": [{"a": 2, "b": 1}], "version": "1.0.0", "schema": "s"}
    assert rules_module.canonical_digest(a) == rules_module.canonical_digest(b)


# ---------- validators ----------


def test_luhn_and_pan() -> None:
    assert validators.luhn(PAN)
    assert not validators.luhn("4111111111111112")
    assert validators.is_pan("378282246310005")
    assert not validators.is_pan("1111111111111117")  # Luhn-valid, not a payment network
    assert not validators.is_pan("411111111111")  # too short
    body = "62000012345678901"
    assert validators.is_pan(body + luhn_digit(body))


def test_pan_finds_the_card_among_adjacent_numbers() -> None:
    text = f"12 {PAN[:4]} {PAN[4:8]} {PAN[8:12]} {PAN[12:]} 34"
    found = scan_text(text)
    assert found.outcome == "redacted"
    assert found.content == "12 [REDACTED:pan] 34"


def test_jwt_needs_a_json_header() -> None:
    gen = Gen(1)
    header = base64.urlsafe_b64encode(b'{"alg":"HS256"}').decode().rstrip("=")
    payload = base64.urlsafe_b64encode(b'{"sub":"x"}').decode().rstrip("=")
    token = f"{header}.{payload}.{gen.word(30)}"
    assert validators.jwt(token, (0, len(token)))
    not_json = base64.urlsafe_b64encode(b"{not json").decode().rstrip("=")
    fake = f"{not_json}.{payload}.{gen.word(30)}"
    assert not validators.jwt(fake, (0, len(fake)))


def test_iso8583_needs_field_two_and_a_valid_pan() -> None:
    message = f"0200{'7' + '0' * 15}16{PAN}000000"
    assert validators.iso8583(message, (0, len(message)))
    no_field_2 = f"0200{'3' + '0' * 15}16{PAN}000000"
    assert not validators.iso8583(no_field_2, (0, len(no_field_2)))
    bad_pan = f"0200{'7' + '0' * 15}164111111111111112000000"
    assert not validators.iso8583(bad_pan, (0, len(bad_pan)))


def test_emv_tlv_needs_a_full_parse_and_a_sensitive_tag() -> None:
    tlv = f"5A08{PAN}5F2403281231"
    assert validators.emv_tlv(tlv, (0, len(tlv)))
    harmless = "5F2403281231" + "9F0206000000001000"
    assert not validators.emv_tlv(harmless, (0, len(harmless)))
    truncated = tlv[:-2]  # no longer a complete TLV, but the 5A element is still there
    assert validators.emv_tlv(truncated, (0, len(truncated)))
    padded = f"00FF{tlv}0000"
    assert validators.emv_tlv(padded, (0, len(padded)))
    cut_pan = tlv[:12]
    assert not validators.emv_tlv(cut_pan, (0, len(cut_pan)))
    sha = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    assert not validators.emv_tlv(sha, (0, len(sha)))


# ---------- normalisation ----------


def test_normalisation_maps_every_character_back() -> None:
    text = "a​４١-x­y"
    normalised = normalise(text)
    assert normalised.text == "a41-xy"
    for i, ch in enumerate(normalised.text):
        assert normalised.text[i] == ch
        assert 0 <= normalised.origin[i] < len(text)
    assert normalised.span(1, 3) == (2, 4)


def test_obfuscated_cards_are_redacted_in_the_original_text() -> None:
    fullwidth = PAN.translate(str.maketrans("0123456789", "０１２３４５６７８９"))
    result = scan_text(f"card {fullwidth} end")
    assert result.content == "card [REDACTED:pan] end"
    split = "4111​1111​1111​1111"
    assert scan_text(f"x {split} y").content == "x [REDACTED:pan] y"


# ---------- engine guarantees ----------


def test_results_never_carry_the_value() -> None:
    for text in (f"pan {PAN}", f";{PAN}=2812101000000000?", "password=Sup3rSecret!"):
        result = scan_text(text)
        assert result.findings
        rendered = repr(result) + repr(result.findings)
        for secret in (PAN, "Sup3rSecret"):
            assert secret not in rendered


def test_reject_rules_reject_the_whole_unit() -> None:
    result = scan_text(f"track ;{PAN}=2812101000000000? and nothing else")
    assert result.outcome == "rejected"
    assert result.content is None
    assert "track_data" in result.categories


def test_redaction_is_stable_and_re_scanned() -> None:
    result = scan_text(f"password=hunter22x cvv: 123 card {PAN}")
    assert result.outcome == "redacted"
    assert isinstance(result.content, str)
    assert scan_text(result.content).outcome == "clean"


def test_a_marker_shaped_wrapper_does_not_hide_a_value() -> None:
    assert scan_text(f"[REDACTED:{PAN}]").outcome == "redacted"
    assert scan_text("password=[REDACTED:password]").outcome == "clean"


def test_an_engine_error_fails_closed(monkeypatch: pytest.MonkeyPatch) -> None:
    def boom(text: str, span: tuple[int, int]) -> list[tuple[int, int]]:
        raise RuntimeError("validator bug")

    monkeypatch.setitem(validators.VALIDATORS, "pan", boom)
    result = scan_text(f"card {PAN}")
    assert result.outcome == "rejected"
    assert result.reason == "engine error"


def test_too_little_memory_fails_closed_with_its_own_reason(monkeypatch: pytest.MonkeyPatch) -> None:
    def full(text: str, span: tuple[int, int]) -> list[tuple[int, int]]:
        raise MemoryError

    monkeypatch.setitem(validators.VALIDATORS, "pan", full)
    for result in (
        scan_text(f"card {PAN}"),
        scan_structured({"a": f"card {PAN}"}),
        scan_seams([f"card {PAN[:8]}", PAN[8:]], separator=""),
    ):
        assert (result.outcome, result.reason) == ("rejected", "out of memory")


def test_limits_fail_closed() -> None:
    assert scan_text("x" * 101, limits=Limits(max_chars=100)).reason == "too large"
    many = " ".join([f"cvv: {i:03d}" for i in range(50)])
    assert scan_text(many, limits=Limits(max_findings=10)).reason == "too many findings"
    deep: object = "x"
    for _ in range(40):
        deep = [deep]
    assert scan_structured(deep).outcome == "rejected"
    assert scan_text(b"bytes").outcome == "rejected"  # type: ignore[arg-type]


def test_structured_values_keep_their_keys() -> None:
    result = scan_structured({"user": "ann", "password": "x9!", "cards": [{"pan": PAN}]})
    assert result.outcome == "redacted"
    assert result.content == {
        "user": "ann",
        "password": "[REDACTED:password]",
        "cards": [{"pan": "[REDACTED:pan]"}],
    }
    paths = {f.path for f in result.findings}
    assert paths == {"password", "cards[0].pan"}
    assert scan_structured({PAN: "value"}).outcome == "redacted"  # keys are scanned too


def test_clean_text_is_returned_unchanged() -> None:
    text = "The PIN pad was replaced; order 4111111111111112 shipped."
    result = scan_text(text)
    assert result.outcome == "clean"
    assert result.content == text


def test_matching_is_linear_on_adversarial_input() -> None:
    hostile = [
        "1 " * 200_000,
        "4" * 400_000,
        "ab" * 200_000,
        "password=" + "a" * 300_000,
        "eyJ" + "a" * 300_000,
        "-----BEGIN " * 30_000,
        "ab " * 200_000,
        "5A " * 200_000,
        "0" * 600_000,
        "pin_" * 100_000,
    ]
    for text in hostile:
        started = time.perf_counter()
        scan_text(text, limits=replace(Limits(), max_findings=10**6))
        assert time.perf_counter() - started < 20, text[:20]


def test_two_cards_side_by_side_are_both_redacted() -> None:
    other = "5555555555554444"
    result = scan_text(f"{PAN} {other}")
    assert result.outcome == "redacted"
    assert isinstance(result.content, str)
    assert "4111" not in result.content
    assert "5555" not in result.content


def test_pins_and_card_codes_in_sentences_are_found() -> None:
    for text in ("My PIN is 4821.", "the pin code was 482100", "The CVV is 123", "Security code was 1234."):
        assert scan_text(text).outcome != "clean", text
    for text in (
        "The PIN is changed every 90 days.",
        "The PIN pad is 4 years old.",
        "The PIN is 4 digits long.",
    ):
        assert scan_text(text).outcome == "clean", text


def test_metadata_about_keys_and_pins_is_not_rejected() -> None:
    gen = Gen(3)
    for text in (
        f"cache_key={gen.hex(32, upper=False)}",
        f"public_key_fingerprint: {gen.hex(64, upper=False)}",
        f"key_id: {gen.hex(32)}",
        f"key_hash={gen.hex(64)}",
        "pin_retry_timeout_ms: 30000",
        "pin_length=4",
        "max_pin_attempts: 3",
    ):
        assert scan_text(text).outcome != "rejected", text
