# Continuous Integration Options

This project has no CI today. Checks run locally through `scripts/verify.sh` and the
`.githooks/pre-commit` hook, which only works in clones where someone enabled it. This document
compares the CI systems that fit the project and recommends one. It covers Jenkins in more depth,
including typical setups for small and medium projects, because Jenkins is the option that takes
the most setup.

## What CI needs to do here

The repo has four separate builds, and each one can run in parallel:

| Build | Command | Notes |
|---|---|---|
| App | `mvn verify` | Spotless check, compile with Error Prone, all tests including `ArchitectureTest`. Tests run on H2, so no Postgres, Redis, Cassandra or Kafka is needed. |
| Client | `mvn -f client/pom.xml verify` | Standalone Maven build, separate from the app's POM. |
| Frontend | `npm ci`, `npm run lint` (oxlint), `npm run build` (tsc + Vite) | In `frontend/`. |
| Docker image | `docker build .` | Optional. Catches Dockerfile breakage, such as the missing `COPY .mvn` that once broke every image build. |

These facts make CI simple for this project:

- **Java 21 is required.** Lombok 1.18.32 doesn't work on Java 24, so CI must pin JDK 21.
- **Maven reads `.mvn/jvm.config` automatically.** The `jdk.compiler` exports Error Prone needs
  come along without extra CI flags.
- **The first build needs network access.** `protobuf-maven-plugin` downloads native `protoc` and
  `protoc-gen-grpc-java` binaries from Maven Central. Hosted CI runners have this; an air-gapped
  Jenkins would need a Maven mirror that proxies them.
- **The k6 load tests and `verify.sh --live` don't belong in CI.** They need the full docker
  compose stack. Run them by hand, or in a separate nightly job if that's ever wanted.

## The options

| Tool | Hosting | Setup effort | Cost | Fit for this project |
|---|---|---|---|---|
| **GitHub Actions** | Hosted by GitHub (self-hosted runners optional) | Lowest: one YAML file in `.github/workflows/` | Free for public repos; private repos get 2,000 minutes a month on the free plan | **Best.** The repo is already on GitHub, so there's no account, server or webhook to set up. |
| GitLab CI/CD | Hosted by GitLab, or self-managed | Low: one `.gitlab-ci.yml` | Free tier with limited minutes | Just as easy, but only if the code moves to GitLab (or is mirrored there). |
| CircleCI | Hosted (self-hosted runners optional) | Low: `.circleci/config.yml` plus connecting the repo | Free tier with limited credits | Works well, but adds a separate service and account. |
| Jenkins | Self-hosted | Highest: you run and maintain the server and agents | Free software; you pay for the machines and the upkeep | Very flexible, but heavy for a single repo. Makes sense if an organization already runs Jenkins. See below. |
| Others (Azure Pipelines, Bitbucket Pipelines, TeamCity, Buildkite) | Varies | Low to medium | Varies | No advantage here over GitHub Actions. Usually chosen because a team already uses that platform. |

### Recommendation

Use **GitHub Actions**. The repo is on GitHub, so adding one YAML file and pushing it is the whole
setup. The official `actions/setup-java` action installs JDK 21 and caches the Maven repository in
one step, and `actions/setup-node` does the same for npm. Dependabot, the top item in the "possible
next steps" of [java-linters.md](java-linters.md), is also configured on GitHub, so it fits in
alongside.

## GitHub Actions

### How it works

- A **workflow** is a YAML file in `.github/workflows/`. It names the events that trigger it, such
  as a push or a pull request.
- A workflow has one or more **jobs**. Jobs run in parallel by default, each on a fresh virtual
  machine called a **runner** (`ubuntu-latest` here).
- Each job is a list of **steps**: either shell commands (`run:`) or reusable **actions** from the
  marketplace (`uses:`).
- Results show on each commit and pull request. Branch protection can require them to pass before
  merging.

### Example workflow for this project

About 60 lines covers all four builds:

```yaml
# .github/workflows/ci.yml
name: CI

on:
  push:
    branches: [main]
  pull_request:

jobs:
  app:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: '21'
          cache: maven
      - run: mvn -B verify
      - uses: actions/upload-artifact@v4
        if: failure()
        with:
          name: app-test-reports
          path: target/surefire-reports/

  client:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: '21'
          cache: maven
      - run: mvn -B -f client/pom.xml verify

  frontend:
    runs-on: ubuntu-latest
    defaults:
      run:
        working-directory: frontend
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-node@v4
        with:
          node-version: '22'
          cache: npm
          cache-dependency-path: frontend/package-lock.json
      - run: npm ci
      - run: npm run lint
      - run: npm run build

  docker:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - run: docker build -t event-manager:ci .
```

`-B` is Maven's batch mode, which keeps the log free of download progress bars.

### Optional additions

- **README badge:** `![CI](https://github.com/<owner>/<repo>/actions/workflows/ci.yml/badge.svg)`.
- **Branch protection:** require the four jobs to pass before merging into `main`. The project
  currently pushes straight to `main`, so CI would report failures after the fact rather than
  block them, unless the workflow changes to pull requests.
- **Dependabot:** a `.github/dependabot.yml` with `maven`, `npm`, `docker` and `github-actions`
  ecosystems opens upgrade pull requests that the workflow then tests.
- **A `--full` equivalent:** `mvn verify` already runs every test, so CI is the same as
  `verify.sh --full` minus the docker compose config check.

## Jenkins

Jenkins is an open-source automation server. It's the most flexible option and has about 1,800
plugins, but you install, secure, upgrade and back it up yourself. It's a sensible choice when:

- an organization already runs Jenkins and has people who look after it;
- builds must run on-premises or in an air-gapped network;
- pipelines need hardware or network access that hosted runners can't provide;
- there are many repos and teams, and shared pipeline code (shared libraries) pays off.

For one repo on GitHub, none of these apply, which is why it isn't the recommendation.

### Core concepts

- **Controller** (formerly "master"): the web UI, job configuration, scheduling and build history.
  Everything it knows lives in `JENKINS_HOME`.
- **Agents** (formerly "slaves"): machines or containers that run the builds. Each has one or more
  **executors**, each running one build at a time. Running builds on the controller itself is
  discouraged, because build code would then run with access to the controller's secrets.
- **Pipeline:** a build defined as code in a `Jenkinsfile`, checked into the repo. *Declarative*
  syntax (`pipeline { ... }`) is the usual choice; *scripted* syntax is plain Groovy and is mostly
  used inside shared libraries.
- **Multibranch Pipeline:** a job that scans a repo and creates a pipeline for every branch and
  pull request that has a `Jenkinsfile`. An **Organization Folder** does the same across every repo
  in a GitHub organization.
- **Plugins:** almost every feature is one, including Git, GitHub integration, Docker support and
  test reports. Plugins are the main maintenance burden, because they must be kept up to date and
  compatible with each other.
- **Credentials:** secrets stored in Jenkins (GitHub tokens, registry passwords, SSH keys) and
  injected into builds with `withCredentials` or `credentials()`.

### Example Jenkinsfile for this project

This declarative pipeline runs each build in a Docker container on the agent, so the agent only
needs Docker; Java and Node aren't installed on it directly.

```groovy
// Jenkinsfile
pipeline {
    agent none
    options {
        timeout(time: 30, unit: 'MINUTES')
        buildDiscarder(logRotator(numToKeepStr: '30'))
    }
    stages {
        stage('Build and test') {
            parallel {
                stage('App') {
                    agent {
                        docker {
                            image 'maven:3.9-eclipse-temurin-21'
                        }
                    }
                    steps {
                        sh 'mvn -B -Dmaven.repo.local=$WORKSPACE/.m2 verify'
                    }
                    post {
                        always { junit 'target/surefire-reports/*.xml' }
                    }
                }
                stage('Client') {
                    agent {
                        docker {
                            image 'maven:3.9-eclipse-temurin-21'
                        }
                    }
                    steps {
                        sh 'mvn -B -Dmaven.repo.local=$WORKSPACE/.m2 -f client/pom.xml verify'
                    }
                    post {
                        always { junit 'client/target/surefire-reports/*.xml' }
                    }
                }
                stage('Frontend') {
                    agent { docker { image 'node:22' } }
                    steps {
                        dir('frontend') {
                            sh 'npm ci'
                            sh 'npm run lint'
                            sh 'npm run build'
                        }
                    }
                }
                stage('Docker image') {
                    agent { label 'docker' }
                    steps {
                        sh 'docker build -t event-manager:ci-${BUILD_NUMBER} .'
                    }
                }
            }
        }
    }
}
```

`-Dmaven.repo.local=$WORKSPACE/.m2` keeps downloaded dependencies in the job's workspace, so
later builds on the same agent reuse them. Jenkins runs the container as the agent's user rather
than root, which is why the image's default `/root/.m2` isn't used. A repository manager (see the
medium setup below) makes this cache matter less.

The `junit` step needs the JUnit plugin. It publishes test results with trends and per-test
history, which Jenkins does better than the basic GitHub Actions view.

### Typical setup: small project

One team, a handful of repos, a few builds a day. This would be the setup if this project used
Jenkins.

| Area | Typical choice |
|---|---|
| Machines | One VM or server, about 2–4 vCPU and 4–8 GB RAM, running both the controller and one agent. |
| Install | The official `jenkins/jenkins:lts-jdk21` Docker image, with `JENKINS_HOME` on a named volume or host directory. Docker on the host (or a Docker-in-Docker sidecar) for container-based stages. |
| Agents | One agent on the same host, connected over SSH or as an inbound agent, labelled `docker`. Set the controller's own executors to 0. |
| Jobs | One Multibranch Pipeline per repo, reading the `Jenkinsfile` from the repo. |
| Triggers | A GitHub webhook to `https://<jenkins>/github-webhook/`. This means Jenkins must be reachable from the internet, or you fall back to polling the repo every few minutes. |
| Plugins | The "suggested plugins" from the setup wizard, plus GitHub Branch Source, Docker Pipeline and JUnit. Keep the list short; every plugin is something to upgrade. |
| Security | Jenkins' own user database, "Logged-in users can do anything" or Matrix authorization, HTTPS through a reverse proxy (Traefik or NGINX), and a GitHub token stored as a credential. |
| Backups | A nightly copy of `JENKINS_HOME`, excluding `workspace/` and old build directories, or the ThinBackup plugin. |
| Upkeep | About an hour a month: upgrade the LTS release and plugins, and check disk usage. |

A minimal `docker-compose.yml` for this setup:

```yaml
services:
  jenkins:
    image: jenkins/jenkins:lts-jdk21
    ports:
      - "8081:8080"     # 8080 is taken by the app
      - "50000:50000"   # inbound agents
    volumes:
      - jenkins_home:/var/jenkins_home
volumes:
  jenkins_home:
```

The setup wizard prints an initial admin password to the container log
(`docker logs <container>`). Agents and Docker access are added after that.

### Typical setup: medium project

Several teams, tens of repos, many builds an hour, and a need for repeatable configuration.

| Area | Typical choice |
|---|---|
| Machines | A dedicated controller, about 4–8 vCPU and 8–16 GB RAM, with **no executors**. Separate agents, each about 2–4 vCPU and 8 GB RAM, sized to the heaviest build. |
| Agents | **Ephemeral agents**: the Kubernetes plugin starts a pod per build and deletes it afterwards, or the Docker or EC2 cloud plugins start containers or VMs on demand. Every build gets a clean environment and capacity scales with demand. Static agents are kept only for special hardware. |
| Configuration as code | The **Configuration as Code (JCasC)** plugin defines the whole controller (security, credentials references, clouds, tools) in a YAML file kept in git. The **Job DSL** plugin or GitHub Organization Folders create jobs automatically, so nobody configures jobs by hand in the UI. |
| Shared libraries | Common pipeline steps (build a Maven service, publish an image, deploy) live in a **shared library** repo. Each project's `Jenkinsfile` shrinks to a few lines, such as `mavenServicePipeline(java: 21)`. |
| Triggers | A GitHub App (preferred over personal tokens) through GitHub Branch Source, with webhooks for every repo in the organization. Build status is reported back to pull requests as checks. |
| Security | Single sign-on (SAML, OIDC or LDAP), the Role-based Authorization Strategy or folder-level permissions per team, secrets from Vault or a cloud secret manager rather than Jenkins' own store, and the controller kept off the public internet with webhooks through a relay or allow-list. |
| Artifacts | A repository manager (Nexus or Artifactory) that proxies Maven Central and npm and stores built artifacts. It speeds up builds and makes air-gapped builds possible, including for this project's protoc downloads. |
| Observability | Prometheus metrics plugin, which could feed the project's existing Prometheus/Grafana setup, plus build-time and queue-length alerts. |
| High availability | Open-source Jenkins has a single controller and no active-active option. Teams rely on fast restore: JCasC plus backups of `JENKINS_HOME` on persistent storage. CloudBees CI, the commercial edition, adds high availability. |
| Upkeep | A part-time or full-time owner. Plugin upgrades are tested on a staging controller before production. |

A short JCasC example, showing the controller with no executors and a Kubernetes cloud:

```yaml
# jenkins.yaml (read by the Configuration as Code plugin)
jenkins:
  numExecutors: 0
  securityRealm:
    local:
      allowsSignup: false
  authorizationStrategy:
    loggedInUsersCanDoAnything:
      allowAnonymousRead: false
  clouds:
    - kubernetes:
        name: k8s
        namespace: jenkins-agents
        jenkinsUrl: http://jenkins:8080
        containerCapStr: "20"
unclassified:
  location:
    url: https://jenkins.example.com/
```

### Jenkins compared with GitHub Actions

| | GitHub Actions | Jenkins |
|---|---|---|
| Setup | One YAML file | Install, secure and configure a server and agents |
| Maintenance | None for hosted runners | LTS and plugin upgrades, backups, disk cleanup |
| Pipeline language | YAML with marketplace actions | Groovy (declarative or scripted) with plugins |
| Runs where | GitHub's cloud, or your own runners | Wherever you install it, including air-gapped networks |
| Test reporting | Basic, unless you add an action | Strong with the JUnit plugin: trends and per-test history |
| Shared pipeline code | Reusable workflows and composite actions | Shared libraries |
| Cost | Free tier, then per minute | Free software; you pay for machines and staff time |

## Possible next steps

1. Add `.github/workflows/ci.yml` as shown above, and a CI badge in the README.
2. Add `.github/dependabot.yml` so dependency upgrades arrive as pull requests that CI tests.
3. If the team moves to pull requests instead of pushing to `main`, require the CI jobs in branch
   protection.
4. Keep `scripts/verify.sh` and the pre-commit hook. They give faster feedback before pushing, and
   CI catches anything they miss or anything committed from a clone without the hook.
