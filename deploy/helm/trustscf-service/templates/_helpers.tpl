{{/*
One release per service, named after it: the release name is the Service name, so in-cluster addresses are the
ones the services already use as defaults (http://ledger:8080, http://scf-core:8080, ...).
*/}}
{{- define "trustscf-service.fullname" -}}
{{- default .Release.Name .Values.fullnameOverride | trunc 63 | trimSuffix "-" }}
{{- end }}

{{- define "trustscf-service.selectorLabels" -}}
app.kubernetes.io/name: {{ include "trustscf-service.fullname" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}

{{- define "trustscf-service.labels" -}}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" }}
{{ include "trustscf-service.selectorLabels" . }}
app.kubernetes.io/version: {{ (default .Chart.AppVersion .Values.image.tag) | quote }}
app.kubernetes.io/part-of: trustscf
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end }}
