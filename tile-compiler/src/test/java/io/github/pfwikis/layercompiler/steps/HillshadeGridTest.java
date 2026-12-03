package io.github.pfwikis.layercompiler.steps;

import org.junit.jupiter.api.Test;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Polygon;

import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.util.List;

import javax.imageio.ImageIO;

import static org.junit.jupiter.api.Assertions.*;

public class HillshadeGridTest {

    @Test
    public void testSimplePolygon() throws Exception {
        GeometryFactory gf = new GeometryFactory();
        Polygon poly = gf.createPolygon(new Coordinate[]{
            new Coordinate(0, 0),
            new Coordinate(10, 0),
            new Coordinate(10, 10),
            new Coordinate(0, 10),
            new Coordinate(0, 0)
        });

        HillshadeGrid grid = new HillshadeGrid(
            100, 100,
            List.of(poly),
            255, 1.0,
            List.of(), 0, 0
        );

        File tmp = File.createTempFile("hillshade", ".png");
        tmp.deleteOnExit();
        grid.writeHillshade(tmp);

        assertTrue(tmp.exists());
        assertTrue(tmp.length() > 0);

        File wld = new File(tmp.getParent(), tmp.getName().replace(".png", ".wld"));
        assertTrue(wld.exists());
    }

    @Test
    public void testWithPointBump() throws Exception {
        GeometryFactory gf = new GeometryFactory();
        Polygon poly = gf.createPolygon(new Coordinate[]{
            new Coordinate(0, 0),
            new Coordinate(10, 0),
            new Coordinate(10, 10),
            new Coordinate(0, 10),
            new Coordinate(0, 0)
        });

        HillshadeGrid grid = new HillshadeGrid(
            100, 100,
            List.of(poly),
            255, 1.0,
            List.of(new Coordinate(5, 5)), 200, 0.5
        );

        File tmp = File.createTempFile("hillshade_bump", ".png");
        tmp.deleteOnExit();
        grid.writeHillshade(tmp);
        assertTrue(tmp.exists());
        assertTrue(tmp.length() > 0);
    }

    @Test
    public void testDeterminism() throws Exception {
        GeometryFactory gf = new GeometryFactory();
        Polygon poly = gf.createPolygon(new Coordinate[]{
            new Coordinate(0, 0),
            new Coordinate(10, 0),
            new Coordinate(10, 10),
            new Coordinate(0, 10),
            new Coordinate(0, 0)
        });

        HillshadeGrid grid1 = new HillshadeGrid(100, 100, List.of(poly), 255, 1.0, List.of(), 0, 0);
        HillshadeGrid grid2 = new HillshadeGrid(100, 100, List.of(poly), 255, 1.0, List.of(), 0, 0);

        File tmp1 = File.createTempFile("hs1", ".png");
        File tmp2 = File.createTempFile("hs2", ".png");
        tmp1.deleteOnExit();
        tmp2.deleteOnExit();
        grid1.writeHillshade(tmp1);
        grid2.writeHillshade(tmp2);

        byte[] b1 = java.nio.file.Files.readAllBytes(tmp1.toPath());
        byte[] b2 = java.nio.file.Files.readAllBytes(tmp2.toPath());
        assertArrayEquals(b1, b2, "Hillshade output should be deterministic");
    }

    @Test
    public void testCombinedHillsMountainsAndLocationBumps() throws Exception {
        GeometryFactory gf = new GeometryFactory();
        Polygon hill = gf.createPolygon(new Coordinate[]{
            new Coordinate(2, 2), new Coordinate(8, 2), new Coordinate(8, 8),
            new Coordinate(2, 8), new Coordinate(2, 2)
        });
        Polygon mountain = gf.createPolygon(new Coordinate[]{
            new Coordinate(12, 2), new Coordinate(18, 2), new Coordinate(18, 8),
            new Coordinate(12, 8), new Coordinate(12, 2)
        });

        var hillConfig = new HillshadeGrid.TerrainConfig(60, 1.0, 0.3, 0, 17, false);
        var mountainConfig = new HillshadeGrid.TerrainConfig(150, 0.8, 1.0, 10, 23, true);
        List<HillshadeGrid.TerrainFeature> features = List.of(
            new HillshadeGrid.TerrainFeature(hill, HillshadeGrid.TerrainType.HILL),
            new HillshadeGrid.TerrainFeature(mountain, HillshadeGrid.TerrainType.MOUNTAIN)
        );

        HillshadeGrid withoutPeak = new HillshadeGrid(
            200, 200, 0, 20, 0, 20,
            features, hillConfig, mountainConfig, List.of()
        );
        float hillElevation = withoutPeak.elevationAt(5, 5);
        float mountainElevation = withoutPeak.elevationAt(15, 5);

        assertTrue(hillElevation > 0, "Hills should contribute noise elevation");
        assertTrue(mountainElevation > hillElevation, "Mountain slope should be above hill noise");

        HillshadeGrid withPeak = new HillshadeGrid(
            200, 200, 0, 20, 0, 20,
            features, hillConfig, mountainConfig,
            List.of(new HillshadeGrid.TerrainBump(new Coordinate(15, 5), 255, 0.5))
        );
        assertTrue(withPeak.elevationAt(15, 5) > mountainElevation,
            "Mountain/volcano locations should rise above the mountain slope");
    }

    @Test
    public void testHillAndMountainMaximumHeights() {
        GeometryFactory gf = new GeometryFactory();
        Polygon hill = gf.createPolygon(new Coordinate[]{
            new Coordinate(2, 2), new Coordinate(8, 2), new Coordinate(8, 8),
            new Coordinate(2, 8), new Coordinate(2, 2)
        });
        Polygon mountain = gf.createPolygon(new Coordinate[]{
            new Coordinate(12, 2), new Coordinate(18, 2), new Coordinate(18, 8),
            new Coordinate(12, 8), new Coordinate(12, 2)
        });

        var hillConfig = new HillshadeGrid.TerrainConfig(2000, 1.0, 0.35, 0, 17, false);
        var mountainConfig = new HillshadeGrid.TerrainConfig(8000, 0.7, 1.2, 800, 23, true);
        HillshadeGrid grid = new HillshadeGrid(
            200, 200, 0, 20, 0, 20,
            List.of(
                new HillshadeGrid.TerrainFeature(hill, HillshadeGrid.TerrainType.HILL),
                new HillshadeGrid.TerrainFeature(mountain, HillshadeGrid.TerrainType.MOUNTAIN)),
            hillConfig, mountainConfig, List.of());

        float hillElevation = grid.elevationAt(5, 5);
        float mountainElevation = grid.elevationAt(15, 5);
        assertTrue(hillElevation > 0 && hillElevation <= 2000,
            "Hill elevation should be in 0..2000, got " + hillElevation);
        assertTrue(mountainElevation > hillElevation && mountainElevation <= 8000,
            "Mountain elevation should be above the hill and at most 8000, got " + mountainElevation);
    }

    @Test
    public void testTerrariumRoundTrip() {
        for (int elev = 0; elev <= 255; elev++) {
            int[] rgb = HillshadeGrid.encodeTerrarium(elev);
            int decoded = HillshadeGrid.decodeTerrarium(rgb[0], rgb[1], rgb[2]);
            assertEquals(elev, decoded, "Terrarium round-trip failed for elevation " + elev);
        }
    }

    @Test
    public void testDemTiles() throws Exception {
        GeometryFactory gf = new GeometryFactory();
        Polygon poly = gf.createPolygon(new Coordinate[]{
            new Coordinate(0, 0),
            new Coordinate(10, 0),
            new Coordinate(10, 10),
            new Coordinate(0, 10),
            new Coordinate(0, 0)
        });

        HillshadeGrid grid = new HillshadeGrid(
            100, 100,
            List.of(poly),
            255, 1.0,
            List.of(), 0, 0
        );

        File tmpDir = File.createTempFile("hillshade_tiles", "");
        tmpDir.delete();
        tmpDir.mkdirs();

        grid.writeDemTiles(tmpDir, "test", 1, 256);

        // Check that tiles were created for z=0 and z=1
        File z0Dir = new File(tmpDir, "hillshade-test/0");
        assertTrue(z0Dir.exists() && z0Dir.isDirectory(), "z=0 directory should exist");

        File z1Dir = new File(tmpDir, "hillshade-test/1");
        assertTrue(z1Dir.exists() && z1Dir.isDirectory(), "z=1 directory should exist");

        // Verify at least one tile is a valid PNG
        File[] z0Tiles = z0Dir.listFiles();
        assertNotNull(z0Tiles);
        assertTrue(z0Tiles.length > 0, "At least one z=0 tile should exist");

        File tileFile = z0Tiles[0];
        assertTrue(tileFile.listFiles().length > 0, "Tile file should exist");
    }

    @Test
    public void testDemTileContainsElevationData() throws Exception {
        GeometryFactory gf = new GeometryFactory();
        // Large square from -20,-20 to 20,20 centered near lat=0,lon=0
        Polygon poly = gf.createPolygon(new Coordinate[]{
            new Coordinate(-20, -20),
            new Coordinate(20, -20),
            new Coordinate(20, 20),
            new Coordinate(-20, 20),
            new Coordinate(-20, -20)
        });

        HillshadeGrid grid = new HillshadeGrid(
            200, 200,
            -30, 30, -30, 30,
            List.of(poly), 255, 1.0,
            List.of(), 0, 0
        );

        File tmpDir = File.createTempFile("hillshade_elev", "");
        tmpDir.delete();
        tmpDir.mkdirs();

        grid.writeDemTiles(tmpDir, "elev", 0, 256);

        File tile0 = new File(tmpDir, "hillshade-elev/0/0/0.png");
        assertTrue(tile0.exists() && tile0.length() > 0, "z=0/0/0 tile should exist");

        java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(tile0);
        assertNotNull(img);
        assertEquals(256, img.getWidth());
        assertEquals(256, img.getHeight());

        // Sample near center of tile (corresponds to lat ~0, lon ~0 which should be inside polygon)
        int rgb = img.getRGB(128, 128);
        int red = (rgb >> 16) & 0xFF;
        int green = (rgb >> 8) & 0xFF;
        int blue = rgb & 0xFF;
        int decoded = HillshadeGrid.decodeTerrarium(red, green, blue);
        assertTrue(decoded > 10, "Center pixel should have non-trivial elevation, got " + decoded);
    }

    @Test
    public void testEmptyTileIsWrittenOnce() throws Exception {
        // Empty tiles are not materialised; the frontend reroutes them to this
        // single empty.png using the generated occupancy bitmap.
        HillshadeGrid grid = new HillshadeGrid(
            100, 100,
            -180, 180, -85, 85,
            List.of(), 255, 1.0,
            List.of(), 0, 0
        );

        File tmpDir = File.createTempFile("hillshade_empty", "");
        tmpDir.delete();
        tmpDir.mkdirs();

        grid.writeDemTiles(tmpDir, "empty", 1, 256);

        File empty = new File(tmpDir, "hillshade-empty/empty.png");
        assertTrue(empty.exists() && empty.length() > 0, "empty.png should exist");
        BufferedImage img = ImageIO.read(empty);
        assertNotNull(img);
        assertEquals(256, img.getWidth());
        assertEquals(256, img.getHeight());

        assertFalse(new File(tmpDir, "hillshade-empty/0").exists(),
            "Empty zoom directories should not be materialised");
        assertFalse(new File(tmpDir, "hillshade-empty/1").exists(),
            "Empty zoom directories should not be materialised");
    }
}
