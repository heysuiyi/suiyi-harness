---
name: review
description: Review a Java change against nearby tests and report concrete regressions.
requires-tools: [read, grep, find]
---
Read the changed code and relevant tests. Trace the affected execution path.
For each issue, identify the file, the triggering input and the observable impact.
Distinguish tests that you inspected from tests that you actually ran.
