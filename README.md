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

### What jobs run continuously?

Three jobs go through all repositories of the configured organizations at the same time. Each job starts its next pass in the minute after it finished the last one.

| Job | Starts at second | Behavior |
| --- | --- | --- |
| Advisor loop | :00 | Runs Application Advisor for Maven and Gradle repositories. Proposes one upgrade step at a time, and patches only when no upgrade step remains. Opens tracked PRs and MRs. Closes and rebuilds its own proposal when it conflicts with a target that moved. |
| Advisor verify | :20 | Builds each tracked change against its current target, deploys it with `cf push` to a temporary space, runs integration and smoke tests, and updates the PR or MR with the results and commit status. |
| Advisor promote | :40 | Checks the last deploy, then evaluates tested pull requests and merges at most one per repository. Checks each `main` against the latest published release. When the commits differ, runs the available unit, integration, smoke, and end-to-end tests with a temporary CF deployment. Publishes a release for the tested SHA after the checks pass. |

A new commit, pull request, or test result is picked up in the next pass. Work that would give the same answer is not repeated right away: a failed test of `main`, a failed test of a pull request, an Advisor run, and a review with an unreachable model start again after an hour, or as soon as the commits change. `ADVISOR_RETRY_AFTER` changes that time. Advisor Promote merges and releases nothing in a repository while its newest release is still being deployed, so a failed deploy can be restored before other changes follow.

A merge moves `main`. Advisor Promote verifies and tags the release candidate, and the tag starts the release and deploy workflows. The standard production path uses automated checks. GitHub pull requests can still be escalated through issues, and GitLab merge requests are merged by a maintainer.

### How does it decide what to merge?

Every pull request needs a passed build, Cloud Foundry deploy, smoke test, and integration stage. How closely it is reviewed after that depends on who made it.

| | Advisor upgrade | Any other pull request |
| --- | --- | --- |
| Tests, required checks, scans, size limit | Required | Required |
| Linked issue | Not needed | Required |
| Model review | One judge that looks for anything unexpected. A second one below 0.85 confidence | Triage and a full review, with a second judge for riskier changes |
| Build files | Expected | Two judges |
| Java version in `manifest*.yml` | Expected | Escalated, like every high-risk path |

A pull request is an Advisor upgrade only when its head is the exact commit Advisor Cloud recorded when it pushed the branch, and only when it changes nothing but build files and the Java version. The title, author, and branch name do not count. One more commit on the branch removes the trust. An Advisor change to source code or configuration gets the full review without needing a linked issue.

GitLab merge requests are proposed and tested, and a person merges them.

### What happens when a test result goes stale?

A result counts for one head commit and one target commit. When either moves, Advisor Verify sets `advisor-cloud/verify` back to pending and tests the change again. Advisor Promote merges one pull request per repository in a run, because the merge moves the target for the others. It compares both commits again right before it merges, and waits for the next run when something moved. A failed test runs up to three times for the same commits, an hour apart.

### What happens when a deploy fails?

The deploy workflow rolls the running app back. Advisor Promote then brings `main` back in line:

1. It reruns the failed deploy once.
2. When that fails too, it opens an issue and puts merges for the repository on hold. Only a pull request that closes the issue can merge.
3. It proposes a change with the exact files of the previous release. The change is tested, merged, and released without a model review, and a healthy deploy ends the hold.
4. Advisor Loop proposes no upgrades for the repository until the issue is closed, so the same upgrade does not return.

It opens the issue without restoring anything when `main` already has newer commits, the release changed a database migration, or a check stopped the release before it reached the platform. If the next deploy fails as well, it mentions the reviewer in the issue and does not restore again.

### How does the pull request gatekeeper work?

Advisor Promote evaluates open GitHub pull requests that target the default branch, except drafts. The evaluation is a Spring AI Agent graph:

| Node | Behavior |
| --- | --- |
| `collectContextNode` | Reads the change, checks, scans, linked issue, and the `AGENTS.md` and `CONTRIBUTING.md` of the base commit. It never runs code from the pull request. |
| `hardStopCheckNode` | Escalates forks, high-risk paths (excluding `docs-paths` such as `docs/**`), more than 30 files or 1500 added plus deleted lines, failed checks, an added credential, and an added dependency with an unmitigated critical or high CVE. No model is called. |
| `triageNode` | `inkling-2-mini-basalt` picks a standard review, a consensus review, or an escalation. Build file changes always get a consensus review, and so does everything when triage fails. Skipped for Advisor upgrades. |
| `primaryJudgeNode` | `DeepSeek-V4.1-Flash-1214` returns a structured verdict. |
| `coJudgeNode` | `Qwen4-35B-A3B` judges independently for consensus reviews, medium risk, and approvals below 0.85 confidence. Disagreement escalates. |
| `deterministicGateNode` | Checks the verdicts, then fetches the head, target, and required checks again. |
| `mergeNode` | Comments on the pull request and squash merges it. |
| `requestChangesNode` | Comments with the findings and does not merge. |
| `humanInTheLoopNode` | Opens an issue that mentions the reviewer and leaves the pull request unchanged. The issue explains why the graph stopped and suggests ways to reduce the risk. Later escalations of the same pull request are added to that issue while it is open. It is closed after the merge. |

A pull request is evaluated again when its head, labels, checks, or gatekeeper policy change, or when the reviewer replies on its escalation issue. Both judges get the replies as the owner's decision on the points they address. Replies from anyone else are ignored, quoted lines are left out, and no reply lifts a rule of `hardStopCheckNode`. When a model cannot be reached, the pull request waits for the next run. When the reviewer, `dashaun` by default, adds the `gatekeeper-size-override` label, the size limit no longer applies. The label has no effect when anyone else adds it.

Changes to this repository and to `dashaun-cloud/.github` have no reviewer gate. Advisor Promote mentions the reviewer once on the pull request for information, and high-risk paths there get two judges instead of an escalation.

A judge can only approve what it has evidence for. For anything other than an Advisor upgrade, the repository needs the dependency graph and code scanning; when a pull request has no linked issue (`Fixes #12`), judges evaluate it against the pull request title and description. Missing evidence leads to an escalation.

The evidence covers what the pull request changes. Advisor Promote runs [gitleaks](https://github.com/gitleaks/gitleaks) on the added lines, also in private repositories, and counts only the code scanning alerts that the target branch does not have. It waits until every check has finished, so a code scan that still runs is not missed. GitHub offers the dependency comparison and code scanning for free only in public repositories.

Spring Enterprise patch releases have four-part versions such as `7.1.1.1`, which models take for mistakes. `ADVISOR_NEXUS_URL`, for example `http://nexus:8081`, lets the gatekeeper look up added four-part versions and tell the judges which remote repository they come from. The lookup reads the Nexus REST API without credentials. Without the setting or an answer, the review goes on.

`ADVISOR_VERIFY_PULL_REQUESTS=true` makes Advisor Verify test pull requests from other authors, never from forks. Restrict it with `ADVISOR_VERIFY_PULL_REQUEST_AUTHORS` and `ADVISOR_VERIFY_PULL_REQUEST_REPOS` (comma-separated, empty allows all). Advisor Verify reads `.advisor-cloud.properties` from the target branch and skips unisolated execution when a pull request modifies build scripts (`mvnw`, `gradlew`, `.mvn/**`, `gradle/wrapper/**`, `ci/**`, or `.advisor-cloud.properties`). Without a test result those pull requests wait. It is off by default because verification runs build code in the container that holds the service's credentials.

The limits, paths, labels, and reviewer are under `advisor-cloud.gatekeeper` in `application.yml`. The token needs to read checks and code scanning alerts, to write issues, and to read and rerun Actions workflows, in addition to the permissions below. `ADVISOR_CLOUD_MERGE=false` keeps the evaluation and stops merges and deploy recovery. `ADVISOR_GATEKEEPER_ENABLED=false` turns off both.

Advisor promote starts at `v0.1.0` for repositories without releases and increments the patch number of an existing stable semantic version. A tag collision or a release tag outside `main` history stops publication for that repository.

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

Configure a mode-0600 `.env` based on `.env.example`. Set the forge tokens, the dedicated CF verification org and API, and the local OpenAI-compatible model endpoint and API key. The forge credentials need permission to discover repositories and create branches, changes, comments, statuses, tags, and releases. The CF account needs to create and delete spaces in the verification org, deploy temporary apps, and create marketplace services; Org Manager in a dedicated org covers this. Set `ADVISOR_CF_USERNAME` and `ADVISOR_CF_PASSWORD` for that account, and the service logs in again before each temporary space, so no token expires. Set `ADVISOR_CF_SKIP_SSL_VALIDATION=true` only for an API with a self-signed certificate on a private network. Without a username, the service copies the CF CLI config specified by `ADVISOR_CF_CONFIG_FILE` instead; the buildpack runtime user needs read access to it, and its refresh token expires. Compose mounts that file either way, so keep it present (`{}` is enough). Include `/v1` in the model URL, as in `https://agentgateway.dashaun.cloud/v1`.

Put the repository and mirror settings that serve `com.vmware.tanzu.spring:tanzu-spring-maven-plugin:1.0.2` and its Advisor dependencies in `/srv/data/advisor-cloud/home/.m2/settings.xml`. All projects share that Maven repository. Configure repository-specific Maven toolchains and test prerequisites before enabling their jobs. The service executes build and test code from the configured namespaces, so configure only repositories whose build code is trusted.

```bash
docker compose config --quiet
docker compose up -d
docker compose logs -f advisor-cloud
```

When the service is asked to stop, for example because a deploy replaces it, each job finishes the repository it is working on and starts nothing else. After the restart the jobs begin a new pass. Testing a repository can take many minutes, and `stop_grace_period` in `compose.yaml` ends it after two hours. Docker reads that value from the container it stops, so a change applies from the deploy after the next one. Use `docker compose stop -t 30 advisor-cloud` to stop sooner. The next run cleans up a temporary space that was left behind.

The running service exposes Spring Boot Actuator HTTP endpoints on port `8080` (configurable with `ADVISOR_HTTP_BIND` and `ADVISOR_HTTP_PORT`): `/actuator/health`, `/actuator/info`, `/actuator/sbom`, and `/actuator/metrics`. One-off `run-now` containers disable the web server so they do not bind a port.

Set `ADVISOR_CLOUD_ENABLED=false` to pause all jobs, `ADVISOR_CLOUD_MERGE=false` to pause merges, or `ADVISOR_CLOUD_RELEASE=false` to pause releases. The provided deployment template enables all three.

### How do I run a job by hand?

Run `bin/run-now` in the deployment directory with one or more of `loop`, `verify`, and `promote`. Jobs run in the order given.

```bash
./bin/run-now loop
./bin/run-now loop verify promote
```

The second example proposes changes, tests them, and then merges and releases what passed. Each command starts a temporary container from the service image with the same `.env`, streams its log, and exits when the jobs finish. The service can keep running: per-repository locks keep both sides off the same repository. Advisor loop and Advisor verify skip a busy repository. Advisor promote handles the others first and then waits up to a minute for the busy ones. The log names each repository it waits for or skips.

A manual run repeats failed work without waiting for the hour. It works while `ADVISOR_CLOUD_ENABLED=false` and still follows `ADVISOR_CLOUD_MERGE` and `ADVISOR_CLOUD_RELEASE`. Failures in individual repositories are logged as warnings and do not change the exit code.

## How are repository tests and deployment run?

The GitHub Actions test check and temporary service bindings described below are available on the default branch. Release and deployment status are tracked separately in [Actions](https://github.com/dashaun-cloud/advisor-cloud/actions). Verification uses the root Maven build or Gradle wrapper. Maven runs `package` before deployment, then `verify` after deployment. A Maven profile named `integration`, `smoke`, or `e2e` supplies the corresponding suite when declared in the root POM. Gradle builds with `assemble test` and uses detected tasks with those names or the `Test` suffix. Repositories can provide `ci/unit.sh`, `ci/integration.sh`, `ci/smoke.sh`, and `ci/e2e.sh`. Deployed suites get `BASE_URL` and `ADVISOR_APP_URL`. A repository without a smoke suite must pass the HTTP health probe at `/actuator/health` or the configured health path.

The default deployment uses a single executable Spring Boot JAR from the build. For projects with a different layout, add `.advisor-cloud.properties` as needed.

```properties
artifact=service/target/service.jar
health-path=/actuator/health
java-version=25
web=true
```

Set `web=false` for an app without an HTTP server. It gets no route, and the smoke test checks that the process keeps running. Set `deploy=false` for a repository with no deployable app (such as a library or workflow repository); verification skips Cloud Foundry deployment and requires at least one check, build, or test script to pass, and Advisor Promote skips release verification when there is no build. Maven's `verify` counts as the integration stage even when the repository has no integration tests.

Tests that need Docker, such as Testcontainers suites, cannot run in the service container. Let a GitHub Actions job run them and name its check:

```properties
tests-check=test
services=postgresql:dev:my-app-db
```

- `tests-check` is the check name of a GitHub Actions job that runs the complete test suite, for example `./mvnw verify`, on pull requests and on pushes to `main`. Advisor Cloud requires it to pass for the exact commit and then only builds the JAR. It waits up to 10 minutes for a running check and asks again in the next run when there is no result. On a pull request, GitHub tests a merge with the target branch as it was at the last push, and `main` is checked again before each release.
- `services` lists up to three `offering:plan:name` entries, separated by commas. Advisor Cloud creates them in the temporary space, binds them to the test copy, and deletes them with it.

Every test copy runs with Eureka registration and registry fetch turned off, so it never joins a production registry. When `cf start` fails, the reason is in the report and the full app log is in `cf-failure.log` in the repository's state directory.

A non-Java project may provide `manifest=ci/manifest-advisor.yml` and the same test scripts. The manifest must define a single app named `verify`, allow a random temporary route, and use dependencies available inside the ephemeral space. A missing deployable artifact or manifest blocks release.

## Advisor Cloud releases

Advisor Promote releases Advisor Cloud like every other repository: after it verifies a new `main` commit, it pushes the next `vMAJOR.MINOR.PATCH` tag. The tag triggers the [release workflow](.github/workflows/release.yml), which calls the central isolated SLSA Build Level 3 reusable workflow (`dashaun-cloud/.github/.github/workflows/slsa-maven-release.yml@v1.6`).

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


## External verification handoff

Advisor Cloud exposes an opt-in verification handoff contract (`advisor-cloud.handoff.enabled=false`, `advisor-cloud.handoff.projects=[]` by default) so external Software Factory workers can submit SHA-bound verification results for explicitly registered repositories without enabling new personal repositories by default or changing existing Advisor Promote release ownership:

- `GET /api/v1/handoff/projects` lists explicitly registered repositories, their required checks, and their configured `releaseOwner` (`ADVISOR_PROMOTE` or `EXTERNAL`).
- `POST /api/v1/handoff/verifications` accepts `v1` results authenticated with `Authorization: Bearer` or `X-Advisor-Handoff-Token`, rejects unregistered or disabled repositories (`403`), rejects closed, forked, or stale `baseSha`/`headSha` revisions (`409`), rejects release-ownership mismatches (`409`), and persists atomic receipts under `<data>/state/handoff/<owner>/<repo>/pr-<number>.json`.
- `GET /api/v1/handoff/verifications/{owner}/{repo}/{prNumber}` returns the stored receipt for an explicitly registered repository.
