{{/* Labels every object carries. */}}
{{- define "site-sync.labels" -}}
app.kubernetes.io/part-of: site-sync
app.kubernetes.io/managed-by: {{ .Release.Service }}
app.kubernetes.io/version: {{ .Values.image.tag | default .Chart.AppVersion | quote }}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version }}
{{- end -}}

{{/* Selector labels for one service: include "site-sync.selector" (dict "name" "ingest-api") */}}
{{- define "site-sync.selector" -}}
app.kubernetes.io/name: {{ .name }}
{{- end -}}

{{/* A service's image. Fails the render without a registry or tag, so nothing deploys "latest" by accident. */}}
{{- define "site-sync.image" -}}
{{- $image := .root.Values.image -}}
{{- printf "%s/%s/%s:%s" (required "image.registry is required" $image.registry) $image.prefix .name (required "image.tag is required" $image.tag) -}}
{{- end -}}

{{/* Locked down: no root, no privilege escalation, no capabilities, read-only root file system. */}}
{{- define "site-sync.podSecurityContext" -}}
runAsNonRoot: true
runAsUser: 10001
runAsGroup: 10001
fsGroup: 10001
seccompProfile:
  type: RuntimeDefault
{{- end -}}

{{- define "site-sync.containerSecurityContext" -}}
allowPrivilegeEscalation: false
readOnlyRootFilesystem: true
capabilities:
  drop: ["ALL"]
{{- end -}}
