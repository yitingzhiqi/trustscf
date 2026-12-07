# syntax=docker/dockerfile:1
# Jenkins controller, configured entirely as code (plugins.txt + casc/jenkins.yaml).
ARG JENKINS_IMAGE=jenkins/jenkins:2.580.3-lts-jdk21
ARG DOCKER_CLI_IMAGE=docker:29.10-cli

FROM ${DOCKER_CLI_IMAGE} AS dockercli

FROM ${JENKINS_IMAGE}
# Docker CLI only: builds run in sibling containers on the host's Docker engine (socket mounted by compose).
COPY --from=dockercli /usr/local/bin/docker /usr/local/bin/docker
COPY --chown=jenkins:jenkins plugins.txt /usr/share/jenkins/ref/plugins.txt
RUN jenkins-plugin-cli --plugin-file /usr/share/jenkins/ref/plugins.txt
COPY --chown=jenkins:jenkins casc/ /var/jenkins_home/casc/
ENV CASC_JENKINS_CONFIG=/var/jenkins_home/casc/jenkins.yaml \
    JAVA_OPTS="-Djenkins.install.runSetupWizard=false -Xmx512m"
