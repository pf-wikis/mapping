package io.github.pfwikis.layercompiler.steps;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Polygon;

public class GenerateHillshadeTest {

    private static final GeometryFactory GF = new GeometryFactory();

    private static Polygon box(double minX, double minY, double maxX, double maxY) {
        return GF.createPolygon(new Coordinate[]{
            new Coordinate(minX, minY),
            new Coordinate(maxX, minY),
            new Coordinate(maxX, maxY),
            new Coordinate(minX, maxY),
            new Coordinate(minX, minY)
        });
    }

    @Test
    public void testWrapToWorldShiftsEasternFeature() {
        var wrapped = GenerateHillshade.wrapToWorld(box(190, 0, 200, 10));
        assertEquals(2, wrapped.size());
        assertEquals(190, wrapped.get(0).getEnvelopeInternal().getMinX(), 1e-9);
        assertEquals(-170, wrapped.get(1).getEnvelopeInternal().getMinX(), 1e-9);
        assertEquals(-160, wrapped.get(1).getEnvelopeInternal().getMaxX(), 1e-9);
    }

    @Test
    public void testWrapToWorldSplitsAntimeridianCrossingFeature() {
        var wrapped = GenerateHillshade.wrapToWorld(box(170, 0, 190, 10));
        assertEquals(2, wrapped.size());

        List<Double> minLons = wrapped.stream()
            .map(g -> g.getEnvelopeInternal().getMinX())
            .sorted()
            .toList();
        assertEquals(List.of(-190.0, 170.0), minLons);
    }

    @Test
    public void testWrapToWorldShiftsWesternFeature() {
        var wrapped = GenerateHillshade.wrapToWorld(box(-200, 0, -190, 10));
        assertEquals(2, wrapped.size());
        assertEquals(-200, wrapped.get(0).getEnvelopeInternal().getMinX(), 1e-9);
        assertEquals(160, wrapped.get(1).getEnvelopeInternal().getMinX(), 1e-9);
        assertEquals(170, wrapped.get(1).getEnvelopeInternal().getMaxX(), 1e-9);
    }

    @Test
    public void testWrapLongitude() {
        assertEquals(-170, GenerateHillshade.wrapLongitude(190), 1e-9);
        assertEquals(170, GenerateHillshade.wrapLongitude(-190), 1e-9);
        assertEquals(10, GenerateHillshade.wrapLongitude(10), 1e-9);
    }

    @Test
    public void testMetadataWritesOccupancyBin() throws Exception {
        File dir = Files.createTempDirectory("hillshade-meta").toFile();
        HillshadeGrid grid = new HillshadeGrid(
            10, 10, -180, 180, -85, 85,
            List.of(), 255, 1.0, List.of(), 0, 0);
        byte[] occupancy = {(byte) 0b10101010};

        GenerateHillshade.writeMetadata(dir, grid, new HillshadeGrid.TileIndex(1, occupancy));

        String ts = Files.readString(new File(dir, "hillshade-bounds.ts").toPath());
        assertTrue(ts.contains("hillshadeMaxZoom = 1"));
        assertArrayEquals(occupancy,
            Files.readAllBytes(new File(dir, "hillshade-occupancy.bin").toPath()));
    }

    @Test
    public void testElevationLocationTypes() {
        assertTrue(GenerateHillshade.isElevationLocationType("mountain"));
        assertTrue(GenerateHillshade.isElevationLocationType("volcano"));
        assertTrue(GenerateHillshade.isElevationLocationType("vulcano"));
        assertTrue(GenerateHillshade.isElevationLocationType(" Volcano "));

        assertFalse(GenerateHillshade.isElevationLocationType("hill"));
        assertFalse(GenerateHillshade.isElevationLocationType("mountain-pass"));
        assertFalse(GenerateHillshade.isElevationLocationType((String) null));
    }
}
