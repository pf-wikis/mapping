package io.github.pfwikis.layercompiler.steps;

import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Polygon;

import java.awt.image.BufferedImage;
import java.io.File;
import java.util.List;

import javax.imageio.ImageIO;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for DEM tile generation: tile structure, terrarium pixel data, and multi-zoom consistency.
 */
public class HillshadeTileTest {

    private static final int TILE_SIZE = 256;

    @Test
    public void testTileBoundsMatch() throws Exception {
        GeometryFactory gf = new GeometryFactory();
        // Small 5x5 square centered at origin (inside [-10,10] bounds)
        Polygon poly = gf.createPolygon(new Coordinate[]{
            new Coordinate(-2.5, -2.5),
            new Coordinate(2.5, -2.5),
            new Coordinate(2.5, 2.5),
            new Coordinate(-2.5, 2.5),
            new Coordinate(-2.5, -2.5)
        });

        HillshadeGrid grid = new HillshadeGrid(
            200, 200,
            -10, 10, -10, 10,
            List.of(poly), 255, 1.0,
            List.of(), 0, 0
        );

        File tmpDir = File.createTempFile("hillshade_tiles_bounds", "");
        tmpDir.delete();
        tmpDir.mkdirs();

        for (int zoom : new int[]{2, 3, 4}) {
            File zoomDir = new File(tmpDir, "hillshade-bounds" + zoom);
            zoomDir.mkdirs();
            grid.writeDemTiles(zoomDir, "layer" + zoom, zoom, TILE_SIZE);

            File baseDir = new File(zoomDir, "hillshade-layer" + zoom);
            assertTrue(baseDir.exists() && baseDir.isDirectory(),
                    "Base directory should exist for zoom " + zoom);

            // collect every tile at every x level
            int[] tileCount = {0};
            java.util.Deque<File> stack = new java.util.ArrayDeque<>();
            stack.push(baseDir);
            while (!stack.isEmpty()) {
                File f = stack.pop();
                if (f.isFile() && f.getName().endsWith(".png")) {
                    tileCount[0]++;
                    // verify valid PNG and dimensions
                    BufferedImage img = ImageIO.read(f);
                    assertNotNull(img, "Tile should be a valid PNG: " + f.getAbsolutePath());
                    assertEquals(TILE_SIZE, img.getWidth(), "Width mismatch for " + f.getName());
                    assertEquals(TILE_SIZE, img.getHeight(), "Height mismatch for " + f.getName());
                } else if (f.isDirectory()) {
                    File[] children = f.listFiles();
                    if (children != null) {
                        for (File child : children) stack.push(child);
                    }
                }
            }
            assertTrue(tileCount[0] > 0, "At least one tile should exist at zoom " + zoom);
        }
    }

    @Test
    public void testTerrariumTilesContainElevationData() throws Exception {
        GeometryFactory gf = new GeometryFactory();
        // Large polygon covering [0,0] to [10,10]
        Polygon poly = gf.createPolygon(new Coordinate[]{
            new Coordinate(0, 0),
            new Coordinate(10, 0),
            new Coordinate(10, 10),
            new Coordinate(0, 10),
            new Coordinate(0, 0)
        });

        HillshadeGrid grid = new HillshadeGrid(
            200, 200,
            -5, 15, -5, 15,
            List.of(poly), 255, 1.0,
            List.of(), 0, 0
        );

        File tmpDir = File.createTempFile("hillshade_tiles_data", "");
        tmpDir.delete();
        tmpDir.mkdirs();

        grid.writeDemTiles(tmpDir, "data", 2, TILE_SIZE);

        File z2Dir = new File(tmpDir, "hillshade-data/2");
        assertTrue(z2Dir.exists() && z2Dir.isDirectory(), "z=2 directory should exist");

        // All tiles in the bounds are written, including empty ones, so scan
        // them all and make sure the terrain data is actually present.
        List<File> tiles = new java.util.ArrayList<>();
        collectPngs(z2Dir, tiles);
        assertFalse(tiles.isEmpty(), "At least one tile should exist at zoom 2");

        int maxDecoded = 0;
        for (File tile : tiles) {
            assertTrue(tile.length() > 0, "Tile should have content");

            BufferedImage img = ImageIO.read(tile);
            assertNotNull(img);
            assertEquals(TILE_SIZE, img.getWidth());
            assertEquals(TILE_SIZE, img.getHeight());

            for (int row = 0; row < TILE_SIZE; row++) {
                for (int col = 0; col < TILE_SIZE; col++) {
                    int rgb = img.getRGB(col, row);
                    int red = (rgb >> 16) & 0xFF;
                    int green = (rgb >> 8) & 0xFF;
                    int blue = rgb & 0xFF;
                    int decoded = HillshadeGrid.decodeTerrarium(red, green, blue);
                    if (decoded > maxDecoded) maxDecoded = decoded;
                }
            }
        }
        assertTrue(maxDecoded > 50,
                "At least one tile should contain meaningful elevation, got max=" + maxDecoded);
    }

    private static void collectPngs(File dir, List<File> target) {
        File[] kids = dir.listFiles();
        if (kids == null) {
            return;
        }
        for (File f : kids) {
            if (f.isFile() && f.getName().endsWith(".png")) {
                target.add(f);
            } else if (f.isDirectory()) {
                collectPngs(f, target);
            }
        }
    }

    @Test
    public void testTileRowsUseMercatorSpacing() throws Exception {
        GeometryFactory gf = new GeometryFactory();
        Polygon poly = gf.createPolygon(new Coordinate[]{
            new Coordinate(40, 40), new Coordinate(50, 40),
            new Coordinate(50, 50), new Coordinate(40, 50),
            new Coordinate(40, 40)
        });

        HillshadeGrid grid = new HillshadeGrid(
            200, 200,
            -180, 180, -85.0511287798066, 85.0511287798066,
            List.of(poly), 255, 1.0,
            List.of(), 0, 0
        );

        File tmpDir = File.createTempFile("hillshade_mercator_rows", "");
        tmpDir.delete();
        tmpDir.mkdirs();
        grid.writeDemTiles(tmpDir, "mercator", 1, TILE_SIZE);

        File tile = new File(tmpDir, "hillshade-mercator/1/1/0.png");
        assertTrue(tile.exists(), "z1 tile containing lon=45,lat=45 should exist");
        BufferedImage img = ImageIO.read(tile);
        assertNotNull(img);

        int col = (int) Math.floor((45.0 + 180.0) / 360.0 * 2 * TILE_SIZE) % TILE_SIZE;

        // Web Mercator position of lat 45 in the northern z1 tile.
        double latRad = Math.toRadians(45);
        double globalY = (1.0 - Math.log(Math.tan(latRad) + 1.0 / Math.cos(latRad)) / Math.PI) / 2.0 * 2.0;
        int mercatorRow = (int) Math.round(globalY * TILE_SIZE - 0.5);

        // Latitude 45 is at ~row 184 in this tile. A linear-latitude mapping would
        // put it near row 120, which is the bug this test guards against.
        assertTrue(decode(img, col, mercatorRow) > 50,
            "Terrain should be at the Mercator row " + mercatorRow);
        assertTrue(decode(img, col, 120) < 10,
            "Terrain must not be shifted to the linear-latitude row");
    }

    private static int decode(BufferedImage img, int col, int row) {
        int rgb = img.getRGB(col, row);
        return HillshadeGrid.decodeTerrarium(
            (rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF);
    }

    @Test
    public void testMaxZoomOccupancyBitmap() throws Exception {
        GeometryFactory gf = new GeometryFactory();
        // Northwest z1 quadrant only: longitude < 0, latitude > 0.
        Polygon poly = gf.createPolygon(new Coordinate[]{
            new Coordinate(-20, 10), new Coordinate(-10, 10),
            new Coordinate(-10, 20), new Coordinate(-20, 20),
            new Coordinate(-20, 10)
        });

        HillshadeGrid grid = new HillshadeGrid(
            200, 200,
            -40, 40, -40, 40,
            List.of(poly), 255, 1.0,
            List.of(), 0, 0
        );

        File tmpDir = File.createTempFile("hillshade_occupancy", "");
        tmpDir.delete();
        tmpDir.mkdirs();
        var index = grid.writeDemTilesToDirectory(
            tmpDir, 1, TILE_SIZE, HillshadeGrid.TileConfig.NONE);

        assertEquals(1, index.maxZoom());
        assertEquals(1, index.occupancy().length);
        // Index is y * 2 + x: only (0,0), the NW tile, is non-empty.
        assertEquals(0b0001, index.occupancy()[0] & 0b1111);
    }

    @Test
    public void testLowerZoomIsAveragedFromMaxZoomChildren() throws Exception {
        GeometryFactory gf = new GeometryFactory();
        Polygon poly = gf.createPolygon(new Coordinate[]{
            new Coordinate(-20, -20), new Coordinate(20, -20),
            new Coordinate(20, 20), new Coordinate(-20, 20),
            new Coordinate(-20, -20)
        });

        HillshadeGrid grid = new HillshadeGrid(
            400, 400,
            -40, 40, -40, 40,
            List.of(poly), 255, 1.0,
            List.of(), 0, 0
        );

        File tmpDir = File.createTempFile("hillshade_pyramid", "");
        tmpDir.delete();
        tmpDir.mkdirs();
        grid.writeDemTiles(tmpDir, "pyramid", 1, TILE_SIZE);

        BufferedImage parent = ImageIO.read(new File(tmpDir, "hillshade-pyramid/0/0/0.png"));
        BufferedImage child = ImageIO.read(new File(tmpDir, "hillshade-pyramid/1/0/0.png"));
        assertNotNull(parent);
        assertNotNull(child);

        // z0 pixel (64,64) is the 2x2 average of z1/NW pixels (128..129,128..129).
        int expected = Math.round((
                decode(child, 128, 128) + decode(child, 129, 128)
                + decode(child, 128, 129) + decode(child, 129, 129)) / 4.0f);
        int actual = decode(parent, 64, 64);
        assertEquals(expected, actual, 1);
    }

    @Test
    public void testLocationPeakIsRenderedAtMaxZoom() throws Exception {
        HillshadeGrid grid = new HillshadeGrid(
            200, 200,
            -1, 1, -1, 1,
            List.of(), 255, 1.0,
            List.of(), 0, 0
        );

        var config = new HillshadeGrid.TileConfig(
            List.of(new HillshadeGrid.LocationPeak(new Coordinate(0.2, 0.2), 10000, 2.0)),
            List.of(), 0, 0, 0, 0, 0, 0);

        File tmpDir = File.createTempFile("hillshade_peak", "");
        tmpDir.delete();
        tmpDir.mkdirs();
        grid.writeDemTilesToDirectory(tmpDir, 8, 256, config);

        File peakTile = new File(tmpDir, "8/128/127.png");
        assertTrue(peakTile.exists(), "Max-zoom tile containing the peak should exist");
        BufferedImage img = ImageIO.read(peakTile);
        assertNotNull(img);

        int max = 0;
        int aboveOneKm = 0;
        for (int row = 0; row < 256; row++) {
            for (int col = 0; col < 256; col++) {
                int elevation = decode(img, col, row);
                if (elevation > max) {
                    max = elevation;
                }
                if (elevation > 1000) {
                    aboveOneKm++;
                }
            }
        }

        assertTrue(max > 9000, "Location peak should reach ~10 km, got " + max);
        assertTrue(aboveOneKm > 0 && aboveOneKm < 200,
            "Peak should be a small ~4 km-wide feature, got " + aboveOneKm + " pixels above 1 km");
    }

    @Test
    public void testMultiZoomConsistency() throws Exception {
        GeometryFactory gf = new GeometryFactory();
        // Polygon -5,-5 to 5,5 inside bounds -20,20 -20,20
        Polygon poly = gf.createPolygon(new Coordinate[]{
            new Coordinate(-5, -5),
            new Coordinate(5, -5),
            new Coordinate(5, 5),
            new Coordinate(-5, 5),
            new Coordinate(-5, -5)
        });

        HillshadeGrid grid = new HillshadeGrid(
            400, 400,
            -20, 20, -20, 20,
            List.of(poly), 255, 1.0,
            List.of(), 0, 0
        );

        File tmpDir = File.createTempFile("hillshade_tiles_multi", "");
        tmpDir.delete();
        tmpDir.mkdirs();

        // Generate tiles for zoom 2 and zoom 3
        grid.writeDemTiles(tmpDir, "multi2", 2, TILE_SIZE);
        grid.writeDemTiles(tmpDir, "multi3", 3, TILE_SIZE);

        // Pick a geographic point well inside the polygon: (1, 1)
        double testLon = 1.0;
        double testLat = 1.0;

        int elev2 = readElevationAtPoint(tmpDir, "multi2", 2, testLon, testLat);
        int elev3 = readElevationAtPoint(tmpDir, "multi3", 3, testLon, testLat);

        assertTrue(elev2 > 10, "Zoom 2 elevation at (1,1) should be positive, got " + elev2);
        assertTrue(elev3 > 10, "Zoom 3 elevation at (1,1) should be positive, got " + elev3);
        // Same underlying DEM sampled at same geo point → values should match within reasonable
        // tolerance because different zooms sample slightly different pixel centers and apply
        // bilinear interpolation.
        assertEquals(elev2, elev3, 15,
                "Elevation at (1,1) should be consistent across zooms; z2=" + elev2 + " z3=" + elev3);
    }

    // Helper: from the tile pyramid written by writeDemTiles, read the terrarium-encoded
    // elevation at a precise lat/lon using the same XYZ math used by HillshadeGrid.
    private int readElevationAtPoint(File tmpDir, String layer, int zoom, double lon, double lat)
            throws Exception {

        // Tile indices
        int n = 1 << zoom;
        double latRad = Math.toRadians(lat);
        int tx = (int) Math.floor(((lon + 180.0) / 360.0) * n);
        int ty = (int) Math.floor(
                (1.0 - Math.log(Math.tan(latRad) + 1.0 / Math.cos(latRad)) / Math.PI) / 2.0 * n);

        File tileFile = new File(tmpDir, "hillshade-" + layer + "/" + zoom + "/" + tx + "/" + ty + ".png");
        assertTrue(tileFile.exists(), "Tile file should exist: " + tileFile.getAbsolutePath());

        BufferedImage img = ImageIO.read(tileFile);
        assertNotNull(img);

        double west = tx / (double) n * 360.0 - 180.0;
        double east = (tx + 1) / (double) n * 360.0 - 180.0;
        double globalY = (1.0 - Math.log(Math.tan(latRad) + 1.0 / Math.cos(latRad)) / Math.PI) / 2.0 * n;

        double px = ((lon - west) / (east - west)) * TILE_SIZE - 0.5;
        double py = (globalY - ty) * TILE_SIZE - 0.5;

        int col = (int) Math.round(px);
        int row = (int) Math.round(py);
        col = Math.max(0, Math.min(TILE_SIZE - 1, col));
        row = Math.max(0, Math.min(TILE_SIZE - 1, row));

        int rgb = img.getRGB(col, row);
        int red = (rgb >> 16) & 0xFF;
        int green = (rgb >> 8) & 0xFF;
        int blue = rgb & 0xFF;
        return HillshadeGrid.decodeTerrarium(red, green, blue);
    }

}
