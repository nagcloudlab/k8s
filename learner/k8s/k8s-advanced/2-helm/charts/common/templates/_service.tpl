{{/* The Service named after the chart, plus a headless one when service.headless is true. */}}
{{- define "common.service" -}}
{{- $port := .Values.portName | default "http" -}}
apiVersion: v1
kind: Service
metadata:
  name: {{ .Chart.Name }}
  namespace: {{ .Release.Namespace }}
  labels:
    {{- include "common.labels" . | nindent 4 }}
spec:
  type: {{ .Values.service.type | default "ClusterIP" }}
  selector:
    {{- include "common.selector" . | nindent 4 }}
  ports:
  - name: {{ $port }}
    port: {{ .Values.service.port }}
    targetPort: {{ $port }}
    {{- with .Values.service.nodePort }}
    nodePort: {{ . }}
    {{- end }}
{{- if .Values.service.headless }}
---
apiVersion: v1
kind: Service
metadata:
  name: {{ .Chart.Name }}-headless
  namespace: {{ .Release.Namespace }}
  labels:
    {{- include "common.labels" . | nindent 4 }}
spec:
  clusterIP: None
  selector:
    {{- include "common.selector" . | nindent 4 }}
  ports:
  - name: {{ $port }}
    port: {{ .Values.service.port }}
    targetPort: {{ $port }}
{{- end }}
{{- end }}
