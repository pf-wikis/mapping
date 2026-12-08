package io.github.pfwikis.layercompiler.steps;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.MultiPolygon;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.util.AffineTransformation;

import io.github.pfwikis.layercompiler.description.Ctx;
import io.github.pfwikis.layercompiler.steps.HillshadeGrid.LocationPeak;
import io.github.pfwikis.layercompiler.steps.HillshadeGrid.TerrainConfig;
import io.github.pfwikis.layercompiler.steps.HillshadeGrid.TerrainFeature;
import io.github.pfwikis.layercompiler.steps.HillshadeGrid.TerrainType;
import io.github.pfwikis.layercompiler.steps.HillshadeGrid.TileConfig;
import io.github.pfwikis.layercompiler.steps.HillshadeGrid.TileIndex;
import io.github.pfwikis.layercompiler.steps.model.Inputs;
import io.github.pfwikis.layercompiler.steps.model.StepExecutor;
import io.github.pfwikis.layercompiler.steps.model.Time;
import io.github.pfwikis.layercompiler.steps.model.content.Content;
import io.github.pfwikis.model.Feature;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * Builds one combined DEM from hills, mountains and named mountain/volcano locations.
 *
 * Hills are noise-only, mountains are a boundary-to-centre slope with a smaller noise overlay,
 * and locations become gaussian peaks above the rest of the terrain.
 */
@Slf4j
@Getter
@Setter
@Time.Requirement(Time.Requirement.Value.REQUIRES_MERGED)
public class GenerateHillshade extends StepExecutor {

    // Fixed DEM resolution for the full-resolution base grid. Location peaks are added
    // analytically at tile resolution because a 4 km-wide peak is smaller than a cell here.
    // 8192x4096 is a compromise: doubling it again quadruples base synthesis time.
    private static final int RES_X = 8192;
    private static final int RES_Y = 4096;

    private static final double WORLD_MIN_LON = -180.0;
    private static final double WORLD_MAX_LON = 180.0;

    private static final List<String> ELEVATION_LOCATION_TYPES = List.of("mountain", "volcano", "vulcano");

    private String layer = "hillshade";

    // Elevations are in metres. They are deliberately much larger than the old
    // 0..255 values because MapLibre's hillshade-exaggeration is capped at 1;
    // relief has to be baked into the DEM instead of the paint property.
    private double hillElevation = 2000;
    private double hillNoiseFrequency = 0.35;
    private int hillNoiseSeed = 17;

    private double mountainElevation = 8000;
    private double mountainPower = 0.7;
    private double mountainNoiseFrequency = 1.2;
    private double mountainNoiseAmplitude = 800;
    private int mountainNoiseSeed = 23;

    private double locationElevation = 10000;
    private double locationRadiusKm = 2.0;

    private double roughnessAmplitude = 20;
    private double roughnessFrequency = 25;
    private int roughnessSeed = 31;
    private double forestAmplitude = 40;
    private double forestFrequency = 8;
    private int forestSeed = 37;

    private boolean emitBounds = true;
    private int maxZoom = 5;
    private int tileSize = 256;

    // Optional explicit world bounds. If any is NaN, auto-computed from data.
    private double boundsMinX = Double.NaN;
    private double boundsMaxX = Double.NaN;
    private double boundsMinY = Double.NaN;
    private double boundsMaxY = Double.NaN;

    @Override
    public Content process(Inputs in) throws Exception {
        log.info("Generating combined hillshade DEM for '{}'", layer);

        var features = new ArrayList<TerrainFeature>();
        readPolygons(in, "hills", TerrainType.HILL, features);
        readPolygons(in, "mountains", TerrainType.MOUNTAIN, features);
        log.info("  Combined {} hill/mountain polygons", features.size());

        var peaks = readLocationPeaks(in);
        log.info("  Added {} mountain/volcano location peaks", peaks.size());

        var forests = new ArrayList<Polygon>();
        readForests(in, forests);
        log.info("  Added {} forest polygons", forests.size());

        var hillConfig = new TerrainConfig(
                hillElevation, 1.0, hillNoiseFrequency, 0, hillNoiseSeed, false);
        var mountainConfig = new TerrainConfig(
                mountainElevation, mountainPower, mountainNoiseFrequency, mountainNoiseAmplitude,
                mountainNoiseSeed, true);

        HillshadeGrid grid;
        if (hasExplicitBounds()) {
            grid = new HillshadeGrid(RES_X, RES_Y, boundsMinX, boundsMaxX, boundsMinY, boundsMaxY,
                    features, hillConfig, mountainConfig, List.of());
        } else {
            grid = new HillshadeGrid(RES_X, RES_Y, features, hillConfig, mountainConfig, List.of());
        }

        var targetDir = Ctx.INSTANCE.getOptions().targetDirectory();
        var genDir = Ctx.INSTANCE.getOptions().targetGenDirectory();

        // One terrarium-encoded DEM source shared by hills, mountains, forests and locations.
        var tileConfig = new TileConfig(
                peaks, forests,
                roughnessAmplitude, roughnessFrequency, roughnessSeed,
                forestAmplitude, forestFrequency, forestSeed);
        var tileIndex = grid.writeDemTilesToDirectory(new File(targetDir, layer), maxZoom, tileSize, tileConfig);
        log.info("  Wrote combined terrarium DEM tiles to '{}' up to zoom {}", layer, maxZoom);

        if (emitBounds) {
            writeMetadata(genDir, grid, tileIndex);
        }

        return Content.empty();
    }

    private boolean hasExplicitBounds() {
        return !Double.isNaN(boundsMinX) && !Double.isNaN(boundsMaxX)
            && !Double.isNaN(boundsMinY) && !Double.isNaN(boundsMaxY);
    }

    private void readPolygons(Inputs in, String inputKey, TerrainType type, List<TerrainFeature> target) {
        var data = in.getInputs().get(inputKey);
        if (data == null) {
            log.warn("  Missing '{}' input for combined hillshade", inputKey);
            return;
        }
        var fc = data.toFeatureCollection();
        for (var feature : fc.getFeatures()) {
            var geometry = convertToJts(feature);
            if (geometry == null || geometry.isEmpty()) {
                continue;
            }
            // The vector tile compiler renders longitudes modulo 360. Mirror that
            // here so terrain east of the antimeridian lines up with its polygons.
            for (var wrapped : wrapToWorld(geometry)) {
                target.add(new TerrainFeature(wrapped, type));
            }
        }
    }

    /**
     * Return copies of a geometry covering every longitude copy it can be rendered at.
     * A feature that crosses the antimeridian (e.g. 115..197) contributes both its
     * 115..180 part and its -180..-163 part.
     */
    static List<Geometry> wrapToWorld(Geometry geometry) {
        var result = new ArrayList<Geometry>();
        if (geometry == null || geometry.isEmpty()) {
            return result;
        }
        result.add(geometry);
        Envelope env = geometry.getEnvelopeInternal();
        if (env.getMaxX() > WORLD_MAX_LON) {
            result.add(AffineTransformation.translationInstance(-360.0, 0.0).transform(geometry));
        }
        if (env.getMinX() < WORLD_MIN_LON) {
            result.add(AffineTransformation.translationInstance(360.0, 0.0).transform(geometry));
        }
        return result;
    }

    private List<LocationPeak> readLocationPeaks(Inputs in) {
        var data = in.getInputs().get("locations");
        if (data == null) {
            log.warn("  Missing 'locations' input for combined hillshade");
            return List.of();
        }
        var result = new ArrayList<LocationPeak>();
        for (var feature : data.toFeatureCollection().getFeatures()) {
            if (!isElevationLocationType(feature)) {
                continue;
            }
            var geometry = feature.getGeometry();
            if (geometry instanceof io.github.pfwikis.model.Geometry.Point point) {
                double lon = wrapLongitude(point.getCoordinates().lng());
                result.add(new LocationPeak(
                        new Coordinate(lon, point.getCoordinates().lat()),
                        locationElevation, locationRadiusKm));
            }
        }
        return result;
    }

    private void readForests(Inputs in, List<Polygon> target) {
        var data = in.getInputs().get("forests");
        if (data == null) {
            log.warn("  Missing 'forests' input for combined hillshade");
            return;
        }
        for (var feature : data.toFeatureCollection().getFeatures()) {
            var geometry = convertToJts(feature);
            if (geometry == null || geometry.isEmpty()) {
                continue;
            }
            for (var wrapped : wrapToWorld(geometry)) {
                addPolygons(wrapped, target);
            }
        }
    }

    private static void addPolygons(Geometry geometry, List<Polygon> target) {
        if (geometry instanceof MultiPolygon mp) {
            for (int i = 0; i < mp.getNumGeometries(); i++) {
                target.add((Polygon) mp.getGeometryN(i));
            }
        } else if (geometry instanceof Polygon p) {
            target.add(p);
        }
    }

    static double wrapLongitude(double lon) {
        while (lon > WORLD_MAX_LON) {
            lon -= 360.0;
        }
        while (lon < WORLD_MIN_LON) {
            lon += 360.0;
        }
        return lon;
    }

    static boolean isElevationLocationType(Feature feature) {
        return feature != null && isElevationLocationType(feature.getProperties().getType());
    }

    static boolean isElevationLocationType(String type) {
        if (type == null) {
            return false;
        }
        return ELEVATION_LOCATION_TYPES.contains(type.trim().toLowerCase(Locale.ROOT));
    }

    static void writeMetadata(File genDir, HillshadeGrid grid, TileIndex index) throws Exception {
        var tsFile = new File(genDir, "hillshade-bounds.ts");
        String content = String.format(Locale.US,
            "// Generated by GenerateHillshade. Do not edit.\n"
            + "export const hillshadeBounds = [%s, %s, %s, %s] as const;\n"
            + "export const hillshadeMaxZoom = %d;\n",
            grid.getMinX(), grid.getMinY(), grid.getMaxX(), grid.getMaxY(),
            index.maxZoom()
        );
        var tmpTs = new File(genDir, "hillshade-bounds.ts.tmp");
        Files.writeString(tmpTs.toPath(), content);
        Files.move(tmpTs.toPath(), tsFile.toPath(), StandardCopyOption.REPLACE_EXISTING);

        var binFile = new File(genDir, "hillshade-occupancy.bin");
        var tmpBin = new File(genDir, "hillshade-occupancy.bin.tmp");
        Files.write(tmpBin.toPath(), index.occupancy());
        Files.move(tmpBin.toPath(), binFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        log.info("  Wrote bounds/occupancy files {} and {}", tsFile.getAbsolutePath(), binFile.getAbsolutePath());
    }

    private Geometry convertToJts(Feature f) {
        if (f == null || f.getGeometry() == null) return null;
        var modelGeom = f.getGeometry();
        if (modelGeom instanceof io.github.pfwikis.model.Geometry.Polygon p) {
            var shell = ringToJts(p.getCoordinates().get(0));
            var holes = new org.locationtech.jts.geom.LinearRing[p.getCoordinates().size() - 1];
            for (int i = 1; i < p.getCoordinates().size(); i++) {
                holes[i - 1] = ringToJts(p.getCoordinates().get(i));
            }
            return new org.locationtech.jts.geom.GeometryFactory().createPolygon(shell, holes);
        } else if (modelGeom instanceof io.github.pfwikis.model.Geometry.MultiPolygon mp) {
            var polys = new org.locationtech.jts.geom.Polygon[mp.getCoordinates().size()];
            int idx = 0;
            for (var polyCoors : mp.getCoordinates()) {
                var shell = ringToJts(polyCoors.get(0));
                var holes = new org.locationtech.jts.geom.LinearRing[polyCoors.size() - 1];
                for (int i = 1; i < polyCoors.size(); i++) {
                    holes[i - 1] = ringToJts(polyCoors.get(i));
                }
                polys[idx++] = new org.locationtech.jts.geom.GeometryFactory().createPolygon(shell, holes);
            }
            return new org.locationtech.jts.geom.GeometryFactory().createMultiPolygon(polys);
        }
        return null;
    }

    private org.locationtech.jts.geom.LinearRing ringToJts(List<io.github.pfwikis.model.LngLat> ring) {
        var coords = new Coordinate[ring.size()];
        for (int i = 0; i < ring.size(); i++) {
            var ll = ring.get(i);
            coords[i] = new Coordinate(ll.lng(), ll.lat());
        }
        return new org.locationtech.jts.geom.GeometryFactory().createLinearRing(coords);
    }

    @Override
    public boolean isCacheable() {
        // This step writes DEM tiles and a generated bounds file as side effects.
        return false;
    }
}
