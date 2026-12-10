package io.terrakube.executor.service.workspace;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.organization.Organization;
import io.terrakube.executor.configuration.ModuleMirrorProperties;
import io.terrakube.executor.configuration.ProviderMirrorProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The organization name the registry mirrors take in their URLs. An API that predates the mirrors sends only the
 * organization id with the job, so the name is looked up with the executor's service token, which may read every
 * organization. Only done when a mirror is enabled; names are kept for the life of the process.
 */
@Slf4j
@Component
public class OrganizationNameResolver {

    private final TerrakubeClient terrakubeClient;
    private final boolean mirrorEnabled;
    private final Map<String, String> names = new ConcurrentHashMap<>();

    public OrganizationNameResolver(TerrakubeClient terrakubeClient, ProviderMirrorProperties providerMirror,
            ModuleMirrorProperties moduleMirror) {
        this.terrakubeClient = terrakubeClient;
        this.mirrorEnabled = providerMirror.isEnabled() || moduleMirror.isEnabled();
    }

    /** The name the job came with, else the looked-up one; null when neither is known. */
    public String resolve(String organizationId, String organizationName) {
        if (organizationName != null && !organizationName.isBlank()) {
            return organizationName;
        }
        if (!mirrorEnabled || organizationId == null || organizationId.isBlank()) {
            return organizationName;
        }
        String cached = names.get(organizationId);
        if (cached != null) {
            return cached;
        }
        try {
            List<Organization> organizations = terrakubeClient.getAllOrganizations().getData();
            if (organizations != null) {
                for (Organization organization : organizations) {
                    if (organization != null && organization.getAttributes() != null
                            && organizationId.equals(organization.getId())) {
                        String name = organization.getAttributes().getName();
                        if (name != null && !name.isBlank()) {
                            names.put(organizationId, name);
                            return name;
                        }
                    }
                }
            }
            log.warn("Organization {} not found while resolving its name for the registry mirrors", organizationId);
        } catch (RuntimeException e) {
            log.warn("Could not resolve the name of organization {} for the registry mirrors: {}", organizationId, e.getMessage());
        }
        return null;
    }
}
