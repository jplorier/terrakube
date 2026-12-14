package io.terrakube.executor.service.workspace.security;

public interface WorkspaceSecurity {

    void addTerraformCredentials(String workspaceId);

    default void addTerraformCredentials(String organizationId, String workspaceId, String jobId, String stepId) {
        addTerraformCredentials(workspaceId);
    }

    default void addTerraformCredentials(String organizationId, String organizationName, String workspaceId,
                                         String jobId, String stepId) {
        addTerraformCredentials(organizationId, workspaceId, jobId, stepId);
    }

    String generateAccessToken(String workspaceId);

    String generateAccessToken(int minutes);

    default String generateAccessToken(int minutes, String workspaceId) {
        return generateAccessToken(minutes);
    }

    default String generateAccessToken(int minutes, String organizationId, String workspaceId, String jobId, String stepId) {
        return generateAccessToken(minutes, workspaceId);
    }

    /**
     * A token of the executor itself (no workspaceId, so the API classifies it as EXECUTOR_SERVICE) that names
     * the job, and the step when given, it is sent for. The executor storage endpoints accept it for that job only.
     */
    default String generateServiceToken(int minutes, String organizationId, String jobId, String stepId) {
        if (jobId == null || jobId.isBlank()) {
            throw new IllegalArgumentException("An executor service token is always for one job: jobId is required");
        }
        return generateAccessToken(minutes, organizationId, null, jobId, stepId);
    }

    default void cleanTerraformCredentials() {
    }
}
