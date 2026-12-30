package tr.edu.iyte.gradplatform.api.artifact;

import java.io.EOFException;
import java.io.IOException;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class ArtifactResponseTest {
    private final ArtifactController controller = new ArtifactController(null, null, null);

    @Test
    void aClosedPngStreamNeverReceivesAnotherBody() throws Exception {
        var response = new MockHttpServletResponse();
        response.setContentType("image/png");
        assertThat(controller.readFailed(new IOException("Broken pipe"), response)).isNull();
        response.flushBuffer();
        assertThat(controller.readFailed(new IOException("Output closed"), response)).isNull();
    }

    @Test
    void anIncompleteSourceStillReturnsAServiceError() {
        var problem = controller.readFailed(new EOFException("Incomplete file"), new MockHttpServletResponse());
        assertThat(problem.getStatus()).isEqualTo(503);
        assertThat(problem.getProperties()).containsEntry("code", "READ_FAILED");
    }
}
