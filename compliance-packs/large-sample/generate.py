"""Writes the large sample pack: an INVENTED standard of 300 requirements, for tests of size and flow.

It is about an imaginary club that runs weather stations. Nothing in it comes from, or stands for, a real
standard. 60 hand-written sections are combined with 12 kinds of requirement; there is no chance involved,
so every run writes the same bytes. Usage: python3 -I generate.py FOLDER (new or empty); standard library only.
"""

import json
import sys
from pathlib import Path

PACK, VERSION = "sds-large", "1.0.0"
DOCUMENT = "SDS-LARGE-STD"
APPROVAL = {
    "status": "approved",
    "authoredBy": "email:synthetic-author@packs.example.test",
    "approvers": [
        {
            "principalId": f"email:reviewer-{x}@packs.example.test",
            "role": "synthetic pack reviewer",
            "qualification": f"Synthetic reviewer {x.upper()} (test only)",
            "approvedAt": f"2026-12-31T10:0{i}:00Z",
        }
        for i, x in enumerate("ab")
    ],
}

# What the pack asks about the environment and about each component.
ENVIRONMENT = {
    "station_count": ("integer", "How many weather stations does the club run?"),
    "observer_count": ("integer", "How many observers can sign in?"),
    "keeps_raw_readings": ("boolean", "Does the club keep raw readings?"),
    "keeps_home_addresses": ("boolean", "Does the club keep home addresses of observers?"),
    "writes_own_software": ("boolean", "Does the club write software of its own?"),
    "public_pages": ("boolean", "Does the club show pages to the public?"),
    "partner_feed": ("boolean", "Do partners get readings through an interface?"),
    "radio_links": ("boolean", "Do stations send their readings by radio?"),
    "field_visits": ("boolean", "Do people of the club visit stations?"),
    "buys_services": ("boolean", "Does another company run a part of the service?"),
    "second_site": ("boolean", "Is there a second site that can take over?"),
    "sends_warnings": ("boolean", "Does the club send storm warnings?"),
}
COMPONENT = {
    "holds_readings": ("boolean", "Does this component hold readings?"),
    "steers_stations": ("boolean", "Can this component change the settings of a station?"),
    "shares_sign_in": ("boolean", "Do people sign in here with their club account?"),
}

# Chapter -> sections: title, the things it is about, who looks after them, component types, and when it
# applies. "fact" means the answer is yes, "fact>n" that the number is larger; all must hold; "" is always.
CHAPTERS = [
    ("Stations and instruments", [
        ("Station register", "station entries", "register keeper", "database", ""),
        ("Instrument calibration", "calibrated thermometers", "instrument maker", "service", "station_count>0"),
        ("Mounting and shelter", "instrument shelters", "site warden", "external_system", "station_count>0"),
        ("Spare instruments", "spare barometers", "store manager", "business_function", "station_count>10"),
        ("Station clocks", "station clocks", "time keeper", "network_component", ""),
    ]),
    ("Readings on their way", [
        ("Radio senders", "radio senders", "radio officer", "network_component", "radio_links"),
        ("Collection points", "collection points", "relay operator", "service", "station_count>3"),
        ("Waiting readings", "queues of waiting readings", "relay operator", "cloud_resource", ""),
        ("Lost and doubled readings", "gap reports", "data steward", "application", "keeps_raw_readings"),
        ("Link keys", "link keys of stations", "key warden", "cryptographic_component", "radio_links"),
    ]),
    ("The archive of readings", [
        ("Raw archive", "raw archive shelves", "archivist", "database", "keeps_raw_readings"),
        ("Corrected series", "corrected series", "climatologist", "database", "keeps_raw_readings"),
        ("Copies of the archive", "archive copies", "archivist", "cloud_resource", "keeps_raw_readings second_site"),
        ("Deleting old readings", "deletion lists", "data steward", "database", "keeps_raw_readings"),
        ("Exports for researchers", "research exports", "librarian", "application", "partner_feed"),
    ]),
    ("Observers and their accounts", [
        ("Observer accounts", "observer accounts", "membership secretary", "application", ""),
        ("Guest passes", "guest passes", "membership secretary", "application", "observer_count>20"),
        ("Steering rights", "steering rights", "duty meteorologist", "service", "station_count>0"),
        ("Home addresses", "address cards", "membership secretary", "database", "keeps_home_addresses"),
        ("Leaving observers", "farewell checklists", "membership secretary", "business_function", "observer_count>5"),
    ]),
    ("Forecast software", [
        ("Model code", "forecast modules", "lead modeller", "application", "writes_own_software"),
        ("Borrowed libraries", "borrowed libraries", "build engineer", "application", "writes_own_software"),
        ("Release steps", "release trains", "build engineer", "service", "writes_own_software"),
        ("Trial forecasts", "trial forecasts", "lead modeller", "deployment_environment", "writes_own_software"),
        ("Model settings", "parameter sheets", "lead modeller", "application", ""),
    ]),
    ("Public pages and feeds", [
        ("Weather pages", "weather pages", "page editor", "application", "public_pages"),
        ("Map tiles", "map tiles", "cartographer", "cloud_resource", "public_pages"),
        ("Partner feed", "partner feeds", "feed manager", "api", "partner_feed"),
        ("Comment corner", "reader comments", "page editor", "application", "public_pages observer_count>20"),
        ("Pocket app", "pocket app editions", "app maintainer", "mobile_application", "public_pages"),
    ]),
    ("Storm warnings", [
        ("Warning levels", "warning levels", "duty meteorologist", "business_function", "sends_warnings"),
        ("Sending a warning", "warning messages", "duty meteorologist", "service", "sends_warnings"),
        ("Sirens and lamps", "siren posts", "siren mechanic", "external_system", "sends_warnings radio_links"),
        ("Recipients", "recipient lists", "contact clerk", "database", "sends_warnings"),
        ("False alarms", "withdrawn warnings", "duty meteorologist", "business_function", "sends_warnings"),
    ]),
    ("Visits to stations", [
        ("Visit plans", "visit plans", "tour planner", "business_function", "field_visits"),
        ("Tool bags", "tool bags", "store manager", "business_function", "field_visits"),
        ("Station huts", "station huts", "site warden", "external_system", "field_visits station_count>3"),
        ("Portable readers", "portable readers", "tour planner", "application", "field_visits"),
        ("Visit notes", "visit notes", "tour planner", "database", "field_visits"),
    ]),
    ("The club network", [
        ("Network map", "network drawings", "network gardener", "network_component", ""),
        ("Gateways", "gateways between zones", "network gardener", "network_component", "station_count>3"),
        ("Remote desks", "remote desks", "help desk lead", "service", "observer_count>5"),
        ("Wireless at the office", "office access points", "network gardener", "network_component", ""),
        ("Name service", "name records", "network gardener", "service", "public_pages"),
    ]),
    ("Journals and watch", [
        ("Event journals", "event journals", "night watch", "service", ""),
        ("Watch room screens", "watch room screens", "night watch", "application", "station_count>10"),
        ("Odd readings", "suspicious readings", "data steward", "service", "keeps_raw_readings"),
        ("Journal storage", "journal volumes", "archivist", "cloud_resource", ""),
        ("Hand-over book", "hand-over books", "night watch", "business_function", "observer_count>5"),
    ]),
    ("Breakdowns and recovery", [
        ("Breakdown plan", "breakdown plans", "crisis lead", "business_function", ""),
        ("Second site", "standby machines", "crisis lead", "deployment_environment", "second_site"),
        ("Power supply", "battery banks", "site warden", "external_system", "station_count>10"),
        ("Restoring data", "restore kits", "archivist", "cloud_resource", "keeps_raw_readings"),
        ("Telling members", "outage notices", "contact clerk", "business_function", "observer_count>5"),
    ]),
    ("Helpers and suppliers", [
        ("Supplier list", "supplier files", "purchasing clerk", "third_party_service_provider", "buys_services"),
        ("Contracts", "service contracts", "purchasing clerk", "third_party_service_provider", "buys_services"),
        ("Hosted machines", "hosted machines", "cloud caretaker", "cloud_resource", "buys_services second_site"),
        ("Repair shops", "repair orders", "store manager", "third_party_service_provider", "buys_services field_visits"),
        ("Volunteers", "volunteer agreements", "membership secretary", "business_function", ""),
    ]),
]  # fmt: skip

YES, FEW, MANY = "boolean", "integer<=", "integer>="
DOC, CONFIG, TALK, WATCH, TEST = "document_review", "configuration_evidence", "interview", "observation", "test"
# Kind -> title, three wordings, testing procedures, kind of evidence, questions (fact, kind, text), the number
# {n}, days the evidence stays valid, whether it may be critical. {things} and {who} come from the section.
KINDS = {
    "rules": (
        "Written rules for {things}",
        ("A current guide says how {things} are handled, and it was looked through during the last {n} months.",
         "The {who} keeps a guide to {things}. No page of it is older than {n} months without a check.",
         "How {things} are handled is written down, in words a new helper understands; the text is renewed "
         "every {n} months."),
        ((DOC,), (TALK,)), "policy",
        (("valid", YES, "Is there a guide to {things} that is in force?"),
         ("age", FEW, "How many months ago was the guide to {things} last checked?")), (6, 9, 12, 18), 365, False),
    "owner": (
        "Somebody answers for {things}",
        ("One named {who} and one deputy answer for {things}, and both can say what that means.",
         "For {things} there is a {who} with a name, and a second person for absences.",
         "Everyone in the club can find out within a day which {who} is in charge of {things}."),
        ((TALK,),), "interview_record",
        (("named", YES, "Are a {who} and a deputy named for {things}?"),), (1,), 365, False),
    "settings": (
        "Agreed settings of {things}",
        ("{Things} run with the agreed settings only. A difference is put right within {n} days.",
         "The settings of {things} match the agreed sheet; what differs is corrected in {n} days or less.",
         "Nobody runs {things} with settings of their own choice: after {n} days at the latest the agreed ones "
         "are back."),
        ((CONFIG,), (TEST,)), "configuration",
        (("agreed", YES, "Do all {things} have the agreed settings?"),
         ("days", FEW, "How many days did the slowest correction take?")), (2, 5, 7, 14), 90, True),
    "inventory": (
        "Complete list of {things}",
        ("A list names all {things} with place and purpose. It is compared with reality every {n} weeks.",
         "The {who} can show a list of {things} in which nothing is missing, compared on site every {n} weeks.",
         "No {things} exist that are not on the list; a walk-round every {n} weeks proves it."),
        ((DOC,), (WATCH,)), "inventory",
        (("complete", YES, "Does the list contain all {things}?"),
         ("weeks", FEW, "How many weeks ago was the list compared with reality?")), (4, 8, 13, 26), 180, False),
    "alarm": (
        "Alarm when {things} fail",
        ("When {things} fail or change unexpectedly, the {who} hears of it within {n} minutes.",
         "Trouble with {things} raises an alarm that reaches a person in {n} minutes or less.",
         "An alarm watches {things} day and night, and somebody answers it within {n} minutes."),
        ((CONFIG, TEST),), "log_sample",
        (("watched", YES, "Does an alarm watch all {things}?"),
         ("minutes", FEW, "After how many minutes did the slowest alarm reach a person?")), (10, 15, 30, 60), 90, True),
    "review": (
        "Regular look at {things}",
        ("The {who} looks at all {things} at least every {n} months and notes what was found.",
         "Every {n} months a second pair of eyes goes through {things}; open points get a date.",
         "{Things} are gone through one by one, no less often than every {n} months, and the result is kept."),
        ((DOC,), (TALK,)), "procedure",
        (("all", YES, "Were all {things} looked at?"),
         ("months", FEW, "How many months ago was the last look?")), (1, 3, 4, 6), 180, False),
    "retire": (
        "End of use of {things}",
        ("{Things} nobody needs are taken out of use within {n} days, and nothing of value stays on them.",
         "What is left of old {things} is gone {n} days after their last use.",
         "Unused {things} do not linger: the {who} removes them in no more than {n} days."),
        ((WATCH,), (CONFIG,)), "observation_record",
        (("gone", YES, "Are all unused {things} out of use?"),
         ("days", FEW, "After how many days were the latest ones removed?")), (10, 20, 30, 45), 180, False),
    "drill": (
        "Practice for the loss of {things}",
        ("The club practises working without {things} at least {n} times a year.",
         "Losing {things} is rehearsed {n} or more times a year, with the people who would be on duty.",
         "{n} or more rehearsals a year show that the club copes when {things} are gone."),
        ((WATCH,), (DOC,)), "test_report",
        (("rehearsals", MANY, "How many rehearsals of losing {things} took place in the last year?"),), (1, 2, 3, 4), 365, False),
    "access": (
        "Who may change {things}",
        ("Only people on the {who}'s list can change {things}; everyone else is turned away.",
         "Changing {things} needs a right that the {who} gave by name.",
         "The right to change {things} belongs to single people, never to a shared account."),
        ((CONFIG,), (TALK,)), "configuration",
        (("named_only", YES, "Can only people named by the {who} change {things}?"),
         ("strangers", FEW, "How many accounts without a named person can change {things}?")), (0,), 90, True),
    "probe": (
        "Trial attack on {things}",
        ("A test looks for weak spots of {things} every {n} months, and serious ones are closed.",
         "Somebody who did not build {things} tries every {n} months to misuse them; what works is repaired.",
         "Weak spots of {things} are searched for with a tool every {n} months, and none that is serious stays open."),
        ((TEST,),), "scan_report",
        (("serious", FEW, "How many serious weak spots of {things} are still open?"),
         ("months", FEW, "How many months ago was the last test?")), (2, 3, 6, 12), 90, True),
    "exceptions": (
        "Exceptions for {things}",
        ("Each exception for {things} has a reason, a name and an end, at most {n} weeks ahead.",
         "An exception for {things} ends by itself after {n} weeks unless the {who} renews it in writing.",
         "Whoever treats {things} differently asks first; the permission lasts {n} weeks at most."),
        ((DOC,),), "attestation",
        (("recorded", YES, "Does every exception for {things} have a reason, a name and an end?"),
         ("weeks", FEW, "For how many weeks is the longest exception valid?")), (2, 6, 8, 12), 180, False),
    "training": (
        "Training for {things}",
        ("Everyone who works with {things} was trained during the last {n} months and can show how it is done.",
         "New helpers touch {things} only after a lesson, repeated every {n} months.",
         "The {who} teaches the people who work with {things}, again after {n} months."),
        ((TALK,), (WATCH,)), "interview_record",
        (("everyone", YES, "Was everyone who works with {things} trained?"),
         ("months", FEW, "How many months ago was the oldest training?")), (6, 12, 15, 24), 365, False),
}  # fmt: skip
ORDER = list(KINDS)
SIZES = (5, 4, 6, 5, 5)  # requirements per section: 25 in each chapter
METHODS = {
    DOC: "manual_upload",
    CONFIG: "automatic",
    TALK: "interview",
    WATCH: "observation",
    TEST: "specialist_testing",
}
TRUST = {DOC: "T2_manual_upload", CONFIG: "T4_direct_system_api", TALK: "T1_customer_declaration",
         WATCH: "T6_assessor_observation", TEST: "T3_automated_scanner"}  # fmt: skip


def source(location):
    return {"documentId": DOCUMENT, "documentVersion": "1.0", "location": location}


def nested(fact, value):
    for part in reversed(fact.split(".")):
        value = {part: value}
    return value


def merged(facts):
    out = {}
    for fact, value in facts:
        at = out
        *way, last = fact.split(".")
        for part in way:
            at = at.setdefault(part, {})
        at[last] = value
    return out


def rule(rule_id, kind, requirements, procedures, location, table, good, why, cases, **more):
    """A decision table over ``table``: (fact, test that must hold, other result) in this order."""
    if table:
        inputs = [t[0] for t in table]
        rows = [{"when": [t[1] for t in table], "then": [good]}]
        for i, (_, _, otherwise) in enumerate(table[:-1]):
            unary = table[i][1]
            opposite = {"==": "!=", "<=": ">", ">=": "<", "> ": "<="}[unary[:2]] + " " + unary.split(" ")[1]
            rows.append({"when": [opposite if j == i else "-" for j in range(len(table))], "then": [otherwise]})
        rows.append({"when": ["-"] * len(table), "then": [table[-1][2]]})
        logic = {"kind": "decision_table", "hitPolicy": "first", "inputs": inputs, "outputs": ["result"], "rows": rows}
    else:
        inputs, logic = [], {"kind": "cel", "expression": f"'{good}'"}
    return {
        "schemaVersion": "1.0",
        "ruleId": rule_id,
        "ruleVersion": "1.0.0",
        "ruleType": kind,
        "standardId": "SDS",
        "standardVersion": "large-1",
        "requirementIds": requirements,
        "testingProcedureRefs": procedures,
        "sourceRef": source(location),
        "applicabilityCondition": "true",
        "inputFacts": inputs,
        "logic": logic,
        "expectedResult": good,
        "failureRationale": why,
        "requiredEvidence": more.pop("evidence", []),
        "humanReview": {"required": False},
        "effectiveDate": "2026-12-31",
        "approval": APPROVAL,
        "origin": "expert_authored",
        "regressionCases": [
            {"caseId": f"c{i}", "facts": merged(facts), "expected": expected} for i, (facts, expected) in enumerate(cases, 1)
        ],
        "rulesRuntime": ">=1.0.0 <2.0.0",
        **more,
    }


def condition(text, strict):
    """The section's condition as a table, with the result when a part of it does not hold."""
    table = []
    for part in text.split():
        name, _, number = part.partition(">")
        otherwise = "not_applicable" if strict else "investigate"
        table.append((f"environment.{name}", f"> {number}" if number else "== true", otherwise))
    return table


def holds(unary, yes):
    """A value for which the unary test holds, or does not."""
    sign, value = unary.split(" ")
    if value == "true":
        return yes
    number = int(value)
    return {"<=": number, ">=": number, ">": number + 1}[sign] if yes else {"<=": number + 1, ">=": number - 1, ">": number}[sign]


def cases_of(table, good):
    """All parts hold, each part alone does not, and nothing is known."""
    if not table:
        return [([], good)]
    cases = [([(f, holds(t, True)) for f, t, _ in table], good)]
    for i, (_, _, otherwise) in enumerate(table):
        cases.append(([(f, holds(t, j != i)) for j, (f, t, _) in enumerate(table)], otherwise))
    return [*cases, ([], "not_evaluable")]


def build():
    """The files of the pack by path."""
    head = {"schemaVersion": "1.0", "packId": PACK, "packVersion": VERSION}
    requirements, definitions, tests, rules, guides, groups = [], [], [], {}, {}, []
    number = 0  # of the section
    for c, (chapter, sections) in enumerate(CHAPTERS, 1):
        heading = {"critical": False, "assessable": False, "testingProcedures": []}
        top = f"SDL-{c}"
        requirements.append({"requirementId": top, "level": 1, "shortTitle": chapter, "sourceRef": source(str(c)), **heading})
        groups.append({"groupId": f"g{c}", "label": {"en": chapter}, "requirementPrefix": f"{top}."})
        guide = []
        for s, ((title, things, who, component, when), size) in enumerate(zip(sections, SIZES), 1):
            section = f"{top}.{s}"
            at = section[4:]
            requirements.append(
                {"requirementId": section, "parentId": top, "level": 2, "shortTitle": title, "sourceRef": source(at), **heading}
            )
            words = {"things": things, "Things": things[0].upper() + things[1:], "who": who}
            # Steps of 5 through the 12 kinds: every section gets different ones, in the order of ORDER.
            kinds = sorted({(number * 7 + 5 * i) % len(ORDER) for i in range(size)})
            own, spoken, last = [], [], None
            for k, kind in enumerate(kinds):
                name, texts, procedures, evidence, questions, numbers, days, may = KINDS[ORDER[kind]]
                n = numbers[(number + kind) % len(numbers)]
                # In the largest sections the last two are parts of the one before them.
                part = size == 6 and k >= 4
                rid = f"{section}.4.{k - 3}" if part else f"{section}.{k + 1}"
                last = last if part else rid
                where, critical = rid[4:], may and (number + kind) % 3 != 0
                words["n"] = n
                listed = [
                    {"procedureId": f"{rid}.{'ab'[i]}", "sourceRef": source(f"{where}.{'ab'[i]}"), "procedureTypes": list(types)}
                    for i, types in enumerate(procedures)
                ]
                requirements.append(
                    {
                        "requirementId": rid,
                        "parentId": last if part else section,
                        "level": 4 if part else 3,
                        "shortTitle": name.format(**words),
                        "sourceRef": source(where),
                        "normativeText": texts[number % 3].format(**words),
                        "critical": critical,
                        "testingProcedures": listed,
                    }
                )
                own.append(rid)
                refs = [p["procedureId"] for p in listed]
                types = [t for p in procedures for t in p]
                fact = "r" + where.replace(".", "_")
                trust = TRUST[CONFIG] if critical and CONFIG in types else TRUST[TEST] if critical else TRUST[types[0]]
                definition = f"{rid}-EV"
                definitions.append(
                    {
                        "definitionId": definition,
                        "factKey": fact,
                        "questions": [
                            {"fact": f, "type": t[:7], "text": text.format(**words)} for f, t, text in questions
                        ],
                        "title": f"{name.format(**words)}: {evidence.replace('_', ' ')}",
                        "requirementIds": [rid],
                        "testingProcedureIds": refs,
                        "evidenceType": evidence,
                        "acceptableSources": ["manual_export"] + (["security_test"] if TEST in types else []),
                        "targetComponentTypes": [component],
                        "collectionMethods": sorted({METHODS[t] for t in types} | {"manual_upload"}),
                        "frequency": {90: "quarterly", 180: "semi_annual", 365: "annual"}[days],
                        "coverage": ("all_in_scope_components", "per_environment", "single")[(number + k) % 3],
                        "validityDays": days,
                        "minTrustLevel": trust,
                        "humanReview": {"required": critical, **({"reviewerRole": "internal_assessor"} if critical else {})},
                        "preparationAssistAllowed": evidence == "policy",
                    }
                )  # fmt: skip
                if TALK in types:
                    spoken.append((rid, refs[types.index(TALK)]))
                table = [
                    (f"evidence.{fact}.{f}", "== true" if t == YES else f"{t[7:]} {n if f != 'serious' else 0}", "insufficient")
                    for f, t, _ in questions
                ]
                rules[f"rules/sufficiency-{where}.json"] = rule(
                    f"SDL-R-SUF-{where}", "evidence_sufficiency", [rid], refs, where, table, "sufficient",
                    f"The evidence does not show all of: {name.format(**words)}.", cases_of(table, "sufficient"),
                    evidence=[definition],
                    sufficiency={"minTrustLevel": trust, "requiredProcedureTypes": types, "maxEvidenceAgeDays": days},
                )  # fmt: skip
                if ORDER[kind] == "probe":
                    intrusive = number % 4 == 3
                    web = component in ("application", "api") and not intrusive
                    tests.append(
                        {
                            "testId": f"SDL-T-{where}",
                            "applicableStandards": ["SDS"],
                            "applicableRequirements": [rid],
                            "testingProcedureRefs": refs,
                            "objective": f"Find weak spots of {things}",
                            "methodology": "Passive analysis of the answers" if web else "Checks by somebody else than the maker",
                            "targetComponentType": component,
                            "applicabilityCondition": "true",
                            "networkPerspective": "internet" if web else "customer_internal",
                            "requiredAccess": "As an outsider" if web else "Access agreed with the " + who,
                            "requiredCredentials": "none" if web else "authenticated_user",
                            "requiredEnvironment": "production_like",
                            "supportedTools": ["zap"] if web else [],
                            "approvedProfiles": [{"profileId": "careful", "intrusive": intrusive, "maxRatePerSecond": 5}],
                            "prerequisites": ["Target ownership proof valid"],
                            "expectedEvidence": [definition],
                            "coverageCriteria": f"All {things} in scope",
                            "frequency": "quarterly",
                            "retesting": "After a repair",
                            "automationFeasibility": "full" if web else "none",
                            "testerQualifications": [] if web else ["Independent of the people who built it"],
                            "assessorInvolvement": "review",
                            "laboratoryInvolvement": "none",
                            "safetyClass": "intrusive" if intrusive else "non_destructive_active",
                            "approvalRequirements": ["testing_signatory", "plan_approver"]
                            + (["platform_testing_operations"] if intrusive else []),
                            "executionModes": ["automated_with_human_validation" if web else "manual_qualified_assessor"],
                            "limitations": "An invented test; it replaces no qualified penetration test.",
                        }
                    )  # fmt: skip
                    if number % 2:
                        table = [("environment.public_pages", "== true", "not_applicable")]
                        rules[f"rules/test-{where}.json"] = rule(
                            f"SDL-R-TEST-{where}", "test_requirement", [rid], refs, where, table, "applicable",
                            "Without public pages nobody outside can reach these.", cases_of(table, "applicable"),
                        )  # fmt: skip
            strict = number % 2 == 0
            table = condition(when, strict)
            rules[f"rules/applicability-{at}.json"] = rule(
                f"SDL-R-APP-{at}", "applicability", own, [], at, table, "applicable",
                f"Applies to clubs that have {things}." if table else "Applies to every club.", cases_of(table, "applicable"),
            )  # fmt: skip
            if spoken:
                definitions.append(
                    {
                        "definitionId": f"{section}-TALK",
                        "title": f"Conversation with the {who} about {things}",
                        "requirementIds": [r for r, _ in spoken],
                        "testingProcedureIds": [p for _, p in spoken],
                        "evidenceType": "interview_record",
                        "acceptableSources": ["manual_export"],
                        "targetComponentTypes": [component],
                        "collectionMethods": ["interview"],
                        "frequency": "once_per_assessment",
                        "coverage": "sample",
                        "sampling": "The person in charge and one other",
                        "validityDays": 365,
                        "minTrustLevel": TRUST[TALK],
                        "humanReview": {"required": True, "reviewerRole": "internal_assessor"},
                    }
                )
            guide.append(
                {
                    "sectionId": str(s),
                    "heading": f"About {things}",
                    "text": f"In an assessment the {who} usually shows {things} first. Ask for the newest record, look at its "
                    f"date, and pick two examples yourself. A promise about {things} is no proof that they are in order.",
                    "requirementIds": own,
                }
            )
            number += 1
        guides[f"knowledge/chapter-{c}.json"] = {
            **head,
            "documentId": f"SDL-GUIDE-{c}",
            "documentVersion": "1.0",
            "title": f"Invented guide: {chapter}",
            "effectiveDate": "2026-12-31",
            "source": "Invented for tests",
            "licence": "Synthetic test content, no licence restrictions",
            "sections": guide,
        }
    first = [r["requirementId"] for r in requirements if r.get("assessable", True)][:2]
    for name, otherwise in (
        ("holds_readings", "investigate"),
        ("steers_stations", "out_of_scope"),
        ("shares_sign_in", "investigate"),
    ):
        table = [(f"component.{name}", "== true", otherwise)]
        rules[f"rules/scope-{name.replace('_', '-')}.json"] = rule(
            f"SDL-R-SCOPE-{name}", "scope", first, [], "1", table, "in_scope",
            "Belongs to the service if the answer is yes.", cases_of(table, "in_scope"),
        )  # fmt: skip
    files = {
        "catalogue.json": {**head, "standardVersion": "large-1", "fullTextPermitted": True, "requirements": requirements},
        "evidence-definitions.json": {**head, "definitions": definitions},
        "test-definitions.json": {"schemaVersion": "1.0", "packId": PACK, "tests": tests},
        "discovery.json": {
            **head,
            "componentsQuestion": "Which machines, programs and services does the club use?",
            "questions": [
                {"fact": f"{space}.{fact}", "type": kind, "text": text}
                for space, asked in (("environment", ENVIRONMENT), ("component", COMPONENT))
                for fact, (kind, text) in asked.items()
            ],
        },
        "status-mapping.json": {
            "schemaVersion": "1.0",
            "packId": PACK,
            "mappings": [
                {"internalStatus": status, "officialTerm": term, "sourceRef": source("Annex A")}
                for status, term in (("satisfied", "In order"), ("not_satisfied", "Not in order"))
            ],
        },
        "ui.json": {
            "schemaVersion": "1.0",
            "packId": PACK,
            "requirementGrouping": groups,
            "disclaimers": [{"en": "An invented standard for tests. Not a certification."}],
        },
        **guides,
        **rules,
    }
    files["manifest.json"] = {
        **head,
        "displayName": {"en": "Large Synthetic Demo Standard (invented, test only)"},
        "standard": {
            "standardId": "SDS",
            "name": "Synthetic Demo Standard, large edition",
            "version": "large-1",
            "effectiveDate": "2026-12-31",
            "kind": "benchmark",
        },
        "assessmentTypes": [{"typeId": "readiness", "name": "Readiness assessment"}],
        "sourceRegister": {
            "registerEntryId": "SRC-SDS-1",
            "status": "available",
            "documents": [{"documentId": DOCUMENT, "documentVersion": "1.0", "kind": "standard"}],
        },
        "licensing": {
            "usageRights": "open_licence",
            "fullTextPermitted": True,
            "redistributionPermitted": True,
            "reference": "Synthetic test content, no licence restrictions",
        },
        "contents": {
            "requirementCatalogue": "catalogue.json",
            "rules": sorted(rules),
            "evidenceDefinitions": "evidence-definitions.json",
            "testDefinitions": "test-definitions.json",
            "discovery": "discovery.json",
            "knowledgeDocuments": sorted(guides),
            "statusMapping": "status-mapping.json",
            "uiConfiguration": "ui.json",
            "scopeCategories": [
                {"categoryId": "service", "label": {"en": "Part of the service"}, "inScope": "yes", "defaultFor": "in"},
                {"categoryId": "unclear", "label": {"en": "Needs a closer look"}, "inScope": "investigate"},
                {"categoryId": "elsewhere", "label": {"en": "Not part of the service"}, "inScope": "no", "defaultFor": "out"},
            ],
        },
        "compatibility": {"platformApi": ">=1.1.0 <2.0.0", "rulesRuntime": ">=1.0.0 <2.0.0"},
        "executableExtensions": [],
        "approval": APPROVAL,
    }
    return files


def main(argv):
    if len(argv) != 2:
        print("usage: python3 -I generate.py FOLDER", file=sys.stderr)
        return 2
    folder = Path(argv[1])
    if folder.exists() and any(folder.iterdir()):
        print(f"{folder} is not empty", file=sys.stderr)
        return 2
    for name, content in build().items():
        path = folder / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes((json.dumps(content, indent=2, ensure_ascii=True) + "\n").encode())
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
