# Test configuration for the registry's module and provider pull-through (terrakube-io/terrakube#4140).
# cloudposse/config/yaml calls cloudposse/label/null itself (context.tf), so init needs a module that only another
# module references. Providers: hashicorp/local, hashicorp/http, cloudposse/template (from config/yaml) and
# hashicorp/random. Plans and applies without any cloud credentials.

module "label" {
  source  = "cloudposse/label/null"
  version = "0.25.0"

  namespace = "tk"
  stage     = "mirror"
  name      = "demo"
}

module "config" {
  source  = "cloudposse/config/yaml"
  version = "1.0.2"

  map_config_local_base_path = path.module
  map_config_paths           = ["config.yaml"]

  context = module.label.context
}

resource "random_pet" "name" {
  prefix = module.label.id
}

output "config" {
  value = module.config.map_configs
}

output "pet" {
  value = random_pet.name.id
}
