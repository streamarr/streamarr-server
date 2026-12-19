{{- define "streamarr.restrictedContainer" -}}
securityContext:
  runAsNonRoot: true
  runAsUser: 1000
  runAsGroup: 1000
  allowPrivilegeEscalation: false
  capabilities:
    drop:
      - ALL
  seccompProfile:
    type: RuntimeDefault
{{- end }}

{{- define "streamarr.positiveInteger" -}}
{{- $text := printf "%v" .value -}}
{{- if not (regexMatch "^[1-9][0-9]{0,5}$" $text) -}}
{{- fail (printf "%s must be a positive integer below 1000000, not %s" .key (toJson .value)) -}}
{{- end -}}
{{- $text -}}
{{- end }}
