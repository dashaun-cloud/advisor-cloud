# Advisor Cloud

DaShaun's homelab service for continuous Spring remediation and release verification. The intended operators are DaShaun and maintainers of the configured GitHub organizations and GitLab groups.

Use Java 25 (Liberica via SDKMAN), Spring Boot 4.2.1, Spring AI Agent 0.8.1, Spring Modulith, Maven and Spring Boot Cloud Native Buildpacks. Run one Compose deployment on kintsugi (x86_64, rootless Docker, `~/advisor-cloud`) with persistent checkouts and a shared Maven cache. The Application Advisor CLI has no Linux ARM64 build, so the service cannot run on tetsube. Do not run it on amd-halo, where it trips vLLM's memory guard. Keep the container memory limit and OOM score in place. Release with a CycloneDX SBOM and submit it to OWASP Dependency-Track following dashaun-cloud-core.

The initial namespaces are GitHub dashaun-group, dashaun-cloud and dashaun-ai, and GitLab dashaun-live. DaShaun authorized continuous automatic merges and releases for those namespaces after successful verification. Use a temporary CF space in the configured verification org. Keep builds and tests pinned to the verified Git revision and apply provider branch protections. Never commit credentials.

The definition of done is a verified Compose service with continuous Advisor proposal, verification and release jobs, status on change requests, and repeatable service releases. No deadline was specified. Live deployment needs deployment credentials supplied through local configuration.
