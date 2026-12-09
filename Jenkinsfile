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
                stage('Flink job (JDK 21)') {
                    agent { docker { label NODE_LABEL; image env.CI_AGENT_IMAGE; args AGENT_ARGS; reuseNode false } }
                    steps {
                        sh 'make verify-flink'
                    }
                    post {
                        always { junit allowEmptyResults: true, testResults: 'spikes/flink-job/target/surefire-reports/*.xml' }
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
                      -t "trustscf/flink-telemetry:$IMAGE_TAG" .
                '''
            }
        }

        stage('Deploy (dev)') {
            // T010: push the sample service image and roll it out to the remote k3s cluster with Helm.
            // Off until the cluster exists: set DEPLOY_ENABLED=true and IMAGE_REGISTRY (push target, a prefix
            // ending in '/', for example ghcr.io/yitingzhiqi/) as global env, and add the credentials
            // 'registry-push' (username/password) and 'k3s-kubeconfig' (secret file).
            // Private images: create a pull secret in trustscf-dev (docs/k8s-deploy.md) and set its name as
            // the global env IMAGE_PULL_SECRET; empty means the image is public and needs no credentials.
            when { allOf { branch 'main'; environment name: 'DEPLOY_ENABLED', value: 'true' } }
            agent { docker { label NODE_LABEL; image env.CI_AGENT_IMAGE; args AGENT_ARGS; reuseNode false } }
            steps {
                withCredentials([
                    usernamePassword(credentialsId: 'registry-push', usernameVariable: 'REGISTRY_USER', passwordVariable: 'REGISTRY_PASSWORD'),
                    file(credentialsId: 'k3s-kubeconfig', variable: 'KUBECONFIG'),
                ]) {
                    sh '''
                        set +x
                        REGISTRY_HOST="${IMAGE_REGISTRY%%/*}"
                        echo "$REGISTRY_PASSWORD" | docker login "$REGISTRY_HOST" -u "$REGISTRY_USER" --password-stdin
                        set -x
                        docker tag "trustscf/vm-web:$IMAGE_TAG" "${IMAGE_REGISTRY}vm-web:$IMAGE_TAG"
                        docker push "${IMAGE_REGISTRY}vm-web:$IMAGE_TAG"
                        PULL_SECRET_ARGS=""
                        if [ -n "${IMAGE_PULL_SECRET:-}" ]; then
                            PULL_SECRET_ARGS="--set imagePullSecrets[0]=${IMAGE_PULL_SECRET}"
                        fi
                        # Last good revision, empty on the first install. --rollback-on-failure only covers
                        # the upgrade itself; a failed smoke test afterwards is rolled back below.
                        PREVIOUS=$(helm status vm-web --namespace trustscf-dev 2>/dev/null | awk '/^REVISION:/ {print $2}')
                        helm upgrade --install vm-web deploy/helm/trustscf-service \
                          --namespace trustscf-dev \
                          -f deploy/helm/trustscf-service/values-vm-web.yaml \
                          --set image.repository="${IMAGE_REGISTRY}vm-web" \
                          --set image.tag="$IMAGE_TAG" \
                          --set testImage="${REGISTRY_MIRROR}busybox:1.37" \
                          $PULL_SECRET_ARGS \
                          --rollback-on-failure --timeout 5m
                        if ! helm test vm-web --namespace trustscf-dev --logs; then
                            if [ -n "$PREVIOUS" ]; then
                                echo "Smoke test failed: rolling back to revision $PREVIOUS"
                                helm rollback vm-web "$PREVIOUS" --namespace trustscf-dev --wait --timeout 5m
                                helm status vm-web --namespace trustscf-dev | grep -q '^STATUS: deployed$'
                            else
                                # First install: nothing to roll back to. The release is kept so its pods and
                                # logs can be inspected; remove it with `helm uninstall vm-web -n trustscf-dev`.
                                echo "Smoke test failed on the first install; release kept for diagnosis"
                            fi
                            exit 1
                        fi
                    '''
                }
            }
            post {
                always { sh 'docker logout "${IMAGE_REGISTRY%%/*}" || true' }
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
