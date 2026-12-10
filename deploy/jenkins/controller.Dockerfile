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
# Outside /var/jenkins_home: that path is a volume, so a copy there would keep the first version
# forever and later image rebuilds would not change the configuration.
COPY --chown=jenkins:jenkins casc/ /usr/share/jenkins/casc/
ENV CASC_JENKINS_CONFIG=/usr/share/jenkins/casc/jenkins.yaml \
    JAVA_OPTS="-Djenkins.install.runSetupWizard=false -Xmx512m"
