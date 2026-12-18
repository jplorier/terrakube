# A long multi-line string whose first lines never change: the structured plan view
# used to show both sides clipped to the same one-line prefix.
variable "image_tag" {
  type    = string
  default = "1.27.0"
}

variable "replicas" {
  type    = number
  default = 2
}

resource "terraform_data" "chart_values" {
  input = <<-EOT
    nameOverride: web
    fullnameOverride: web
    replicaCount: ${var.replicas}
    image:
      repository: nginx
      tag: "${var.image_tag}"
      pullPolicy: IfNotPresent
    service:
      type: ClusterIP
      port: 80
    ingress:
      enabled: true
      className: nginx
      hosts:
        - host: web.example.com
          paths:
            - path: /
              pathType: Prefix
    resources:
      requests:
        cpu: 100m
        memory: 128Mi
      limits:
        memory: 256Mi
    nodeSelector:
      kubernetes.io/os: linux
    tolerations: []
    affinity: {}
    podAnnotations:
      prometheus.io/scrape: "true"
      prometheus.io/port: "9113"
  EOT
}
