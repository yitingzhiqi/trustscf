// TrustSCF CI pipeline (T009). Pipeline as code; the Jenkins side lives in deploy/jenkins/.
//
// Every stage runs inside the CI agent image (deploy/jenkins/agent.Dockerfile: JDK 25 + JDK 21 +
// make + Docker CLI), started by the Docker Pipeline plugin on the delivery host. Commands are the
// same `make` targets a developer runs (AGENTS.md section 5), so CI never has its own build logic.

// DOCKER_GID: gid of the docker group on the host, a global environment variable in Jenkins
// (set by casc/jenkins.yaml from .env); it lets the non-root agent use the mounted Docker socket.
def AGENT_ARGS = [
    // Maven repository and wrapper cache shared between builds (one-time chown, see deploy/jenkins/README.md).
    '-v trustscf-maven:/var/maven',
    // Sibling containers for Testcontainers and image builds.
    '-v /var/run/docker.sock:/var/run/docker.sock',
    "--group-add ${env.DOCKER_GID ?: '999'}",
    // Testcontainers reaches the containers it starts through the host's published ports.
    '--add-host=host.docker.internal:host-gateway',
    '-e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal',
].join(' ')

// The only executors are on the controller (casc/jenkins.yaml), which accepts labelled builds only.
def NODE_LABEL = 'docker-host'

pipeline {
    agent none

    options {
        timestamps()
        timeout(time: 60, unit: 'MINUTES')
        buildDiscarder(logRotator(numToKeepStr: '20'))
        disableConcurrentBuilds(abortPrevious: true)
    }

    environment {
        // One agent image per build, shared by all its stages: another build cannot retag it midway.
        // Unchanged layers come from the cache, so a per-build tag costs no rebuild time.
        CI_AGENT_IMAGE = "trustscf/ci-agent:${env.BRANCH_NAME.replaceAll('[^A-Za-z0-9_.-]', '-')}-${env.BUILD_NUMBER}"
        // Base images come from Docker Hub by default. Where it is not reachable, set REGISTRY_MIRROR
        // (a registry prefix ending in '/') as a global environment variable in Jenkins.
        RUNTIME_IMAGE = "${env.REGISTRY_MIRROR ?: ''}eclipse-temurin:25.0.5.1_2-jre-noble"
        FLINK_IMAGE = "${env.REGISTRY_MIRROR ?: ''}flink:2.2.1-java21"
        FLINK_BUILDER_IMAGE = "${env.REGISTRY_MIRROR ?: ''}maven:3.9.11-eclipse-temurin-21"
        IMAGE_TAG = "${env.BRANCH_NAME.replaceAll('[^A-Za-z0-9_.-]', '-')}-${env.BUILD_NUMBER}"
    }

    stages {
        stage('Agent image') {
            agent { label NODE_LABEL }
            steps {
                // Cheap when nothing changed (layer cache); keeps the agent definition in the repository.
                sh 'docker build -q -f deploy/jenkins/agent.Dockerfile -t "$CI_AGENT_IMAGE" deploy/jenkins'
            }
        }

        stage('Verify') {
            parallel {
                stage('Services (JDK 25)') {
                    agent { docker { label NODE_LABEL; image env.CI_AGENT_IMAGE; args AGENT_ARGS; reuseNode false } }
                    steps {
                        sh 'make verify'
                        stash name: 'service-jars', includes: 'spikes/version-matrix/vm-web/target/*.jar'
                    }
                    post {
                        always { junit allowEmptyResults: true, testResults: '**/target/surefire-reports/*.xml' }
                    }
                }
                stage('Web (Node 26)') {
                    // web/ demo (T601, ADR-0031): plain Node image, no Docker socket, npm cache in the workspace.
                    agent { docker { label NODE_LABEL; image "${env.REGISTRY_MIRROR ?: ''}node:26.15.1-bookworm"; reuseNode false } }
                    steps {
                        sh 'npm_config_cache="$WORKSPACE/.npm-cache" make web-build'
                    }
                }
                stage('Flink job (JDK 21)') {
                    agent { docker { label NODE_LABEL; image env.CI_AGENT_IMAGE; args AGENT_ARGS; reuseNode false } }
                    steps {
                        sh 'make verify-flink'
                    }
                    post {
                        always { junit allowEmptyResults: true, testResults: 'flink-jobs/target/surefire-reports/*.xml' }
                    }
                }
            }
        }

        stage('Integration tests') {
            // Testcontainers starts MySQL, Redis, Kafka, Nacos, ClickHouse as sibling containers.
            // Runs for main and pull requests; feature-branch pushes get fast feedback from Verify only.
            when { anyOf { branch 'main'; changeRequest() } }
            agent { docker { label NODE_LABEL; image env.CI_AGENT_IMAGE; args AGENT_ARGS; reuseNode false } }
            steps {
                sh 'make test-integration'
                sh 'make test-integration-flink'
            }
            post {
                always { junit allowEmptyResults: true, testResults: '**/target/failsafe-reports/*.xml' }
            }
        }

        stage('Dependency scan') {
            agent { docker { label NODE_LABEL; image env.CI_AGENT_IMAGE; args AGENT_ARGS; reuseNode false } }
            steps {
                withCredentials([string(credentialsId: 'nvd-api-key', variable: 'NVD_API_KEY')]) {
                    sh 'make dependency-scan'
                }
            }
            post {
                always {
                    dependencyCheckPublisher pattern: '**/dependency-check-report.xml'
                    archiveArtifacts allowEmptyArchive: true, artifacts: '**/dependency-check-report.html'
                }
            }
        }

        stage('Images') {
            agent { docker { label NODE_LABEL; image env.CI_AGENT_IMAGE; args AGENT_ARGS; reuseNode false } }
            steps {
                unstash 'service-jars'
                sh '''
                    docker build -f deploy/docker/spring-boot-service.Dockerfile \
                      --build-arg RUNTIME_IMAGE="$RUNTIME_IMAGE" \
                      --build-arg JAR=vm-web-0.1.0-SNAPSHOT.jar \
                      -t "trustscf/vm-web:$IMAGE_TAG" spikes/version-matrix/vm-web/target
                    docker build -f deploy/flink/Dockerfile \
                      --build-arg FLINK_IMAGE="$FLINK_IMAGE" \
                      --build-arg BUILDER_IMAGE="$FLINK_BUILDER_IMAGE" \
                      -t "trustscf/flink-jobs:$IMAGE_TAG" .
                '''
                // Pushing to a registry and deploying to k3s are added by T010, once the cluster exists.
            }
        }
    }

    post {
        cleanup {
            // Drop this build's agent tag; the layers stay cached for the next build.
            node(NODE_LABEL) {
                sh 'docker image rm "$CI_AGENT_IMAGE" || true'
            }
        }
    }
}
