package io.github.pfwikis.layercompiler.steps;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import javax.imageio.ImageIO;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.MultiPolygon;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.Polygon;

import io.github.pfwikis.fractaldetailer.FastNoiseLite;
import lombok.extern.slf4j.Slf4j;

/**
 * Synthesizes a single DEM from hill polygons, mountain polygons and named peaks.
 *
 * Terrain model:
 * 1. Hills are noise, faded out at the polygon boundary so they do not look like cut-out plates.
 * 2. Mountains are a distance-from-boundary slope rising to the innermost points, with a
 *    higher-frequency, lower-amplitude noise layer on top.
 * 3. Mountain/volcano locations are gaussian bumps that rise above the surrounding terrain.
 *
 * All three are merged into one elevation grid by taking the maximum elevation per cell, then
 * the grid is terrarium-encoded into XYZ PNG tiles for maplibre's raster-dem source.
 */
@Slf4j
public class HillshadeGrid {

    public enum TerrainType {
        HILL,
        MOUNTAIN
    }

    /** A polygon and the terrain model that should be applied to it. */
    public record TerrainFeature(Geometry geometry, TerrainType type) {}

    /**
     * @param maxElevation base elevation contributed by the polygon
     * @param power exponent applied to the normalized boundary distance (mountains only)
     * @param noiseFrequency noise frequency in world-coordinate units (degrees here)
     * @param noiseAmplitude noise amplitude added on top of the mountain slope; unused for hills,
     *                       whose maxElevation already covers the full noise range
     * @param distanceSlope true for mountains, false for noise-only hills
     */
    public record TerrainConfig(
            double maxElevation,
            double power,
            double noiseFrequency,
            double noiseAmplitude,
            int noiseSeed,
            boolean distanceSlope) {}

    /** A named mountain/volcano location rendered as a gaussian peak. */
    public record TerrainBump(Coordinate coordinate, double peak, double radiusDegrees) {}

    /** A named mountain/volcano peak with a metric footprint. */
    public record LocationPeak(Coordinate coordinate, double peakMeters, double radiusKm) {}

    /**
     * Max-zoom occupancy bitmap for the frontend. One bit per max-zoom tile,
     * indexed by {@code y * (1 << maxZoom) + x}; 1 means the tile has terrain.
     */
    public record TileIndex(int maxZoom, byte[] occupancy) {}

    /**
     * Output-time detail applied on top of the synthesized hill/mountain DEM.
     * Location peaks are analytic so a 4 km-wide peak is not lost in the coarse base grid.
     */
    public record TileConfig(
            List<LocationPeak> locationPeaks,
            List<Polygon> forests,
            double roughnessAmplitude,
            double roughnessFrequency,
            int roughnessSeed,
            double forestAmplitude,
            double forestFrequency,
            int forestSeed) {

        public static final TileConfig NONE = new TileConfig(
                List.of(), List.of(), 0, 0, 0, 0, 0, 0);
    }

    // world coordinate bounds
    private final double minX, maxX, minY, maxY;
    private final int width, height;
    private final double cellSizeX, cellSizeY;
    private final float[][] dem;
    private final boolean[][] covered;  // true = cell was touched by at least one terrain feature or bump
    private final double maxBaseElevation;

    private static final GeometryFactory GF = new GeometryFactory();

    /**
     * Legacy constructor: treats all polygons as mountains without noise.
     */
    public HillshadeGrid(int width, int height, List<Geometry> polygons,
                         int maxElevation, double power,
                         List<Coordinate> pointBumps, double bumpPeak, double bumpSigmaDegrees) {
        this(width, height, Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                polygons, maxElevation, power, pointBumps, bumpPeak, bumpSigmaDegrees);
    }

    /**
     * Legacy constructor with explicit bounds: treats all polygons as mountains without noise.
     */
    public HillshadeGrid(int width, int height,
                         double explicitMinX, double explicitMaxX, double explicitMinY, double explicitMaxY,
                         List<Geometry> polygons, int maxElevation, double power,
                         List<Coordinate> pointBumps, double bumpPeak, double bumpSigmaDegrees) {
        this(width, height, explicitMinX, explicitMaxX, explicitMinY, explicitMaxY,
                legacyFeatures(polygons),
                new TerrainConfig(maxElevation, power, 0, 0, 0, false),
                new TerrainConfig(maxElevation, power, 0, 0, 0, true),
                legacyBumps(pointBumps, bumpPeak, bumpSigmaDegrees));
    }

    /**
     * Auto-compute bounds from all terrain features and bumps (with 5% padding).
     */
    public HillshadeGrid(int width, int height,
                         List<TerrainFeature> features,
                         TerrainConfig hillConfig, TerrainConfig mountainConfig,
                         List<TerrainBump> bumps) {
        this(width, height, Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                features, hillConfig, mountainConfig, bumps);
    }

    /**
     * Use explicit bounds. If any bound is NaN, falls back to auto-compute.
     */
    public HillshadeGrid(int width, int height,
                         double explicitMinX, double explicitMaxX, double explicitMinY, double explicitMaxY,
                         List<TerrainFeature> features,
                         TerrainConfig hillConfig, TerrainConfig mountainConfig,
                         List<TerrainBump> bumps) {
        boolean useExplicit = !Double.isNaN(explicitMinX) && !Double.isNaN(explicitMaxX)
                           && !Double.isNaN(explicitMinY) && !Double.isNaN(explicitMaxY);
        if (useExplicit) {
            this.minX = explicitMinX;
            this.maxX = explicitMaxX;
            this.minY = explicitMinY;
            this.maxY = explicitMaxY;
        } else {
            Envelope env = new Envelope();
            for (var feature : features) {
                if (feature.geometry() != null && !feature.geometry().isEmpty()) {
                    env.expandToInclude(feature.geometry().getEnvelopeInternal());
                }
            }
            for (var bump : bumps) {
                env.expandToInclude(bump.coordinate());
            }
            double padX = Math.max((env.getMaxX() - env.getMinX()) * 0.05, 1.0);
            double padY = Math.max((env.getMaxY() - env.getMinY()) * 0.05, 1.0);
            this.minX = env.getMinX() - padX;
            this.maxX = env.getMaxX() + padX;
            this.minY = env.getMinY() - padY;
            this.maxY = env.getMaxY() + padY;
        }

        this.width = width;
        this.height = height;
        this.cellSizeX = (maxX - minX) / width;
        this.cellSizeY = (maxY - minY) / height;
        this.dem = new float[height][width];
        this.covered = new boolean[height][width];
        this.maxBaseElevation = Math.max(
                hillConfig == null ? 0 : hillConfig.maxElevation(),
                mountainConfig == null ? 0 : mountainConfig.maxElevation());

        for (var feature : features) {
            var config = feature.type() == TerrainType.HILL ? hillConfig : mountainConfig;
            addGeometry(feature.geometry(), config);
        }

        for (var bump : bumps) {
            addPointBump(bump);
        }
    }

    private static List<TerrainFeature> legacyFeatures(List<Geometry> polygons) {
        var result = new ArrayList<TerrainFeature>(polygons.size());
        for (var polygon : polygons) {
            result.add(new TerrainFeature(polygon, TerrainType.MOUNTAIN));
        }
        return result;
    }

    private static List<TerrainBump> legacyBumps(List<Coordinate> points, double peak, double radiusDegrees) {
        var result = new ArrayList<TerrainBump>(points.size());
        for (var point : points) {
            result.add(new TerrainBump(point, peak, radiusDegrees));
        }
        return result;
    }

    private void addGeometry(Geometry geom, TerrainConfig config) {
        if (config == null || geom == null || geom.isEmpty()) {
            return;
        }
        if (geom instanceof MultiPolygon mp) {
            for (int i = 0; i < mp.getNumGeometries(); i++) {
                addSinglePolygon((Polygon) mp.getGeometryN(i), config);
            }
        } else if (geom instanceof Polygon p) {
            addSinglePolygon(p, config);
        }
    }

    private void addSinglePolygon(Polygon poly, TerrainConfig config) {
        Envelope env = poly.getEnvelopeInternal();
        int minCol = worldXToCol(env.getMinX());
        int maxCol = worldXToCol(env.getMaxX());
        int minRow = worldYToRow(env.getMaxY());
        int maxRow = worldYToRow(env.getMinY());
        minCol = clamp(minCol, 0, width - 1);
        maxCol = clamp(maxCol, 0, width - 1);
        minRow = clamp(minRow, 0, height - 1);
        maxRow = clamp(maxRow, 0, height - 1);

        boolean[][] inside = new boolean[maxRow - minRow + 1][maxCol - minCol + 1];
        for (int row = minRow; row <= maxRow; row++) {
            for (int col = minCol; col <= maxCol; col++) {
                Coordinate c = new Coordinate(colToWorldX(col), rowToWorldY(row));
                Point p = GF.createPoint(c);
                inside[row - minRow][col - minCol] = poly.contains(p);
            }
        }

        // Exact Euclidean distance transform. A 4-neighbour BFS produced diamond-shaped
        // distance rings, which made the mountain hillshade look like flat, blocky facets.
        double[][] dist = euclideanDistanceTransform(inside);
        if (dist == null) return;

        double maxDist = 0.0;
        for (int row = 0; row <= maxRow - minRow; row++) {
            for (int col = 0; col <= maxCol - minCol; col++) {
                if (inside[row][col] && dist[row][col] > maxDist && dist[row][col] != Double.MAX_VALUE) {
                    maxDist = dist[row][col];
                }
            }
        }
        if (maxDist <= 1.0) return;

        boolean useNoise = config.noiseFrequency() > 0
                && (config.distanceSlope() ? config.noiseAmplitude() > 0 : config.maxElevation() > 0);
        FastNoiseLite noise = null;
        if (useNoise) {
            noise = new FastNoiseLite(config.noiseSeed(), (float) config.noiseFrequency());
            noise.setNoiseType(FastNoiseLite.NoiseType.OpenSimplex2);
            noise.setFractalType(FastNoiseLite.FractalType.FBm);
            noise.setFractalOctaves(4);
        }

        for (int row = minRow; row <= maxRow; row++) {
            for (int col = minCol; col <= maxCol; col++) {
                if (!inside[row - minRow][col - minCol]) continue;
                double d = dist[row - minRow][col - minCol];
                if (d == Double.MAX_VALUE) continue;

                double norm = clamp(d / maxDist, 0.0, 1.0);
                double noiseValue = 0.5;
                if (useNoise) {
                    noiseValue = (noise.getNoise((float) colToWorldX(col), (float) rowToWorldY(row)) + 1.0) / 2.0;
                    noiseValue = clamp(noiseValue, 0.0, 1.0);
                }

                double elevation;
                if (config.distanceSlope()) {
                    // Slope rises from the polygon border to the innermost points. Noise is scaled
                    // by the same slope so borders stay at zero and peaks stay at the centre.
                    // Fade over the first two cells so the outline is not a hard cliff.
                    double edgeFade = smoothStep(Math.min(1.0, d / 2.0));
                    double slope = config.maxElevation() * Math.pow(norm, config.power());
                    elevation = edgeFade * (slope + config.noiseAmplitude() * noiseValue * norm);
                    elevation = Math.min(elevation, config.maxElevation());
                } else {
                    // Hills are just noise, faded in over the first fifth of the polygon so the
                    // polygon outline is not visible as a hard step.
                    double edgeFade = smoothStep(Math.min(1.0, norm / 0.2));
                    elevation = config.maxElevation() * noiseValue * edgeFade;
                }

                if (elevation > dem[row][col]) {
                    dem[row][col] = (float) elevation;
                }
                if (elevation > 0.0) {
                    covered[row][col] = true;
                }
            }
        }
    }

    private static final double DIST_INF = 1e20;

    /**
     * Exact Euclidean distance (in grid cells) from each inside cell to the nearest
     * outside/boundary cell. Uses the separable squared-distance transform, which
     * gives smooth, round distance rings instead of BFS diamond artifacts.
     */
    private static double[][] euclideanDistanceTransform(boolean[][] inside) {
        int rows = inside.length;
        int cols = inside[0].length;

        double[][] f = new double[rows][cols];
        boolean hasSource = false;
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                if (!inside[r][c]) {
                    f[r][c] = 0.0;
                    hasSource = true;
                    continue;
                }
                boolean boundary = r == 0 || r == rows - 1 || c == 0 || c == cols - 1
                        || !inside[r - 1][c] || !inside[r + 1][c]
                        || !inside[r][c - 1] || !inside[r][c + 1];
                if (boundary) {
                    f[r][c] = 0.0;
                    hasSource = true;
                } else {
                    f[r][c] = DIST_INF;
                }
            }
        }
        if (!hasSource) {
            return null;
        }

        int maxN = Math.max(rows, cols);
        double[] line = new double[maxN];
        double[] transformed = new double[maxN];
        int[] v = new int[maxN];
        double[] z = new double[maxN + 1];

        // Transform along columns.
        double[][] g = new double[rows][cols];
        for (int r = 0; r < rows; r++) {
            System.arraycopy(f[r], 0, line, 0, cols);
            distanceTransform1d(line, transformed, cols, v, z);
            System.arraycopy(transformed, 0, g[r], 0, cols);
        }

        // Transform along rows and take the square root.
        double[][] result = new double[rows][cols];
        for (int c = 0; c < cols; c++) {
            for (int r = 0; r < rows; r++) {
                line[r] = g[r][c];
            }
            distanceTransform1d(line, transformed, rows, v, z);
            for (int r = 0; r < rows; r++) {
                result[r][c] = Math.sqrt(transformed[r]);
            }
        }
        return result;
    }

    private static void distanceTransform1d(double[] f, double[] d, int n, int[] v, double[] z) {
        int k = 0;
        v[0] = 0;
        z[0] = -DIST_INF;
        z[1] = DIST_INF;

        for (int q = 1; q < n; q++) {
            double s;
            while (true) {
                int vk = v[k];
                s = ((f[q] + (double) q * q) - (f[vk] + (double) vk * vk))
                        / (2.0 * q - 2.0 * vk);
                if (s <= z[k]) {
                    k--;
                } else {
                    break;
                }
            }
            k++;
            v[k] = q;
            z[k] = s;
            z[k + 1] = DIST_INF;
        }

        k = 0;
        for (int q = 0; q < n; q++) {
            while (z[k + 1] < q) {
                k++;
            }
            int vk = v[k];
            d[q] = (double) (q - vk) * (q - vk) + f[vk];
        }
    }

    private void addPointBump(TerrainBump bump) {
        if (bump == null || bump.radiusDegrees() <= 0 || bump.peak() <= 0) {
            return;
        }
        Coordinate c = bump.coordinate();
        int centerCol = worldXToCol(c.x);
        int centerRow = worldYToRow(c.y);
        double sigmaPixels = bump.radiusDegrees() / cellSizeY;
        int radius = (int) Math.ceil(sigmaPixels * 4);
        int minCol = Math.max(0, centerCol - radius);
        int maxCol = Math.min(width - 1, centerCol + radius);
        int minRow = Math.max(0, centerRow - radius);
        int maxRow = Math.min(height - 1, centerRow + radius);

        for (int row = minRow; row <= maxRow; row++) {
            for (int col = minCol; col <= maxCol; col++) {
                double dx = (col - centerCol) * cellSizeX;
                double dy = (row - centerRow) * cellSizeY;
                double distSq = dx * dx + dy * dy;
                double bumpElevation = bump.peak() * Math.exp(-distSq / (2 * bump.radiusDegrees() * bump.radiusDegrees()));
                if (bumpElevation > dem[row][col]) {
                    dem[row][col] = (float) bumpElevation;
                }
                if (bumpElevation > 1.0) {
                    covered[row][col] = true;
                }
            }
        }
    }

    /**
     * Terrarium encode a single elevation value in metres.
     * Returns [red, green, blue].
     */
    public static int[] encodeTerrarium(int elevation) {
        int value = elevation + 32768;
        int red = value / 256;
        int green = value % 256;
        int blue = 0;
        return new int[]{red, green, blue};
    }

    /**
     * Terrarium decode RGB values back to elevation.
     */
    public static int decodeTerrarium(int red, int green, int blue) {
        double decoded = (red * 256.0 + green + blue / 256.0) - 32768.0;
        return (int) Math.round(decoded);
    }

    /**
     * Write terrarium-encoded DEM tiles for multiple zoom levels.
     * Output directory: outputDir/hillshade-{layerName}/{z}/{x}/{y}.png
     */
    public void writeDemTiles(File outputDir, String layerName, int maxZoom, int tileSize) throws IOException {
        writeDemTilesToDirectory(new File(outputDir, "hillshade-" + layerName), maxZoom, tileSize);
    }

    /** Write terrarium-encoded DEM tiles directly into {@code baseDir}/{z}/{x}/{y}.png. */
    public void writeDemTilesToDirectory(File baseDir, int maxZoom, int tileSize) throws IOException {
        writeDemTilesToDirectory(baseDir, maxZoom, tileSize, TileConfig.NONE);
    }

    /**
     * Generate the maximum zoom at 2x resolution, downsample it for antialiasing, then
     * build every lower zoom by stitching the four child tiles and averaging 2x2.
     */
    public TileIndex writeDemTilesToDirectory(File baseDir, int maxZoom, int tileSize, TileConfig config)
            throws IOException {
        baseDir.mkdirs();
        writeEmptyTilePng(baseDir, createEmptyTilePng(tileSize));

        Set<Long> nonEmpty = generateMaxZoomTiles(baseDir, maxZoom, tileSize, config);
        int written = 1 + nonEmpty.size();
        byte[] occupancy = occupancyBitmap(maxZoom, nonEmpty);

        for (int z = maxZoom - 1; z >= 0; z--) {
            nonEmpty = buildParentZoom(baseDir, z, tileSize, nonEmpty);
            written += nonEmpty.size();
        }

        log.info("  Wrote {} DEM files (non-empty tiles + empty.png) to '{}' up to zoom {}",
                written, baseDir, maxZoom);
        return new TileIndex(maxZoom, occupancy);
    }

    private static byte[] occupancyBitmap(int z, Set<Long> nonEmpty) {
        int n = 1 << z;
        byte[] bits = new byte[(n * n + 7) / 8];
        for (long key : nonEmpty) {
            int x = (int) (key >>> 32);
            int y = (int) key;
            if (x < 0 || x >= n || y < 0 || y >= n) {
                continue;
            }
            int index = y * n + x;
            bits[index >> 3] |= (byte) (1 << (index & 7));
        }
        return bits;
    }

    private static long tileKey(int x, int y) {
        return ((long) x << 32) ^ (y & 0xffffffffL);
    }

    private Set<Long> generateMaxZoomTiles(File baseDir, int z, int tileSize,
                                           TileConfig config) throws IOException {
        Set<Long> nonEmpty = new HashSet<>();
        int res = tileSize * 2;

        FastNoiseLite roughness = makeNoise(
                config.roughnessAmplitude(), config.roughnessFrequency(), config.roughnessSeed(),
                3, FastNoiseLite.NoiseType.OpenSimplex2, 0.5f);
        FastNoiseLite forestNoise = makeNoise(
                config.forestAmplitude(), config.forestFrequency(), config.forestSeed(),
                2, FastNoiseLite.NoiseType.Perlin, 0.4f);

        int minTx = lonToTileX(minX, z);
        int maxTx = lonToTileX(maxX, z);
        int minTy = latToTileY(maxY, z);
        int maxTy = latToTileY(minY, z);

        for (int tx = minTx; tx <= maxTx; tx++) {
            for (int ty = minTy; ty <= maxTy; ty++) {
                double west = tileXToLon(tx, z);
                double east = tileXToLon(tx + 1, z);
                double north = tileYToLat(ty, z);
                double south = tileYToLat(ty + 1, z);

                boolean baseData = tileHasData(z, tx, ty);
                List<ActivePeak> peaks = peaksForTile(config.locationPeaks(), west, east, north, south);
                if (!baseData && peaks.isEmpty()) {
                    continue;
                }

                boolean[][] forestMask = null;
                if ((baseData || !peaks.isEmpty()) && forestNoise != null && !config.forests().isEmpty()) {
                    var forests = forestsForTile(config.forests(), west, east, north, south);
                    if (!forests.isEmpty()) {
                        forestMask = rasterizeForests(forests, west, east, north, south, z, ty, res);
                    }
                }

                float[][] heights = new float[res][res];
                for (int row = 0; row < res; row++) {
                    double lat = tileYToLat(ty + (row + 0.5) / res, z);
                    double cosLat = Math.cos(Math.toRadians(lat));
                    for (int col = 0; col < res; col++) {
                        double lon = west + (east - west) * (col + 0.5) / res;

                        float base = Math.min(sampleDemSmooth(lon, lat), (float) maxBaseElevation);
                        double elevation = base;
                        if (!peaks.isEmpty()) {
                            double peak = peakHeightAt(peaks, lon, lat);
                            if (peak > elevation) {
                                elevation = peak;
                            }
                        }

                        if (elevation > 0.0) {
                            if (forestMask != null && forestMask[row][col]) {
                                if (forestNoise != null) {
                                    elevation += forestNoise.getNoise(
                                            (float) (lon * cosLat), (float) lat) * config.forestAmplitude();
                                }
                            } else if (base > 0.0 && roughness != null) {
                                elevation += roughness.getNoise(
                                        (float) (lon * cosLat), (float) lat) * config.roughnessAmplitude();
                            }
                        }

                        if (elevation < 0.0) {
                            elevation = 0.0;
                        }
                        heights[row][col] = (float) elevation;
                    }
                }

                writeTile(baseDir, z, tx, ty, downsample(heights, tileSize));
                nonEmpty.add(tileKey(tx, ty));
            }
        }
        return nonEmpty;
    }

    private Set<Long> buildParentZoom(File baseDir, int z, int tileSize,
                                      Set<Long> childNonEmpty) throws IOException {
        Set<Long> parentNonEmpty = new HashSet<>();
        int minTx = lonToTileX(minX, z);
        int maxTx = lonToTileX(maxX, z);
        int minTy = latToTileY(maxY, z);
        int maxTy = latToTileY(minY, z);
        int res = tileSize * 2;

        for (int tx = minTx; tx <= maxTx; tx++) {
            for (int ty = minTy; ty <= maxTy; ty++) {
                boolean anyChild = false;
                for (int dy = 0; dy < 2 && !anyChild; dy++) {
                    for (int dx = 0; dx < 2; dx++) {
                        if (childNonEmpty.contains(tileKey(2 * tx + dx, 2 * ty + dy))) {
                            anyChild = true;
                            break;
                        }
                    }
                }
                if (!anyChild) {
                    continue;
                }

                int[][] elevations = new int[res][res];
                for (int dy = 0; dy < 2; dy++) {
                    for (int dx = 0; dx < 2; dx++) {
                        File childFile = new File(baseDir,
                                (z + 1) + "/" + (2 * tx + dx) + "/" + (2 * ty + dy) + ".png");
                        if (!childFile.isFile()) {
                            continue;
                        }
                        BufferedImage child = ImageIO.read(childFile);
                        if (child == null) {
                            continue;
                        }
                        int rowOffset = dy * tileSize;
                        int colOffset = dx * tileSize;
                        for (int row = 0; row < tileSize; row++) {
                            for (int col = 0; col < tileSize; col++) {
                                int rgb = child.getRGB(col, row);
                                elevations[rowOffset + row][colOffset + col] = decodeTerrarium(
                                        (rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF);
                            }
                        }
                    }
                }

                BufferedImage out = new BufferedImage(tileSize, tileSize, BufferedImage.TYPE_INT_RGB);
                for (int row = 0; row < tileSize; row++) {
                    for (int col = 0; col < tileSize; col++) {
                        int sum = elevations[2 * row][2 * col]
                                + elevations[2 * row][2 * col + 1]
                                + elevations[2 * row + 1][2 * col]
                                + elevations[2 * row + 1][2 * col + 1];
                        int elevation = Math.max(0, Math.round(sum / 4.0f));
                        out.setRGB(col, row, terrariumColor(elevation));
                    }
                }
                writeTile(baseDir, z, tx, ty, out);
                parentNonEmpty.add(tileKey(tx, ty));
            }
        }
        return parentNonEmpty;
    }

    private static FastNoiseLite makeNoise(double amplitude, double frequency, int seed,
                                           int octaves, FastNoiseLite.NoiseType type, float gain) {
        if (amplitude == 0 || frequency <= 0) {
            return null;
        }
        var noise = new FastNoiseLite(seed, (float) frequency);
        noise.setNoiseType(type);
        noise.setFractalType(FastNoiseLite.FractalType.FBm);
        noise.setFractalOctaves(octaves);
        noise.setFractalGain(gain);
        return noise;
    }

    private record ActivePeak(double lon, double lat, double peak, double radiusKm, double cosLat) {}

    private static List<ActivePeak> peaksForTile(List<LocationPeak> peaks,
                                                 double west, double east, double north, double south) {
        List<ActivePeak> result = null;
        for (var peak : peaks) {
            double cosLat = Math.cos(Math.toRadians(peak.coordinate().y));
            double dLat = peak.radiusKm() / 110.574;
            double dLon = peak.radiusKm() / (111.32 * Math.max(0.01, cosLat));
            if (peak.coordinate().x + dLon < west || peak.coordinate().x - dLon > east
                    || peak.coordinate().y + dLat < south || peak.coordinate().y - dLat > north) {
                continue;
            }
            if (result == null) {
                result = new ArrayList<>();
            }
            result.add(new ActivePeak(peak.coordinate().x, peak.coordinate().y,
                    peak.peakMeters(), peak.radiusKm(), cosLat));
        }
        return result == null ? List.of() : result;
    }

    private static double peakHeightAt(List<ActivePeak> peaks, double lon, double lat) {
        double max = 0;
        for (var peak : peaks) {
            double dx = (lon - peak.lon()) * 111.32 * peak.cosLat();
            double dy = (lat - peak.lat()) * 110.574;
            double d2 = dx * dx + dy * dy;
            double r2 = peak.radiusKm() * peak.radiusKm();
            if (d2 < r2) {
                double t = 1.0 - d2 / r2;
                double height = peak.peak() * t * t;
                if (height > max) {
                    max = height;
                }
            }
        }
        return max;
    }

    private static List<Polygon> forestsForTile(List<Polygon> forests,
                                                double west, double east, double north, double south) {
        List<Polygon> result = null;
        var tileEnvelope = new Envelope(west, east, south, north);
        for (var forest : forests) {
            if (forest.getEnvelopeInternal().intersects(tileEnvelope)) {
                if (result == null) {
                    result = new ArrayList<>();
                }
                result.add(forest);
            }
        }
        return result == null ? List.of() : result;
    }

    /** Scanline-rasterize the forest polygons into the 2x supersampled tile grid. */
    private boolean[][] rasterizeForests(List<Polygon> forests, double west, double east,
                                         double north, double south, int z, int ty, int res) {
        boolean[][] mask = new boolean[res][res];
        double lonScale = res / (east - west);

        for (var forest : forests) {
            double[] xs = new double[Math.max(8, forest.getNumPoints())];
            Envelope env = forest.getEnvelopeInternal();
            for (int row = 0; row < res; row++) {
                double lat = tileYToLat(ty + (row + 0.5) / res, z);
                if (lat < env.getMinY() || lat > env.getMaxY()) {
                    continue;
                }
                int count = collectIntersections(forest.getExteriorRing(), lat, xs, 0);
                for (int i = 0; i < forest.getNumInteriorRing(); i++) {
                    count = collectIntersections(forest.getInteriorRingN(i), lat, xs, count);
                }
                if (count < 2) {
                    continue;
                }
                Arrays.sort(xs, 0, count);
                for (int i = 0; i + 1 < count; i += 2) {
                    double left = xs[i];
                    double right = xs[i + 1];
                    if (right < west || left > east) {
                        continue;
                    }
                    int from = (int) Math.ceil((left - west) * lonScale - 0.5);
                    int to = (int) Math.floor((right - west) * lonScale - 0.5);
                    from = Math.max(0, from);
                    to = Math.min(res - 1, to);
                    for (int col = from; col <= to; col++) {
                        mask[row][col] = true;
                    }
                }
            }
        }
        return mask;
    }

    private static int collectIntersections(org.locationtech.jts.geom.LineString ring,
                                            double lat, double[] xs, int count) {
        var seq = ring.getCoordinateSequence();
        for (int i = 0; i + 1 < seq.size(); i++) {
            double y1 = seq.getY(i);
            double y2 = seq.getY(i + 1);
            if ((y1 > lat) != (y2 > lat)) {
                double x1 = seq.getX(i);
                double x2 = seq.getX(i + 1);
                xs[count++] = x1 + (lat - y1) * (x2 - x1) / (y2 - y1);
            }
        }
        return count;
    }

    private static BufferedImage downsample(float[][] heights, int tileSize) {
        BufferedImage img = new BufferedImage(tileSize, tileSize, BufferedImage.TYPE_INT_RGB);
        for (int row = 0; row < tileSize; row++) {
            for (int col = 0; col < tileSize; col++) {
                float sum = heights[2 * row][2 * col]
                        + heights[2 * row][2 * col + 1]
                        + heights[2 * row + 1][2 * col]
                        + heights[2 * row + 1][2 * col + 1];
                int elevation = Math.max(0, Math.round(sum / 4.0f));
                img.setRGB(col, row, terrariumColor(elevation));
            }
        }
        return img;
    }

    private static int terrariumColor(int elevation) {
        int[] rgb = encodeTerrarium(elevation);
        return (rgb[0] << 16) | (rgb[1] << 8) | rgb[2];
    }

    private static void writeTile(File baseDir, int z, int x, int y, BufferedImage img)
            throws IOException {
        File tileDir = new File(baseDir, z + "/" + x);
        tileDir.mkdirs();
        File tmpFile = new File(tileDir, y + ".png.tmp");
        ImageIO.write(img, "png", tmpFile);
        Files.move(tmpFile.toPath(), new File(tileDir, y + ".png").toPath(),
                StandardCopyOption.REPLACE_EXISTING);
    }

    private static void writeEmptyTilePng(File baseDir, byte[] emptyTile) throws IOException {
        File tmpFile = new File(baseDir, "empty.png.tmp");
        Files.write(tmpFile.toPath(), emptyTile);
        Files.move(tmpFile.toPath(), new File(baseDir, "empty.png").toPath(),
                StandardCopyOption.REPLACE_EXISTING);
    }

    /** True if the DEM has any non-zero data in (or immediately next to) this tile. */
    private boolean tileHasData(int z, int tx, int ty) {
        double west = tileXToLon(tx, z);
        double east = tileXToLon(tx + 1, z);
        double north = tileYToLat(ty, z);
        double south = tileYToLat(ty + 1, z);

        double w = Math.max(west, minX);
        double e = Math.min(east, maxX);
        double s = Math.max(south, minY);
        double n = Math.min(north, maxY);
        if (w >= e || s >= n) {
            return false;
        }

        // Include one extra cell because tile sampling uses bilinear interpolation
        // and can read from the neighbouring DEM cells at the tile border.
        int minCol = clamp(worldXToCol(w) - 1, 0, width - 1);
        int maxCol = clamp(worldXToCol(e) + 1, 0, width - 1);
        int minRow = clamp(worldYToRow(n) - 1, 0, height - 1);
        int maxRow = clamp(worldYToRow(s) + 1, 0, height - 1);

        for (int row = minRow; row <= maxRow; row++) {
            for (int col = minCol; col <= maxCol; col++) {
                if (covered[row][col]) {
                    return true;
                }
            }
        }
        return false;
    }

    private byte[] createEmptyTilePng(int tileSize) throws IOException {
        BufferedImage img = new BufferedImage(tileSize, tileSize, BufferedImage.TYPE_INT_RGB);
        int color = 128 << 16; // terrarium encoding of elevation 0
        for (int row = 0; row < tileSize; row++) {
            for (int col = 0; col < tileSize; col++) {
                img.setRGB(col, row, color);
            }
        }
        var out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    /** Sample the synthesized DEM at a given lat/lon using bilinear interpolation. */
    public float elevationAt(double lon, double lat) {
        return sampleDem(lon, lat);
    }

    private float sampleDem(double lon, double lat) {
        double dcol = (lon - minX) / cellSizeX;
        double drow = (maxY - lat) / cellSizeY;

        int col0 = (int) Math.floor(dcol);
        int row0 = (int) Math.floor(drow);
        double fx = dcol - col0;
        double fy = drow - row0;

        // Bilinear interpolation from 4 neighbors
        float v00 = samplePixel(col0, row0);
        float v10 = samplePixel(col0 + 1, row0);
        float v01 = samplePixel(col0, row0 + 1);
        float v11 = samplePixel(col0 + 1, row0 + 1);

        float v0 = v00 * (1 - (float) fx) + v10 * (float) fx;
        float v1 = v01 * (1 - (float) fx) + v11 * (float) fx;
        return v0 * (1 - (float) fy) + v1 * (float) fy;
    }

    private float samplePixel(int col, int row) {
        if (col < 0 || col >= width || row < 0 || row >= height) return 0f;
        return dem[row][col];
    }

    /**
     * Catmull-Rom bicubic sampling. Bilinear interpolation has a discontinuous
     * gradient at every DEM cell border, which the hillshade shader turns into
     * visible square facets at high zoom. Bicubic keeps the gradient continuous.
     */
    private float sampleDemSmooth(double lon, double lat) {
        double dcol = (lon - minX) / cellSizeX;
        double drow = (maxY - lat) / cellSizeY;
        int col1 = (int) Math.floor(dcol);
        int row1 = (int) Math.floor(drow);
        double fx = dcol - col1;
        double fy = drow - row1;

        double fx2 = fx * fx;
        double fx3 = fx2 * fx;
        double wx0 = -0.5 * fx3 + fx2 - 0.5 * fx;
        double wx1 = 1.5 * fx3 - 2.5 * fx2 + 1.0;
        double wx2 = -1.5 * fx3 + 2.0 * fx2 + 0.5 * fx;
        double wx3 = 0.5 * fx3 - 0.5 * fx2;

        double fy2 = fy * fy;
        double fy3 = fy2 * fy;
        double wy0 = -0.5 * fy3 + fy2 - 0.5 * fy;
        double wy1 = 1.5 * fy3 - 2.5 * fy2 + 1.0;
        double wy2 = -1.5 * fy3 + 2.0 * fy2 + 0.5 * fy;
        double wy3 = 0.5 * fy3 - 0.5 * fy2;

        double sum =
                wx0 * (wy0 * samplePixel(col1 - 1, row1 - 1)
                        + wy1 * samplePixel(col1 - 1, row1)
                        + wy2 * samplePixel(col1 - 1, row1 + 1)
                        + wy3 * samplePixel(col1 - 1, row1 + 2))
                + wx1 * (wy0 * samplePixel(col1, row1 - 1)
                        + wy1 * samplePixel(col1, row1)
                        + wy2 * samplePixel(col1, row1 + 1)
                        + wy3 * samplePixel(col1, row1 + 2))
                + wx2 * (wy0 * samplePixel(col1 + 1, row1 - 1)
                        + wy1 * samplePixel(col1 + 1, row1)
                        + wy2 * samplePixel(col1 + 1, row1 + 1)
                        + wy3 * samplePixel(col1 + 1, row1 + 2))
                + wx3 * (wy0 * samplePixel(col1 + 2, row1 - 1)
                        + wy1 * samplePixel(col1 + 2, row1)
                        + wy2 * samplePixel(col1 + 2, row1 + 1)
                        + wy3 * samplePixel(col1 + 2, row1 + 2));
        return (float) Math.max(0.0, sum);
    }

    /* --- Web Mercator tile math (lat/lon variant) --- */

    private static int lonToTileX(double lon, int zoom) {
        int n = 1 << zoom;
        return clamp((int) Math.floor(((lon + 180.0) / 360.0) * n), 0, n - 1);
    }

    private static int latToTileY(double lat, int zoom) {
        int n = 1 << zoom;
        double latRad = Math.toRadians(lat);
        return clamp((int) Math.floor((1.0 - Math.log(Math.tan(latRad) + 1.0 / Math.cos(latRad)) / Math.PI) / 2.0 * n), 0, n - 1);
    }

    private static double tileXToLon(int x, int zoom) {
        return x / (double) (1 << zoom) * 360.0 - 180.0;
    }

    private static double tileYToLat(int y, int zoom) {
        return tileYToLat((double) y, zoom);
    }

    /** Convert a fractional global tile Y coordinate to latitude. */
    private static double tileYToLat(double y, int zoom) {
        double n = Math.PI - 2.0 * Math.PI * y / (double) (1 << zoom);
        return Math.toDegrees(Math.atan(0.5 * (Math.exp(n) - Math.exp(-n))));
    }

    public void writeHillshade(File pngFile) throws IOException {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_4BYTE_ABGR);
        byte[] pixels = ((java.awt.image.DataBufferByte) img.getRaster().getDataBuffer()).getData();

        double zenith = Math.toRadians(90.0 - 45.0);
        double azimuthRad = Math.toRadians(360.0 - 315.0 + 90.0);
        double zFactor = 1.0;

        for (int row = 1; row < height - 1; row++) {
            for (int col = 1; col < width - 1; col++) {
                byte alpha = covered[row][col] ? (byte) 255 : 0;
                byte value;
                if (covered[row][col]) {
                    double dx = (dem[row][col + 1] - dem[row][col - 1]) / (2 * cellSizeX);
                    double dy = (dem[row + 1][col] - dem[row - 1][col]) / (2 * cellSizeY);
                    double slope = Math.atan(zFactor * Math.sqrt(dx * dx + dy * dy));
                    double aspect;
                    if (dx == 0) {
                        aspect = dy > 0 ? Math.PI / 2 : dy == 0 ? 0 : -Math.PI / 2;
                    } else {
                        aspect = Math.atan2(dy, -dx);
                    }
                    double hillshade = 255.0 * ((Math.cos(zenith) * Math.cos(slope))
                            + (Math.sin(zenith) * Math.sin(slope) * Math.cos(azimuthRad - aspect)));
                    hillshade = Math.max(0, Math.min(255, hillshade));
                    value = (byte) (int) hillshade;
                } else {
                    value = 0;
                }
                // ABGR order: A = pixels[i*4+0], B = pixels[i*4+1], G = i*4+2, R = i*4+3
                int idx = (row * width + col) * 4;
                pixels[idx + 0] = alpha;  // A
                pixels[idx + 1] = value;  // B
                pixels[idx + 2] = value;  // G
                pixels[idx + 3] = value;  // R
            }
        }

        // Edge pixels: transparent black
        for (int row = 0; row < height; row++) {
            for (int col : new int[]{0, width - 1}) {
                int idx = (row * width + col) * 4;
                pixels[idx + 0] = 0;
                pixels[idx + 1] = 0;
                pixels[idx + 2] = 0;
                pixels[idx + 3] = 0;
            }
        }
        for (int col = 0; col < width; col++) {
            for (int row : new int[]{0, height - 1}) {
                int idx = (row * width + col) * 4;
                pixels[idx + 0] = 0;
                pixels[idx + 1] = 0;
                pixels[idx + 2] = 0;
                pixels[idx + 3] = 0;
            }
        }

        ImageIO.write(img, "png", pngFile);
        writeWorldFile(new File(pngFile.getParent(), pngFile.getName().replace(".png", ".wld")));
    }

    private void writeWorldFile(File wldFile) throws IOException {
        String content = String.format(Locale.US,
            "%s\n0.0\n0.0\n%s\n%s\n%s\n",
            cellSizeX,
            -cellSizeY,
            minX + cellSizeX / 2.0,
            maxY + cellSizeY / 2.0
        );
        java.nio.file.Files.writeString(wldFile.toPath(), content);
    }

    private int worldXToCol(double x) {
        return (int) Math.floor((x - minX) / cellSizeX);
    }
    private int worldYToRow(double y) {
        return (int) Math.floor((maxY - y) / cellSizeY);
    }
    private double colToWorldX(int col) {
        return minX + col * cellSizeX + cellSizeX / 2.0;
    }
    private double rowToWorldY(int row) {
        return maxY - row * cellSizeY - cellSizeY / 2.0;
    }
    public double getMinX() { return minX; }
    public double getMaxX() { return maxX; }
    public double getMinY() { return minY; }
    public double getMaxY() { return maxY; }

    private static double smoothStep(double t) {
        return t * t * (3.0 - 2.0 * t);
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
