#!/usr/bin/env bash
# Write a kubeconfig for the ci-deployer ServiceAccount (deploy/k8s/ci-deployer.yaml), for the Jenkins secret
# file credential 'k3s-kubeconfig'. Run once by an administrator of the cluster, again when the token expires.
#
#   deploy/k8s/ci-kubeconfig.sh <output-file> [server-url] [ttl]      # ttl default 720h
#
# server-url is the API address as Jenkins build containers see it; the default is the current context's.
# The file holds a token: it is created with mode 600 and its content is never printed.
set -euo pipefail

out=${1:?usage: ci-kubeconfig.sh <output-file> [server-url] [ttl]}
server=${2:-$(kubectl config view --minify -o jsonpath='{.clusters[0].cluster.server}')}
ttl=${3:-720h}
ns=trustscf-dev
here=$(cd "$(dirname "$0")" && pwd)

kubectl apply -f "$here/ci-deployer.yaml" >/dev/null
ca=$(kubectl config view --minify --raw -o jsonpath='{.clusters[0].cluster.certificate-authority-data}')
token=$(kubectl -n "$ns" create token ci-deployer --duration="$ttl")

umask 077
rm -f -- "$out"
cat > "$out" <<EOF
apiVersion: v1
kind: Config
clusters:
  - name: k3s
    cluster:
      server: $server
      certificate-authority-data: $ca
users:
  - name: ci-deployer
    user:
      token: $token
contexts:
  - name: trustscf-dev
    context: { cluster: k3s, user: ci-deployer, namespace: $ns }
current-context: trustscf-dev
EOF
echo "kubeconfig for ci-deployer ($ns, valid for $ttl) written to $out"
