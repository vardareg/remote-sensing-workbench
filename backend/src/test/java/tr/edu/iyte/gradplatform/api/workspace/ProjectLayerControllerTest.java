package tr.edu.iyte.gradplatform.api.workspace;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import tr.edu.iyte.gradplatform.artifact.*;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.workspace.ProjectRunService;

import static org.mockito.Mockito.*;

class ProjectLayerControllerTest {
    @Test
    void closesTheVerifiedHandleOnAnInterruptedWriteWithoutResettingCommittedBytes() throws Exception {
        var runs = mock(ProjectRunService.class);
        var project = UUID.randomUUID();
        var job = UUID.randomUUID();
        var layer = ArtifactId.generate();
        var ref = new DataReference(layer, DataType.DERIVED_RASTER, "image/tiff", 3_000_000_000L,
                "SHA-256", "test", Map.of());
        var grid = new RasterMetadata(4, 3, List.of("NDVI"), -9999d, 4326, 26.6, 38.29, 26.64, 38.35);
        var input = mock(InputStream.class);
        var output = mock(ServletOutputStream.class);
        var response = mock(HttpServletResponse.class);
        when(runs.openLayer(project, job, layer.value())).thenReturn(new ArtifactService.VerifiedRaster(ref, grid, input));
        when(response.getOutputStream()).thenReturn(output);
        when(response.isCommitted()).thenReturn(true);
        when(input.transferTo(output)).thenThrow(new IOException("Connection reset"));

        new ProjectLayerController(runs).download(project, job, layer.value(), response);

        verify(response).setContentLengthLong(ref.sizeBytes());
        var calls = inOrder(input);
        calls.verify(input).transferTo(output);
        calls.verify(input).close();
        verify(response, never()).reset();
    }
}
