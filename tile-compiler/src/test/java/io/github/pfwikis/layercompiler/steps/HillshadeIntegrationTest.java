package io.github.pfwikis.layercompiler.steps;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.locationtech.jts.io.geojson.GeoJsonReader;

import io.github.pfwikis.layercompiler.steps.HillshadeGrid.TerrainBump;
import io.github.pfwikis.layercompiler.steps.HillshadeGrid.TerrainFeature;
import io.github.pfwikis.layercompiler.steps.HillshadeGrid.TerrainType;
import io.github.pfwikis.model.FeatureCollection;
import io.github.pfwikis.util.Jackson;

/**
 * Integration test: reads real hills/mountains/locations GeoJSON and generates one combined DEM.
 * Requires extracted GeoJSON files from the GeoPackage (run externally via ogr2ogr).
 * Files expected at system property paths or skipped gracefully.
 */
public class HillshadeIntegrationTest {

    private GeoJsonReader geoReader = new GeoJsonReader();

    @Test
    public void testCombinedHillshadeFromRealData() throws Exception {
        File mountainsFile = findFile("mountains.geojson");
        File hillsFile = findFile("hills.geojson");
        if (mountainsFile == null && hillsFile == null) {
            return; // skip if no real data available
        }

        List<TerrainFeature> features = new ArrayList<>();
        features.addAll(readFeatures(mountainsFile, TerrainType.MOUNTAIN));
        features.addAll(readFeatures(hillsFile, TerrainType.HILL));
        assertTrue(!features.isEmpty(), "Should have hill or mountain polygons");
        System.out.println("Combined terrain polygons: " + features.size());

        List<TerrainBump> bumps = new ArrayList<>();
        File locationsFile = findFile("locations.geojson");
        if (locationsFile != null) {
            FeatureCollection locations = Jackson.JSON.readValue(locationsFile, FeatureCollection.class);
            for (var feature : locations.getFeatures()) {
                if (!GenerateHillshade.isElevationLocationType(feature)) {
                    continue;
                }
                var geometry = feature.getGeometry();
                if (geometry instanceof io.github.pfwikis.model.Geometry.Point point) {
                    bumps.add(new TerrainBump(
                        new org.locationtech.jts.geom.Coordinate(
                            point.getCoordinates().lng(), point.getCoordinates().lat()),
                        255, 0.3));
                }
            }
        }
        System.out.println("Mountain/volcano location bumps: " + bumps.size());

        var hillConfig = new HillshadeGrid.TerrainConfig(70, 1.0, 0.18, 0, 17, false);
        var mountainConfig = new HillshadeGrid.TerrainConfig(180, 0.7, 1.2, 20, 23, true);
        HillshadeGrid grid = new HillshadeGrid(
            2048, 1024, -70, 100, -40, 42,
            features, hillConfig, mountainConfig, bumps
        );

        File outDir = File.createTempFile("hillshade-combined", "");
        outDir.delete();
        grid.writeDemTilesToDirectory(outDir, 2, 256);
        File z0Tile = new File(outDir, "0/0/0.png");
        assertTrue(z0Tile.exists() && z0Tile.length() > 0, "z=0 tile should exist");
        assertNotNull(javax.imageio.ImageIO.read(z0Tile));

        File pngFile = File.createTempFile("hillshade-combined", ".png");
        pngFile.deleteOnExit();
        grid.writeHillshade(pngFile);
        assertTrue(pngFile.exists() && pngFile.length() > 0);
    }

    private List<TerrainFeature> readFeatures(File file, TerrainType type) throws Exception {
        var result = new ArrayList<TerrainFeature>();
        if (file == null) {
            return result;
        }
        FeatureCollection fc = Jackson.JSON.readValue(file, FeatureCollection.class);
        for (var feature : fc.getFeatures()) {
            var geometry = feature.getGeometry();
            if (geometry == null) {
                continue;
            }
            var jts = geoReader.read(Jackson.JSON.writeValueAsString(geometry));
            if (!jts.isEmpty()) {
                result.add(new TerrainFeature(jts, type));
            }
        }
        return result;
    }

    private File findFile(String name) {
        // Check temp dirs and known locations
        String[] paths = {
            System.getProperty("java.io.tmpdir") + "/" + name,
            "/tmp/" + name,
            "../sources/" + name,
            "/home/manuel/workspace/mapping/sources/" + name,
            "/home/manuel/workspace-priv/mapping/sources/" + name,
            "/mnt/c/Users/manuel.hegner/AppData/Local/Temp/" + name,
        };
        for (String p : paths) {
            File f = new File(p);
            if (f.exists() && f.length() > 0) {
                return f;
            }
        }
        return null;
    }
}
