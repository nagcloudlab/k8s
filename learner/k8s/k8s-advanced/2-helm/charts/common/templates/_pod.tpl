{{/*
The Pod spec shared by Deployments and StatefulSets.
Fixed for every service: non-root, read-only root filesystem, no capabilities, seccomp,
no API token, spread over nodes, a writable /tmp. Everything else comes from values.
*/}}
{{- define "common.podSpec" -}}
{{- $v := .Values -}}
automountServiceAccountToken: false
terminationGracePeriodSeconds: {{ $v.terminationGracePeriodSeconds | default 30 }}
securityContext:
  runAsNonRoot: true
  runAsUser: {{ $v.runAsUser }}
  runAsGroup: {{ $v.runAsUser }}
  {{- if $v.persistence }}
  fsGroup: {{ $v.runAsUser }}
  {{- end }}
  seccompProfile:
    type: RuntimeDefault
topologySpreadConstraints:
- maxSkew: 1
  topologyKey: kubernetes.io/hostname
  whenUnsatisfiable: ScheduleAnyway
  labelSelector:
    matchLabels:
      {{- include "common.selector" . | nindent 6 }}
containers:
- name: {{ .Chart.Name }}
  image: {{ $v.image }}
  imagePullPolicy: IfNotPresent
  {{- with $v.command }}
  command:
    {{- toYaml . | nindent 4 }}
  {{- end }}
  {{- with $v.args }}
  args:
    {{- toYaml . | nindent 4 }}
  {{- end }}
  {{- if $v.port }}
  ports:
  - name: {{ $v.portName | default "http" }}
    containerPort: {{ $v.port }}
  {{- end }}
  {{- with $v.envFrom }}
  envFrom:
    {{- toYaml . | nindent 4 }}
  {{- end }}
  {{- with $v.env }}
  env:
    {{- toYaml . | nindent 4 }}
  {{- end }}
  resources:
    {{- toYaml $v.resources | nindent 4 }}
  securityContext:
    allowPrivilegeEscalation: false
    readOnlyRootFilesystem: true
    capabilities:
      drop: ["ALL"]
  {{- with $v.startupProbe }}
  startupProbe:
    {{- toYaml . | nindent 4 }}
  {{- end }}
  {{- with $v.readinessProbe }}
  readinessProbe:
    {{- toYaml . | nindent 4 }}
  {{- end }}
  {{- with $v.livenessProbe }}
  livenessProbe:
    {{- toYaml . | nindent 4 }}
  {{- end }}
  {{- with $v.lifecycle }}
  lifecycle:
    {{- toYaml . | nindent 4 }}
  {{- end }}
  volumeMounts:
  - name: tmp
    mountPath: /tmp
  {{- if $v.persistence }}
  - name: data
    mountPath: {{ $v.persistence.mountPath }}
  {{- end }}
  {{- with $v.extraVolumeMounts }}
  {{- toYaml . | nindent 2 }}
  {{- end }}
volumes:
- name: tmp
  emptyDir:
    {{- toYaml ($v.tmp | default (dict "sizeLimit" "64Mi")) | nindent 4 }}
{{- with $v.extraVolumes }}
{{- toYaml . | nindent 0 }}
{{- end }}
{{- end }}

{{/* Pod annotations: a checksum of the chart's configmap.yaml, so Pods restart when it changes. */}}
{{- define "common.podAnnotations" -}}
{{- if .Values.configChecksum -}}
annotations:
  checksum/config: {{ include (print .Template.BasePath "/configmap.yaml") . | sha256sum }}
{{- end }}
{{- end }}
