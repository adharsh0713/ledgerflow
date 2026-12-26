# Supply chain security (Phase 5)

Pinned versions, vulnerability scan, SBOM (matrix "Dependency supply
chain"). No floating versions anywhere: the Spring Boot parent pins
the platform, `testcontainers.version` pins the Testcontainers BOM,
and every override in `pom.xml` is commented with its reason.

## How to scan (reproducible)

```bash
bash scripts/scan-dependencies.sh
```

1. `mvn dependency:tree` (offline, local repo) — the resolved graph.
2. `scripts/generate-sbom.py` regenerates the CycloneDX SBOM at
   `sbom/ledgerflow-1.0.0.cdx.json` (126 components at Phase 5).
3. The script queries the OSV database (`api.osv.dev/v1/querybatch`,
   no auth) for every pinned component and prints the advisory ids.
4. **Each OSV record is then checked against the advisory's own
   affected-versions list before it counts as affecting.** A raw OSV
   record count is not a finding count: OSV returns records for the
   package, and the affected-versions list is what decides whether
   the pinned version is in range. (Both Phase 5 scans were verified
   this way — every record counted listed the pinned version.)

Why OSV and not OWASP Dependency-Check / Trivy / Grype: the development environment
has no Docker and no NVD API key, and Dependency-Check's first run
needs a multi-hundred-MB NVD feed. OSV aggregates NVD + GHSA and
answers one batched HTTP query. If a scanner with a local database
becomes available (CI, Phase 6), cross-check with it; do not replace
this scan with a tool nobody ran.

Cadence: on every dependency change, and at least monthly. In CI
(Phase 6) this runs on every push. A finding is never silently
ignored: triage goes in `docs/SECURITY_SCAN_EXCEPTIONS.md` with
finding ID, affected path, exploitability assessment, compensating
control, owner and expiry. "The scanner is noisy" is not a
justification (matrix "Exception management").

## SBOM

`sbom/ledgerflow-1.0.0.cdx.json` — CycloneDX 1.5, generated from the
resolved tree by `scripts/generate-sbom.py`. 126 components
(69 compile, 14 runtime, 43 test). Licenses are read from each
artifact's POM in the local repo where present (95 of 126); the rest
are recorded without a license rather than guessed.

License check (Phase 5): no strong copyleft (GPL/AGPL) dependency.
The only copyleft-adjacent entries are the standard Jakarta
dual-licenses (`jakarta.annotation-api`, `jakarta.transaction-api`:
"GPL2 w/ CPE", i.e. EPL/GPL-with-Classpath-Exception, the normal
Jakarta licensing) and JNA (`LGPL-2.1-or-later`, dynamically linked,
test scope only). No action needed.

## Scan results — 2026-12-06 (Phase 5)

Method: `mvn dependency:tree` + OSV querybatch over all pinned
components, each record checked against its affected-versions list
(full per-record data fetched from `api.osv.dev/v1/vulns/<id>`).

| Scan | Pinned platform | OSV records affecting pinned versions |
|---|---|---|
| Before (Boot 3.3.5) | Spring Boot 3.3.5, Jackson 2.17.2, Tomcat 10.1.31, pgjdbc 42.7.4, logback 1.5.11, log4j 2.23.1 | **102** |
| After (Boot 3.3.13 + pins) | Spring Boot 3.3.13, Jackson 2.17.3, Tomcat 10.1.42, pgjdbc 42.7.12, logback 1.5.34, log4j 2.25.5 | **71** |

### Fixed in Phase 5 (31 records)

- **Spring Boot parent 3.3.5 → 3.3.13** (latest 3.3.x patch line;
  Spring Framework 6.1.14 → 6.1.21, Security 6.3.4 → 6.3.10,
  Tomcat 10.1.31 → 10.1.42, Jackson 2.17.2 → 2.17.3, logback
  1.5.11 → 1.5.18, Micrometer 1.13.6 → 1.13.15). Fixes, among
  others: spring-context CVE-2025-22233, spring-web reflected-file-
  download CVE-2025-41234, spring-security-core CVE-2024-38827,
  spring-security-crypto CVE-2025-22228, spring-boot CVE-2025-22235,
  Tomcat CVE-2025-24813 (partial-PUT RCE) and the 10.1.40/10.1.42
  Tomcat fixes, json-smart CVE-2024-57699 (Boot now manages 2.5.2).
- **postgresql 42.7.4 → 42.7.12** (pom property override; Boot 3.3.13
  manages only 42.7.7). Fixes all three pgjdbc advisories
  (CVE-2025-49146, CVE-2026-42198, CVE-2026-54291).
- **logback 1.5.11 → 1.5.34** (pom property override). Fixes all six
  logback-core advisories (CVE-2024-12798, CVE-2024-12801,
  CVE-2025-11226, CVE-2026-1225, CVE-2026-9828, CVE-2026-10532).
- **log4j-api 2.23.1 → 2.25.5** (pom property override). Fixes
  CVE-2026-49844.
- **commons-compress 1.24.0 → 1.26.0, assertj-core 3.25.3 → 3.27.7,
  xmlunit-core 2.9.1 → 2.10.0** (explicit test-scope pins; Boot
  3.3.13 still manages the vulnerable versions). Fixes
  CVE-2024-26308, CVE-2024-25710, CVE-2026-24400, CVE-2024-31573.
- **commons-lang3 → 3.18.0** (explicit test-scope pin). The
  commons-compress upgrade pulled in commons-lang3 3.14.0, which
  carries CVE-2025-48924; 3.18.0 is the OSV fixed version. Caught by
  the re-scan, not assumed clean.

Verified after the upgrade: 164/164 unit tests green, `mvn
test-compile` green (integration tests compile), re-scan 71 records.
The dependency-plugin + its transitive jars were fetched with curl
into `~/.m2` (see progress log for the list); the resolver run
(`mvn-fetch-dep.py`) had the same 5 pre-existing failures as before
(JaCoCo version properties + a reporting-api property quirk) — none
of them affect the tree.

### Still open at Phase 5 (71 records) — triaged, since closed by the Boot 4.2.1 upgrade below

All 71 need a **minor-line upgrade** (Spring Boot 3.4/3.5,
Jackson 2.18.x, Tomcat 10.1.58+/11.x), which changes the runtime
for the live deployment and needs live verification the maintainer
owns. They are recorded here and in
`docs/SECURITY_SCAN_EXCEPTIONS.md` with exploitability assessments;
none is suppressed without one. Headline groups (full id lists in
the exceptions doc):

| Group | Records | Fixed in | Exploitability in LedgerFlow |
|---|---|---|---|
| Jackson core + databind 2.17.3 | 16 | 2.18.x / 2.21.x / 3.x | Low: the high-impact ones need polymorphic deserialization (`@JsonTypeInfo`, default typing) or specific types (`InetSocketAddress`, `Duration`, `FileSystemProvider`). Grep-verified: no `enableDefaultTyping`, `activateDefaultTyping`, `JsonTypeInfo` or `PolymorphicTypeValidator` anywhere; Jackson deserializes only known DTO records. The DoS ones (unbounded number parse, ReDoS) need large attacker JSON; API JSON bodies are small DTOs. |
| Tomcat 10.1.42 | 25 | later 10.1.x (to 10.1.58) / 11.x | Low: the remaining records need AJP, DIGEST/FORM auth, WebDAV, CGI, HTTP/2, client certificates, or the rewrite valve. Grep-verified: none configured (no AJP connector, no `formLogin`/x509, no WebDAV/CGI, HTTP/1.1 only). The partial-PUT RCE (CVE-2025-24813) is already fixed by 10.1.42. |
| Spring Framework 6.1.21 | 19 | 6.2.x / 7.0.x only (6.1.x ended at 6.1.21) | Low: SpEL records need user-controlled SpEL evaluation — `@PreAuthorize` uses only literal `hasRole(...)` strings. Static-resource/path-traversal/XSS records need versioned resources, JSP, XSLT or script views — none configured (no `ResourceHandler`, no JSP/XSLT). |
| Spring Security 6.3.10 | 4 | 6.5.x / 7.0.x | Low: user-enumeration (CVE-2026-22746) is mitigated by the generic 401s and the Phase 5 audit fix (no account-existence leak); X.509 impersonation needs X.509 auth (not configured); open-redirect needs a form-login request cache (not configured). |
| Spring Boot 3.3.13 | 3 | 4.0.x | Negligible: predictable temp dir (needs local access; no Artemis), CloudFoundry actuator bypass (no CloudFoundry). |
| Spring Data Commons 3.3.13 | 3 | 4.0.x | Low: DoS via Sort parsing / projection binding needs user-controlled `Sort` parameters — grep-verified, no controller accepts a sort parameter (`Pagination.of(page, size)` is unsorted). |
| Micrometer 1.13.15 | 1 | 1.16.x | Low: DoS via HTTP server instrumentations; actuator exposes only `/actuator/health`. |

Recommended next step (not done in Phase 5): evaluate Spring Boot
3.4.x (Framework 6.2.x, Security 6.4/6.5, Tomcat 10.1.5x,
Jackson 2.18.x) on a branch with the full integration suite + a
live deploy check. Do not jump to Boot 4.x / Framework 7.x without
the same evaluation — that is a major-version migration, not a patch.

## Spring Boot 4.2.1 upgrade — 2026-12-23

The Phase 5 recommendation above was overtaken by support dates:
Spring Boot 3.4.13 is the last open-source 3.4 release, OSS support
for 3.4 ended 31 Dec 2025, and the December 2026 CVE batch has no
free fix for Boot 3.5 or older. Landing on 3.4.13 would have meant
landing on an unsupported line, so the upgrade went straight to
Spring Boot 4.2.1, a supported line, with the full suite in CI as
the evaluation gate.

What the generation migration changed:

- Parent 3.3.13 -> 4.2.1: Spring Framework 7.1.1, Spring Security
  7.2.1, Spring Data 4.2.1, Tomcat 11.0.30, Hibernate 7.4.18,
  Flyway 12.11.0, Micrometer 1.18.1, JUnit Jupiter 6.1.3.
- Modular starters: `spring-boot-starter-web` ->
  `spring-boot-starter-webmvc`, bare `flyway-core` ->
  `spring-boot-starter-flyway` (without the starter, Flyway
  auto-configuration is not on the classpath and migrations
  silently stop running), and `spring-boot-starter-webmvc-test`
  for `AutoConfigureMockMvc`, which moved packages.
- Jackson 3 (3.1.9): `com.fasterxml.jackson` -> `tools.jackson`
  for databind/core (annotations stay in
  `com.fasterxml.jackson.annotation`), checked exceptions became
  unchecked `JacksonException`, Java time support is built into
  databind, and `WRITE_DATES_AS_TIMESTAMPS` moved to
  `DateTimeFeature`. Application behaviour is unchanged.
- Testcontainers 1.21.4 -> 2.0.5 (the version Boot 4.2.1 manages):
  module artifacts renamed with a `testcontainers-` prefix and
  `PostgreSQLContainer` moved to `org.testcontainers.postgresql`
  without a type parameter. The explicit Testcontainers BOM import
  was removed; Boot manages the version.
- Every Phase 5 pin was removed, because Boot 4.2.1 manages a
  newer version than each pin and keeping one would have
  downgraded the platform: postgresql 42.7.12 pin vs 42.7.15
  managed, logback 1.5.34 vs 1.6.8, log4j2 2.25.5 vs 2.26.1,
  commons-lang3 3.18.0 vs 3.21.0, assertj 3.27.7 (equal to
  managed), xmlunit 2.10.0 vs 2.14.0, and commons-compress
  1.26.0 vs 1.28.0 now brought in by Testcontainers 2. There are
  no dependency version overrides left in `pom.xml`.

Re-scan 2026-12-23 (`bash scripts/scan-dependencies.sh`): 146
components resolved, SBOM regenerated at
`sbom/ledgerflow-1.0.0.cdx.json`, **0 OSV records** for the pinned
versions, down from 71 on Boot 3.3.13. EX-1 in
`docs/SECURITY_SCAN_EXCEPTIONS.md` is closed by this upgrade; the
other exceptions are unaffected. A clean scan is a point-in-time
result: keep the monthly and per-change re-scan cadence.

## Email provider dependency — 2026-12-26

Adding `spring-boot-starter-mail` (Boot-managed, 4.2.1) for the SMTP
provider brought in `spring-boot-mail` 4.2.1,
`spring-context-support` 7.1.1, `jakarta.mail-api` 2.1.5 and
Eclipse Angus Mail (`angus-mail` 2.0.5). Re-scan 2026-12-26
(`bash scripts/scan-dependencies.sh`): 151 components resolved,
SBOM regenerated, **0 OSV records** for the pinned versions. The
sender is built by hand with
`mail.smtp.ssl.checkserveridentity=true` whenever TLS is on and
Boot's mail auto-configuration is excluded (GHSA-9wxp-w4px-32vh —
see `docs/SECURITY.md`).
