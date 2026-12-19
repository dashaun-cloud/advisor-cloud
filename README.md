# Advisor Cloud

Advisor Cloud is a Spring Boot 4.2.1 service with Spring Modulith, Spring AI 2.1.1 and Spring AI Agent 0.8.1. It manages GitHub organizations `dashaun-group`, `dashaun-cloud`, and `dashaun-ai` and GitLab group `dashaun-live`, including its subgroups.

| Job | UTC | Behavior |
| --- | --- | --- |
| Advisor loop | Every hour at :00 | Runs Application Advisor for Maven and Gradle repositories. Opens tracked PRs and MRs. A Spring AI Agent reviews verification outcomes and approves merges. The service reports any reason it holds a change. |
| Advisor verify | Every hour at :05 | Builds the tracked change against its current target, deploys it with `cf push` to a temporary space, runs integration and smoke tests, and updates the PR or MR with the results and commit status. |
| Traffic cop | Every hour at :15 | Checks each `main` against the latest published release. When the commits differ, runs the available unit, integration, smoke, and end-to-end tests with a temporary CF deployment. Publishes a release for the tested SHA after the checks pass. |

The GitHub or GitLab merge call checks the verified head SHA. The service also fetches the target immediately before merging. Use each forge's up-to-date or merged-results branch protection for a server-side target check. Traffic cop starts at `v0.1.0` for repositories without releases and increments the patch number of an existing stable semantic version. A tag collision or a release tag outside `main` history stops publication for that repository.

## Build and run on tetsube

Build on an ARM64 Docker daemon with a Java 25 Liberica build JDK. The runtime tools layer includes Maven, Git, curl, and the native ARM64 Cloud Foundry CLI. The Tanzu Maven plugin resolves Application Advisor from the configured Maven repositories when needed.

```bash
./mvnw clean verify
./bin/build-image
```

`bin/build-image` packages the CLI layer and invokes `spring-boot:build-image`. You can also build with `./mvnw spring-boot:build-image -Dspring-boot.build-image.imagePlatform=linux/arm64` after running `./bin/package-tools`. To build from another ARM64 Docker host, use `docker save advisor-cloud:local` and load the image on tetsube.

On tetsube, copy `compose.yaml`, `.env.example`, and `bin/prepare-disk` to the deployment directory. Run `./bin/prepare-disk`. It checks the `/srv/data` mount and assigns the application directories to the buildpack image's runtime user.

| Host path | Contents |
| --- | --- |
| `/srv/data/advisor-cloud/checkouts` | Reusable Git workspaces |
| `/srv/data/advisor-cloud/home/.m2` | Shared Maven local repository and Maven settings |
| `/srv/data/advisor-cloud/gradle` | Shared Gradle user home |
| `/srv/data/advisor-cloud/state` | Repository locks, verification results, proposal and release state, and CF cleanup state |

Configure a mode-0600 `.env` based on `.env.example`. Set the forge tokens, the dedicated CF verification org and API, and the local OpenAI-compatible model endpoint, model ID, and API key. The forge credentials need permission to discover repositories and create branches, changes, comments, statuses, tags, and releases. The CF account needs to create and delete spaces in the verification org and deploy temporary apps. Give the buildpack runtime user read access to the CF CLI config specified by `ADVISOR_CF_CONFIG_FILE`. Seed it from a dedicated CF CLI login targeting the same API. Set the model URL to the endpoint base before `/v1`.

Put the repository and mirror settings that serve `com.vmware.tanzu.spring:tanzu-spring-maven-plugin:1.0.2` and its Advisor dependencies in `/srv/data/advisor-cloud/home/.m2/settings.xml`. All projects share that Maven repository. Configure repository-specific Maven toolchains and test prerequisites before enabling their jobs. The service executes build and test code from the configured namespaces, so configure only repositories whose build code is trusted.

```bash
docker compose config --quiet
docker compose up -d
docker compose logs -f advisor-cloud
```

Set `ADVISOR_CLOUD_ENABLED=false` to pause all jobs, `ADVISOR_CLOUD_MERGE=false` to pause merges, or `ADVISOR_CLOUD_RELEASE=false` to pause releases. The provided deployment template enables all three.

## Repository tests and deployment

Verification uses the root Maven build or Gradle wrapper. Maven runs `package` before deployment, then `verify` after deployment. A Maven profile named `integration`, `smoke`, or `e2e` supplies the corresponding suite when declared in the root POM. Gradle builds with `assemble test` and uses detected tasks with those names or the `Test` suffix. Repositories can provide `ci/unit.sh`, `ci/integration.sh`, `ci/smoke.sh`, and `ci/e2e.sh`. Deployed suites get `BASE_URL` and `ADVISOR_APP_URL`. A repository without a smoke suite must pass the HTTP health probe at `/actuator/health` or the configured health path.

The default deployment uses a single executable Spring Boot JAR from the build. For projects with a different layout, add `.advisor-cloud.properties` as needed.

```properties
artifact=service/target/service.jar
health-path=/actuator/health
java-version=25
```

A non-Java project may provide `manifest=ci/manifest-advisor.yml` and the same test scripts. The manifest must define a single app named `verify`, allow a random temporary route, and use dependencies available inside the ephemeral space. A missing deployable artifact or manifest blocks release.

## Advisor Cloud releases

Push a `vMAJOR.MINOR.PATCH` tag to trigger the [release workflow](.github/workflows/release.yml), which calls the central isolated SLSA Build Level 3 reusable workflow (`dashaun-cloud/.github/.github/workflows/slsa-maven-release.yml@v1`). CI builds the matching JAR against the tetsube Nexus mirror over Tailscale, verifies that the embedded CycloneDX SBOM matches, signs SLSA build provenance and SBOM attestations in an isolated signing job, publishes the JAR privately to `maven-releases` on tetsube Nexus, publishes only the SBOM, VEX files, Sigstore provenance bundle, and `SHA256SUMS` to the public GitHub Release, and submits the SBOM to OWASP Dependency-Track as `advisor-cloud`. Verify a released JAR from Nexus with `scripts/verify-provenance.sh v0.1.0`. The default Dependency-Track endpoint is `https://dependencytrack.dashaun.cloud`. Set the `DTRACK_API_KEY` Actions secret at the repository level or share it with this repository from the organization. The upload key needs `BOM_UPLOAD` and `PROJECT_CREATION_UPLOAD`. Use an Actions variable named `DTRACK_URL` to override the endpoint.

The public Advisor Verify Loop repository supplied the Spring Boot JAR inspection logic. Its Apache 2.0 license is included.
