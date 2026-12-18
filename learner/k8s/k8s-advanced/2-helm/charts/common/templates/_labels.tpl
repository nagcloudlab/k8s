{{/*
Labels. "." is the context of the chart that includes the template (vote, redis, ...),
so .Chart.Name is that chart's name and .Values its values.
*/}}

{{- define "common.selector" -}}
app.kubernetes.io/name: {{ .Chart.Name }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}

{{- define "common.labels" -}}
{{ include "common.selector" . }}
app.kubernetes.io/part-of: voting-app
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
helm.sh/chart: {{ .Chart.Name }}-{{ .Chart.Version }}
app: {{ .Chart.Name }}
version: {{ .Values.version | default "v1" }}
{{- end }}
