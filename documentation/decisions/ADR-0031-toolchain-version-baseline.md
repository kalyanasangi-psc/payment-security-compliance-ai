# ADR-0031 — Toolchain and runtime version baseline

| Status | **Approved** 2026-11-30 by the product owner (chat: "Approve versions"); supersedes the HLD planning values Java 21 / Spring Boot 3.x |
|---|---|
| Sources | CLAUDE.md §3 ("validate versions, compatibility, licensing … significant deviations require approval"), HLD §5, TEST_STRATEGY §5 |

**Context.** HLD §5 assumed Java 21 and Spring Boot 3.x (planning values). At implementation time (late November 2026): Spring Boot **3.5 OSS support ended 30 June 2026**; supported lines are 4.0 (OSS to 31 Dec 2026), 4.1 (to 31 Jul 2027) and 4.2 (released November 2026, to 31 Dec 2027). Node.js 26 is Active LTS (to April 2029); Node 24 is in maintenance. LangGraph's current release declares Python ≥ 3.10 with classifiers up to 3.13; 3.14 support is not yet confirmed.

**Decision.**

| Component | Version line | Support horizon | Reason |
|---|---|---|---|
| JDK | **Temurin 25 LTS** | Long-term | Newest LTS; supported by Spring Boot 4 |
| Spring Boot | **4.2.x** (+ matching Spring Modulith / Spring Security) | OSS to 31 Dec 2027 | Longest OSS window; 3.x is out of OSS support |
| Gradle | Wrapper, latest stable compatible with JDK 25 | — | Reproducible builds |
| Python | **3.13** (services, via uv) | To Oct 2029 | Highest version LangGraph declares support for |
| Node.js | **26 LTS** | To Apr 2029 | Active LTS |
| React / Vite / TypeScript | Latest stable at scaffold time | — | Recorded in lockfiles |

Exact patch versions are pinned in build files and lockfiles and listed in `IMPLEMENTATION_STATUS.md`. Upgrades follow support windows (Spring Boot minor upgrade before its OSS end).

**Alternatives.** Java 21 + Spring Boot 3.5 (rejected: no OSS support); Spring Boot 4.1 (shorter window, chosen only if 4.2 ecosystem gaps appear during scaffolding); Python 3.14 (not yet declared by LangGraph).
**Security.** Supported versions receive security patches; SCA gate enforces patch levels.
**Compliance.** Supported components are a PCI DSS expectation for the platform itself.
**Cost.** None (open source).
**Requirement impact.** HLD §5 runtime column; TEST_STRATEGY §5.
**Consequences.** HLD and TEST_STRATEGY updated to these versions when approved.

Sources: [endoflife.date — Spring Boot](https://endoflife.date/spring-boot), [Node.js release schedule](https://github.com/nodejs/release), [langgraph on PyPI](https://pypi.org/project/langgraph/).

**Implementation notes (increment 1.1, 2026-11-30).** Resolved versions: Temurin 25.0.5.1, Gradle 9.9.3 (wrapper), Spring Boot 4.2.0, Python 3.13.18, Node 26.13.1, React 19.3.1, Vite 8.4.0, Vitest 5.1.2, ESLint 10.16.0. Two deviations from "latest": **TypeScript 6.0.3** (TypeScript 7 is not yet supported by typescript-eslint 8.74) and **ArchUnit 1.5.1 instead of Spring Modulith** for module-boundary tests (Spring Modulith for the Boot 4.2 line is only at 2.2.0-M1; adopt it when GA). Exact pins are in the build files and lockfiles.
