package io.terrakube.executor.service.workspace;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.organization.Organization;
import io.terrakube.client.model.organization.OrganizationAttributes;
import io.terrakube.client.model.response.Response;
import io.terrakube.executor.configuration.ModuleMirrorProperties;
import io.terrakube.executor.configuration.ProviderMirrorProperties;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OrganizationNameResolverTest {

    private final TerrakubeClient client = mock(TerrakubeClient.class);

    private OrganizationNameResolver resolver(boolean mirror) {
        ProviderMirrorProperties providers = new ProviderMirrorProperties();
        providers.setEnabled(mirror);
        return new OrganizationNameResolver(client, providers, new ModuleMirrorProperties());
    }

    private static Organization organization(String id, String name) {
        Organization organization = new Organization();
        organization.setId(id);
        OrganizationAttributes attributes = new OrganizationAttributes();
        attributes.setName(name);
        organization.setAttributes(attributes);
        return organization;
    }

    @Test
    void theJobsOwnNameWinsWithoutAnyLookup() {
        assertEquals("acme", resolver(true).resolve("org-1", "acme"));
        verify(client, never()).getAllOrganizations();
    }

    @Test
    void noLookupWhenNoMirrorIsEnabled() {
        assertNull(resolver(false).resolve("org-1", null));
        verify(client, never()).getAllOrganizations();
    }

    @Test
    void looksUpTheNameOnceWhenTheApiDidNotSendIt() {
        Response<List<Organization>> response = new Response<>();
        response.setData(List.of(organization("org-2", "other"), organization("org-1", "acme")));
        when(client.getAllOrganizations()).thenReturn(response);

        OrganizationNameResolver resolver = resolver(true);
        assertEquals("acme", resolver.resolve("org-1", null));
        assertEquals("acme", resolver.resolve("org-1", ""));
        verify(client, times(1)).getAllOrganizations();
    }

    @Test
    void aFailedLookupLeavesTheNameUnknown() {
        when(client.getAllOrganizations()).thenThrow(new IllegalStateException("api down"));

        assertNull(resolver(true).resolve("org-1", null));
    }
}
