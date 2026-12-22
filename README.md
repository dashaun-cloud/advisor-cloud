# Advisor Cloud

![Java](https://img.shields.io/badge/Java-25-blue)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.2.1-6DB33F)
![Spring Modulith](https://img.shields.io/badge/Spring%20Modulith-2.2.0-6DB33F)
![Spring AI](https://img.shields.io/badge/Spring%20AI-2.1.1-6DB33F)
![Cloud Foundry](https://img.shields.io/badge/Cloud%20Foundry-TAS-2c80e8)
![SLSA](https://img.shields.io/badge/SLSA-Build%20Level%203-brightgreen)
![License](https://img.shields.io/badge/License-Apache%202.0-blue)

## What is Advisor Cloud?

Advisor Cloud is a self-hosted Spring Boot service that continuously proposes, verifies, and publishes Spring framework upgrades across a fleet of GitHub and GitLab repositories. It watches the GitHub organizations `dashaun-group`, `dashaun-cloud`, and `dashaun-ai` and the GitLab group `dashaun-live` (including subgroups), runs Spring Application Advisor to open dependency changes, tests each change in an ephemeral Cloud Foundry space, and merges and releases only what passes.

The service is built on Spring Boot 4.2.1, Spring Modulith 2.2.0, Spring AI 2.1.1 and Spring AI Agent 0.8.1. Releases are built to [SLSA Build Level 3](https://slsa.dev/spec/v1.0/levels) with signed provenance and a CycloneDX SBOM submitted to OWASP Dependency-Track.

## How does Advisor Cloud work?

### What jobs run on the hourly loop?

| Job | UTC | Behavior |
| --- | --- | --- |
| Advisor loop | Every hour at :00 | Runs Application Advisor for Maven and Gradle repositories. Proposes one upgrade step at a time, and patches only when no upgrade step remains. Opens tracked PRs and MRs. A Spring AI Agent reviews verification outcomes and approves merges. The service reports any reason it holds a change. |
| Advisor verify | Every hour at :05 | Builds the tracked change against its current target, deploys it with `cf push` to a temporary space, runs integration and smoke tests, and updates the PR or MR with the results and commit status. |
| Traffic cop | Every hour at :15 | Evaluates open pull requests when the gatekeeper is enabled. Checks each `main` against the latest published release. When the commits differ, runs the available unit, integration, smoke, and end-to-end tests with a temporary CF deployment. Publishes a release for the tested SHA after the checks pass. |

### How does it decide what to merge?

The GitHub or GitLab merge call checks the verified head SHA. The service also fetches the target immediately before merging. Use each forge's up-to-date or merged-results branch protection for a server-side target check. Traffic cop starts at `v0.1.0` for repositories without releases and increments the patch number of an existing stable semantic version. A tag collision or a release tag outside `main` history stops publication for that repository.

### How does the pull request gatekeeper work?

With `ADVISOR_GATEKEEPER_ENABLED=true`, Traffic Cop evaluates open GitHub pull requests that target the default branch before it looks at releases. It skips drafts and the changes Advisor Cloud proposes, which Advisor Verify and Advisor Loop handle. GitLab merge requests are not evaluated.

The evaluation is a Spring AI Agent graph:

| Node | Behavior |
| --- | --- |
| `collectContextNode` | Reads the change, checks, scans, linked issue, and the `AGENTS.md` and `CONTRIBUTING.md` of the base commit. It never runs code from the pull request. |
| `hardStopCheckNode` | Escalates forks, high-risk paths, more than 12 files or 500 added plus deleted lines, required checks that did not pass, an open secret alert, and an added dependency with an unmitigated critical or high CVE. No model is called. |
| `triageNode` | `inkling-2-mini:latest` picks a standard review, a consensus review, or an escalation. Build file changes always get a consensus review, and so does everything when triage fails. |
| `primaryJudgeNode` | `GLM-5.3-Flash` returns a structured verdict. |
| `coJudgeNode` | `Qwen4-35B-A3B` judges independently for consensus reviews, medium risk, and approvals below 0.85 confidence. Disagreement escalates. |
| `deterministicGateNode` | Checks both verdicts, then fetches the head SHA and required checks again. |
| `mergeNode` | Comments on the pull request and squash merges it. |
| `requestChangesNode` | Comments with the findings and does not merge. |
| `humanInTheLoopNode` | Opens an issue that mentions the reviewer and leaves the pull request unchanged. The issue explains why the graph stopped and suggests ways to reduce the risk. Later escalations of the same pull request are added to that issue while it is open. |

A pull request is evaluated again when its head, labels, or checks change. When the reviewer, `dashaun` by default, adds the `gatekeeper-size-override` label, the size limit no longer applies. The label has no effect when anyone else adds it.

A judge can only approve what it has evidence for. The repository needs CI checks on pull requests, the dependency graph, secret scanning, and code scanning, and the pull request needs a linked issue (`Fixes #12`). Missing evidence leads to an escalation. A branch that requires `advisor-cloud/verify` also escalates every pull request, because Advisor Verify only reports that status on changes from Advisor Cloud.

The limits, paths, labels, and reviewer are under `advisor-cloud.gatekeeper` in `application.yml`. The token needs to read checks, code scanning alerts, and secret scanning alerts, and to write issues, in addition to the permissions below. `ADVISOR_CLOUD_MERGE=false` keeps the evaluation and stops the merge.

## How do I build and run Advisor Cloud on kintsugi?

The deployment host must be x86_64 because Broadcom publishes no Application Advisor CLI for Linux ARM64. Build with a Java 25 Liberica build JDK and set `ADVISOR_ARCH` to the host architecture (`amd64`, or `arm64` by default). The runtime tools layer includes Maven, Git, curl, and the native Cloud Foundry CLI. The Tanzu Maven plugin resolves Application Advisor from the configured Maven repositories when needed.

```bash
./mvnw clean verify
ADVISOR_ARCH=amd64 ./bin/build-image
```

`bin/build-image` packages the CLI layer and invokes `spring-boot:build-image`. Run the amd64 build on an x86_64 Docker or Podman host: unpacking the tools layer fails under Docker Desktop's x86 emulation on an ARM64 Mac. Transfer an image built elsewhere with `docker save advisor-cloud:local` and `docker load`.

In the deployment directory, copy `compose.yaml`, `.env.example`, `bin/prepare-disk`, and `bin/run-now` to the deployment directory. Run `./bin/prepare-disk`. It checks the `/srv/data` mount and assigns the application directories to the buildpack image's runtime user.

kintsugi runs Advisor Cloud on rootless Docker from `~/advisor-cloud`, without a separate `/srv/data` mount. Set `ADVISOR_DISK_MOUNT` to an absolute path such as `/home/dashaun/advisor-cloud/data` and give the image's runtime user (1002:1001) ownership from inside a container instead of running `bin/prepare-disk`:

```bash
mkdir -p ~/advisor-cloud/data
docker run --rm -u 0 --entrypoint bash -v ~/advisor-cloud/data:/d advisor-cloud:local \
  -c 'install -d -m 0750 -o 1002 -g 1001 /d/home /d/home/.m2 && chown 1002:1001 /d'
```

The rootless Docker service and user lingering must be enabled so the `unless-stopped` policy restarts the service at boot.

The Advisor Maven plugin stops a CLI call after 15 minutes, which a cold Maven cache can exceed. Set `<timeoutSeconds>1440</timeoutSeconds>` in an active profile in the shared `settings.xml`.

`ADVISOR_MEMORY_LIMIT` caps each container, including the temporary ones from `bin/run-now`. `ADVISOR_OOM_SCORE_ADJ=1000` makes the kernel stop Advisor Cloud before other services when memory runs out. Check the host's free memory first, especially if it also serves models: a memory guard can stop a model server long before the kernel runs out.

| Host path | Contents |
| --- | --- |
| `/srv/data/advisor-cloud/checkouts` | Reusable Git workspaces |
| `/srv/data/advisor-cloud/home/.m2` | Shared Maven local repository and Maven settings |
| `/srv/data/advisor-cloud/gradle` | Shared Gradle user home |
| `/srv/data/advisor-cloud/state` | Repository locks, verification results, proposal and release state, and CF cleanup state |

Configure a mode-0600 `.env` based on `.env.example`. Set the forge tokens, the dedicated CF verification org and API, and the local OpenAI-compatible model endpoint, model ID, and API key. The forge credentials need permission to discover repositories and create branches, changes, comments, statuses, tags, and releases. The CF account needs to create and delete spaces in the verification org, deploy temporary apps, and create marketplace services; Org Manager in a dedicated org covers this. Set `ADVISOR_CF_USERNAME` and `ADVISOR_CF_PASSWORD` for that account, and the service logs in again before each temporary space, so no token expires. Set `ADVISOR_CF_SKIP_SSL_VALIDATION=true` only for an API with a self-signed certificate on a private network. Without a username, the service copies the CF CLI config specified by `ADVISOR_CF_CONFIG_FILE` instead; the buildpack runtime user needs read access to it, and its refresh token expires. Compose mounts that file either way, so keep it present (`{}` is enough). Include `/v1` in the model URL, as in `https://agentrouter.dashaun.ai/v1`.

Put the repository and mirror settings that serve `com.vmware.tanzu.spring:tanzu-spring-maven-plugin:1.0.2` and its Advisor dependencies in `/srv/data/advisor-cloud/home/.m2/settings.xml`. All projects share that Maven repository. Configure repository-specific Maven toolchains and test prerequisites before enabling their jobs. The service executes build and test code from the configured namespaces, so configure only repositories whose build code is trusted.

```bash
docker compose config --quiet
docker compose up -d
docker compose logs -f advisor-cloud
```

Set `ADVISOR_CLOUD_ENABLED=false` to pause all jobs, `ADVISOR_CLOUD_MERGE=false` to pause merges, or `ADVISOR_CLOUD_RELEASE=false` to pause releases. The provided deployment template enables all three.

### How do I run a job without waiting for the hour?

Run `bin/run-now` in the deployment directory with one or more of `loop`, `verify`, and `traffic`. Jobs run in the order given.

```bash
./bin/run-now loop
./bin/run-now loop verify loop
```

The second example proposes changes, verifies them, and then merges the ones that passed, because the Advisor loop performs the merges. Each command starts a temporary container from the service image with the same `.env`, streams its log, and exits when the jobs finish. The hourly service can keep running: per-repository locks make either side skip a repository the other is working on, and the log names each skipped repository.

A manual run works while `ADVISOR_CLOUD_ENABLED=false` and still follows `ADVISOR_CLOUD_MERGE` and `ADVISOR_CLOUD_RELEASE`. Failures in individual repositories are logged as warnings and do not change the exit code.

## How are repository tests and deployment run?

Verification uses the root Maven build or Gradle wrapper. Maven runs `package` before deployment, then `verify` after deployment. A Maven profile named `integration`, `smoke`, or `e2e` supplies the corresponding suite when declared in the root POM. Gradle builds with `assemble test` and uses detected tasks with those names or the `Test` suffix. Repositories can provide `ci/unit.sh`, `ci/integration.sh`, `ci/smoke.sh`, and `ci/e2e.sh`. Deployed suites get `BASE_URL` and `ADVISOR_APP_URL`. A repository without a smoke suite must pass the HTTP health probe at `/actuator/health` or the configured health path.

The default deployment uses a single executable Spring Boot JAR from the build. For projects with a different layout, add `.advisor-cloud.properties` as needed.

```properties
artifact=service/target/service.jar
health-path=/actuator/health
java-version=25
```

A non-Java project may provide `manifest=ci/manifest-advisor.yml` and the same test scripts. The manifest must define a single app named `verify`, allow a random temporary route, and use dependencies available inside the ephemeral space. A missing deployable artifact or manifest blocks release.

## Advisor Cloud releases

The traffic cop releases Advisor Cloud like every other repository: after it verifies a new `main` commit, it pushes the next `vMAJOR.MINOR.PATCH` tag. The tag triggers the [release workflow](.github/workflows/release.yml), which calls the central isolated SLSA Build Level 3 reusable workflow (`dashaun-cloud/.github/.github/workflows/slsa-maven-release.yml@v1.4`).

CI builds the matching JAR against the tetsube Nexus mirror over Tailscale, verifies that the embedded CycloneDX SBOM matches, signs SLSA build provenance and SBOM attestations in an isolated signing job, publishes the JAR privately to `maven-releases` on tetsube Nexus, publishes only the SBOM, VEX files, Sigstore provenance bundle, and `SHA256SUMS` to the public GitHub Release, and submits the SBOM to OWASP Dependency-Track as `advisor-cloud`. It also builds the amd64 service image with `bin/build-image`, pushes it to the private GHCR package `ghcr.io/dashaun-cloud/advisor-cloud`, and attests its digest.

### How does a release reach kintsugi?

[`deploy.yml`](.github/workflows/deploy.yml) runs after each successful release and calls the central `compose-deploy-verified.yml`. That workflow verifies the image digest's provenance and platform and runs the Dependency-Track review. It then connects to kintsugi over the tailnet with a key that can only run `~/.local/bin/compose-deploy --only advisor-cloud`. The script pulls that exact digest, sets `ADVISOR_CLOUD_IMAGE` in `~/advisor-cloud/.env`, and recreates the service. It waits for `Started AdvisorCloud` in the new container's log and for the container to keep running for 60 seconds. On failure it restores the previous image. A deploy restarts the service, so a job that is running at that moment stops and runs again at its next scheduled time.

The host config is `~/.config/compose-deploy/advisor-cloud.conf`, and the deploy history is in `~/.config/compose-deploy/history.log`. To redeploy an existing release, run `gh workflow run deploy --repo dashaun-cloud/advisor-cloud -f tag=v0.1.2`. To go back to a hand-built image, remove `ADVISOR_CLOUD_IMAGE` from `.env`.

### How do I verify a release?

Verify a released JAR from Nexus with `scripts/verify-provenance.sh v0.1.0`. The script checks both the SLSA build provenance and the CycloneDX SBOM attestation against the signer workflow `dashaun-cloud/.github/.github/workflows/slsa-maven-release.yml` on GitHub-hosted runners. The default Dependency-Track endpoint is `https://dependencytrack.dashaun.cloud`.

### How do I configure Dependency-Track?

Set the `DTRACK_API_KEY` Actions secret at the repository level or share it with this repository from the organization. The upload key needs `BOM_UPLOAD` and `PROJECT_CREATION_UPLOAD`. Use an Actions variable named `DTRACK_URL` to override the endpoint.

### About the SLSA badge

The `SLSA Build Level 3` badge in this README is a static label. The SLSA project ships no live, verified README badge, and shields.io does not expose one. It is a declaration, not an attestation: the actual proof of SLSA Level 3 for a given artifact is the signed provenance you verify with `scripts/verify-provenance.sh` and the "Verified" marker GitHub's Artifact Attestations attaches to the release assets.

The public Advisor Verify Loop repository supplied the Spring Boot JAR inspection logic. Its Apache 2.0 license is included.
