# Railix

Read the relevant skills before changes; open the linked files directly if your tool does not discover them:

- [Specification](.agents/skills/product-specification/SKILL.md): collaborative requirements, ADRs and roadmap before implementation.
- [Java](.agents/skills/java-engineering/SKILL.md): contracts, compiler, runtime, backend.
- [CSS/UI](.agents/skills/css-canvas-scenes/SKILL.md): factory visuals, HUD, Canvas, performance.
- [Assets](.agents/skills/asset-overrides/SKILL.md): discovery, file editors, installation, Settings.
- [Audio](.agents/skills/procedural-audio/SKILL.md): music composition, sound effects, synthesis, mixing.
- [Verification](.agents/skills/implementation-verification/SKILL.md): tests, reviews, profiling, packaging.

Skills contain project-independent methods; Railix behavior and decisions belong in specs and ADRs.
Run commands from repository root. [README](README.md#documentation-map) maps [specs](docs/specs/)
(behavior), [ADRs](docs/adr/) (decisions), and [roadmap](docs/roadmap.md) (sequence/status).
Consult the relevant owner, not a mandatory reading chain.

## Working Rules

- Preserve unrelated work. Resolve repository facts yourself; ask before material design or scope changes.
- Make the smallest working change through the owning public boundary. Report actual verification and gaps.
- Keep public Java classes non-final, including nested classes, generated code, examples and test fixtures.
- Default Steps are portable providers, not privileged host code. Follow the [provider contract](docs/specs/system-model.md#portable-step-providers) for definitions, integration and packaging.
- Use the AAA checklist as inspiration for each PR. Pick relevant risks, repeat the hardest case after fixes, and report evidence and gaps.
- For nontrivial Creator changes, exercise a saved, branch-heavy project in the UI with examples and reuse; inspect desktop and narrow layouts, and show a screenshot.
- Stop task-owned helper processes when finished; leave unrelated processes alone.
- Review the intended diff before publication. Commit and PR creation each need explicit, single-use permission. Ordinary pushes to non-default, unprotected working branches are authorized after checks.

## Code Review Rules

Compare the current head with the merge base. Report only problems the change introduces or makes reachable.
Start from the promised behavior. Trace a failure case and a nearby working case through the same entrypoint.
Use isolated test data for actions that change state or cross access boundaries.

### Checks by change

Use only the rows that apply. Respect the project's documented contracts and intentional changes.

| What changed | What to check | Why it matters |
| --- | --- | --- |
| Public API or visibility | Try a direct call with inputs the previous caller filtered out. Check who can construct the arguments. | Moving unchanged code can expose an operation without its safeguards. |
| Access or data sharing | Check the same request with and without permission. Follow sensitive fields into logs and exports. | A valid request can still expose someone else's data. |
| Writes or cleanup | Reorder or replace a selected item before saving. Check ownership and active use before deletion. | A position or path can point to the wrong resource. |
| Results or errors | Compare success, skipped work and expected rejection. Can the caller tell them apart without parsing an exception message? | Callers need the outcome to decide whether to retry, correct input or stop. |
| Async work or retries | Interrupt after the first side effect, retry, then let an earlier request finish late. | Work can run twice or overwrite a newer result. |
| Storage or compatibility | Open previous data, save and reopen. Check supported readers and rollback paths. | A successful load can silently discard fields on save. |
| User interface | Check loading, empty and failed states. Change selection while work is pending and verify the action target. | The screen can show one item while an action affects another. |
| Frequent operations | Compare work per request, item or frame under the same load. Check what happens as the input grows. | A small example can hide repeated I/O or a full scan per item. |
| Shared logic | Follow the same input through each affected caller. Locate the rule that owns the decision. | Separate copies can silently disagree after a change. |
| Tests | Identify a wrong result that would fail the test. Check whether the test reaches the changed behavior. | A passing test can bypass the regression it claims to cover. |

### Inline feedback

Comment inline on the smallest changed line responsible for the failure. Give the trigger, consequence and a minimal fix or regression check.
Distinguish a traced path from a test you ran. Group repeated instances and skip findings already covered by an open thread.
Base severity on impact. Omit blame, style preferences and checks that passed.
