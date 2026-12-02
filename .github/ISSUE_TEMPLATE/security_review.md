---
name: Security review
about: Weekly security review pass over the runtime, dependencies, and assumption table
title: "Security review: "
labels: security-review
---

## Weekly checks

- [ ] Canary: the `jdk-latest` job in the Conformance run list is green
- [ ] Oracle Java SE: advisories published in the window
- [ ] Dependencies: Dependabot alerts and OSV clear for the four dependencies
- [ ] OpenJDK/SunJSSE: advisories published in the window
- [ ] Conformance: scheduled runs green
- [ ] Assumption table: no published break of a `SECURITY.md` row

## Verdict

<!-- One line: clear, or the item that needs action. -->

**Charter created:** none
