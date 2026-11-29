# Contributing

Use `./scripts/verify.sh --quick` for formatting and unit tests while working. Use `./scripts/verify.sh --full` before handing off a change and record the checks that ran. The [verification guide](docs/verification.md) describes toolchain requirements, integration tests, and quality gates.

Add executable coverage for new concurrency behavior. Use explicit checkpoints or synchronization fixtures and keep tests bounded. Keep caller-owned resources under caller control. Use Spotless for Java formatting. Document every declared Java type, constructor, and method, including tests and helpers. Record public contracts and limitations in the focused Markdown guides.

When changing dependencies or images, verify the pinned upstream versions, update lock and verification data, and check the resolved dependency and image inventories. For security-sensitive reports, use the [private disclosure process](SECURITY.md).
