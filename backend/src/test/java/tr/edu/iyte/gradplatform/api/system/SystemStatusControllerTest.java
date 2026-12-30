package tr.edu.iyte.gradplatform.api.system;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SystemStatusControllerTest {

    @Test
    void reportsTheProjectWorkspaceStatus() {
        var response = new SystemStatusController().status();

        assertEquals("iyte-grad-platform", response.service());
        assertEquals("UP", response.status());
        assertEquals("R9_PROJECT_WORKSPACE", response.phase());
    }
}
