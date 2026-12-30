package tr.edu.iyte.gradplatform.plugin.ingestion;

import org.springframework.stereotype.Component;

import tr.edu.iyte.gradplatform.artifact.SatelliteWindows;

@Component
public final class Sentinel2Ingestor extends SatelliteIngestor {
    public static final String ID = "sentinel2-l2a";

    public Sentinel2Ingestor(SatelliteWindows windows) {
        super(windows, ID, "Sentinel-2 L2A",
                "Read B08 at 10 m or B8A and selected SWIR bands at 20 m with SCL.",
                1);
    }
}
