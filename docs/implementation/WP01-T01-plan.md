# WP01-T01 Implementation Plan

> For agentic workers: use superpowers:executing-plans inline; this user explicitly authorized implementation without another approval round.

**Goal:** Deliver Java 17 public contracts, independent service artifacts and executable contract/build checks; no installation business or infrastructure services.

**Architecture:** A new `platform/` Maven reactor keeps implementation separate from historical designs. Pure-JDK contracts and SDK are upstream of a Jackson adapter and two independently packaged Spring applications. Verification is a test-only consumer.

**Tech Stack:** Local Temurin 17.0.19+10, Maven 3.9.10; Boot 4.0.10 / Cloud 2025.1.5 / Alibaba 2025.1.0.0 candidates subject to real resolution.

**Spec:** ../../WP01开工准备_阻塞决策收敛与首批编码任务清单_V0.3.md and ../../WP01实施准入_最小公共契约与技术选型评审_V0.1.md, plus current user authorization accepting K3a.

## Global constraints

- Java 17, MySQL 8.0/InnoDB, Maven; Vue 3 deferred to T06.
- No database/middleware startup or connections; no T02+ business implementation.
- No framework/private plugin types in public API; business SQL only Mapper.xml.
- K2/K5/K3b remain unapproved. Preview DTO is a candidate descriptor, not enabling that capability.
- Historical documents unchanged. No existing Git repository: work in new platform directory; no worktree/commit fabricated.

## Review focus

1. Duplicate fields/trailing JSON/unknown semantic fields must not silently enter a manifest.
2. Large integers, decimal scale, missing/null and timestamp precision must round-trip without conversion through double.
3. Optional capability fallback is explicit; a manifest declaration is not a grant or a runtime-support claim.
4. Identity/path validation must not conflate opaque IDs with package paths or allow traversal.
5. Reference expiry is authorization expiry, not proof of release; public DTOs cannot authorize holders.

## Task 1 — Public contracts and SDK view

Files: platform/contracts/src/{main,test}/java/io/gewu/platform/contracts/**;
platform/operator-sdk/src/{main,test}/java/io/gewu/platform/sdk/ConfigView.java.
Interfaces: sealed PublicValue tree, FieldValue absence, typed IDs/digest/revision, Manifest nested descriptors, Diagnostic, install/reference/preview DTO records.
- [x] Write tests for literal digest, precision/ranges, manifest rejection and capability negotiation, scoped identities/reference lifetimes.
- [x] Run test compilation to observe missing contracts, implement validating immutable values, then run tests green.
- [x] SDK ConfigView consumes ObjectValue, exposes FieldValue; no fabricated Planner/Factory/runtime stubs. Document unresolved signature closure for T04.

## Task 2 — Wire adapter

Files: platform/contract-json/src/{main,test}/java/io/gewu/platform/json/**.
Interfaces: PublicValueJsonCodec.encode/decode with explicit ValueType declarations; ManifestJsonCodec.read/write; transport DTO record mapping through dedicated adapter.
- [x] Write duplicate/unknown-field, exact-wire, nested error-pointer and roundtrip tests, observe red.
- [x] Implement strict bounded Jackson 3 adapter, no global polymorphic typing, no network Schema references.
- [x] Green contract suite; schema-library compatibility characterization only, no T03 package validator.

## Task 3 — Service artifacts and engineering gates

Files: platform/{package-service,workbench-service}/src/**; platform/build-verification/src/test/**; platform/pom.xml and module poms.
- [x] Write context/architecture/artifact checks before application entrypoints.
- [x] Build two minimal Boot applications with compatibility verifier enabled, no business endpoints or persistence starter in runtime.
- [x] Verification consumer resolves Nacos/MyBatis/JDBC/MinIO/Schema; class linkage without connecting servers.
- [x] Verify pure-public dependency/bytecode boundaries, no inline SQL, Java17, two executable jars; negative fixtures prove guard rejects violations.

## Task 4 — Evidence and handoff

- [x] Run full Maven verify, capture dependency trees/effective versions and SHA-256 artifacts.
- [x] Fresh code review; fix material findings with regression tests; rerun affected and full checks.
- [x] README and acceptance report distinguish tested local contracts from untested DB/server/browser/installation behavior. T02/T03 handoff and remaining policy gates explicit.

## Ledger

- Initial: no source/build baseline and no Git repository. Java command uses 17; Maven inherited JAVA_HOME uses 8. Set JAVA_HOME only for each build process.
- Ruling: current user authorizes implementation; no extra plan approval gate. No SDK runtime stubs; signature closure report satisfies T01 listing, actual unresolved entrances remain blocked at T04.

- Task 1/2: contract tests passed (8+1+11). RED logs record missing types before code; initial implementation escape typo fixed before green.
- Task 3: full verify passed with 29 tests, two executable jars, Cloud verifier enabled. Local schema/linkage only; no server connections.
- Ruling: global mirror timed out resolving Plexus plugin dependencies; project-only Central settings used, no machine settings edited.
- Ruling: pure DTO transport uses an explicit record allowlist, not arbitrary Jackson polymorphism. No runtime SDK stubs.

- Final review: independent reviewer found three Important issues (optional/null distinction, JSON Pointer regex stack overflow, decimal pre-conversion budget). Accepted on source/spec evidence.
- Review RED: 09-review-red reproduces StackOverflowError; 10-wire-review-red reproduces missing explicit-null rejection and missing decimal limit category.
- Fix pass: linear pointer scan, explicit-null-only PreviewContext field with required presence, declared decimal length/significant-digit/scale checks before BigDecimal. Final full verification in progress.
- Review exclusions/ruling: installation/auth/actual archive validation/entrypoint runtime/server/browser are explicitly outside T01; their absence remains handoff limitations, not claimed capabilities.

- Task 4: complete. Final verify: 34 tests, zero failures/errors/skips; evidence/11-final-verify.log and build-summary.json. All three Important review findings regression-tested and fixed.
- No Git commits/worktree: directory was not a Git repository. No database/middleware installation/startup or service connections.
