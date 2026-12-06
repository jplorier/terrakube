# Setup Terrakube Dynamic Credentials (Doppler)

Terrakube can log in to Doppler with a workload identity token, the same way it does for Vault. No Doppler token is stored in Terrakube: each job gets a short-lived one.

## Requirements

- Dynamic credentials are enabled in the API (public and private key mounted, private key in PKCS#8). See [the docs](https://docs.terrakube.io/user-guide/workspaces/dynamic-provider-credentials#generate-public-and-private-key).
- Doppler can reach these endpoints from the internet:
  - https://terrakube-api.mydomain.com/.well-known/openid-configuration
  - https://terrakube-api.mydomain.com/.well-known/jwks
- A Doppler plan with service account identities (Team or Enterprise).

## Doppler

1. Create a service account and give it read access to the projects and configs that the workspaces need.
2. Add an OIDC identity to the service account:
   - Discovery URL: `https://terrakube-api.mydomain.com`
   - `aud`: the value you set in `WORKLOAD_IDENTITY_DOPPLER_AUDIENCE`, for example `doppler.workload.identity`
   - `sub`: `organization:<organization name>:workspace:<workspace name>`

With the Doppler Terraform provider:

```terraform
resource "doppler_service_account" "terrakube" {
  name           = "terrakube"
  workplace_role = "no_access"
}

resource "doppler_project_member_service_account" "infra" {
  project              = "infra"
  service_account_slug = doppler_service_account.terrakube.slug
  role                 = "viewer"
  environments         = ["prd"]
}

resource "doppler_service_account_identity" "terrakube" {
  service_account_slug = doppler_service_account.terrakube.slug
  name                 = "terrakube"
  ttl_seconds          = 3600
  config_oidc {
    discovery_url = "https://terrakube-api.mydomain.com"
    claims {
      key    = "aud"
      values = ["doppler.workload.identity"]
    }
    claims {
      key    = "sub"
      values = ["organization:simple:workspace:doppler"]
    }
  }
}
```

## Terrakube

Add these ENV variables to the workspace, or to a collection or global variables:

| Variable | Required | Description |
|---|---|---|
| `ENABLE_DYNAMIC_CREDENTIALS_DOPPLER` | yes | Any value. Turns the feature on. |
| `WORKLOAD_IDENTITY_DOPPLER_IDENTITY` | yes | Identity ID shown on the Doppler service account. |
| `WORKLOAD_IDENTITY_DOPPLER_AUDIENCE` | yes | Must match the identity's `aud` claim. |
| `WORKLOAD_IDENTITY_DOPPLER_PROJECT` | no | Doppler project to load secrets from. |
| `WORKLOAD_IDENTITY_DOPPLER_CONFIG` | no | Doppler config to load secrets from. |
| `WORKLOAD_IDENTITY_DOPPLER_CATEGORY` | no | `TERRAFORM` (default) or `ENV`. |
| `DOPPLER_API_HOST` | no | Defaults to `https://api.doppler.com`. |

Every job gets `DOPPLER_TOKEN`, which the [Doppler Terraform provider](https://registry.terraform.io/providers/DopplerHQ/doppler/latest/docs) and the Doppler CLI read on their own.

When the project and config are set, the config's secrets are also loaded into the job, like Doppler's Terraform Cloud sync:

- `TERRAFORM`: each secret becomes `TF_VAR_<name>`. Terraform ignores the ones the module doesn't declare.
- `ENV`: each secret becomes an environment variable with the same name.

Variables already defined in Terrakube always win. A Terraform variable set in Terrakube takes precedence over the matching `TF_VAR_` value, and an environment variable set in Terrakube is never overwritten.

Secrets are read when the job starts, so a change in Doppler applies from the next job. Nothing needs to be synced or redeployed.
