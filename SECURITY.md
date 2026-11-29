# Security policy

Report vulnerabilities privately through [GitHub private vulnerability reporting](https://github.com/vladislavsolodki/interleavekit/security/advisories/new). If private reporting is unavailable, contact a repository maintainer through an existing private channel to arrange disclosure. Keep reproduction details out of public issues. Share the affected version, a minimal reproduction with synthetic data, expected and observed behavior, and any relevant remediation.

Give maintainers time to investigate and coordinate a fix before public disclosure. Remove credentials and application data from reports. Use the [verification guide](docs/verification.md) for dependency and image scanning details.

Java dependency findings, incomplete mandatory scans, and confirmed material risks in the project's test environment block release. Upstream test image advisories are reported by image and component. Review them in the context of privileges, credentials, and network and container API access.
