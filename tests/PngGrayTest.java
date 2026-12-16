package dev.zylinderscan;

import java.awt.image.BufferedImage;
import java.awt.image.Raster;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Random;
import javax.imageio.ImageIO;

/** Plain-Java check: the gray.png bytes decode (javax.imageio) to exactly the analyzer pixels. */
public final class PngGrayTest {
    public static void main(String[] args) throws Exception {
        PngGray png = new PngGray();
        // Small image with row padding and an offset, like a Y plane inside a bigger buffer.
        check(png, 37, 23, 41, 5, new Random(1), false);
        // Noise does not compress: several IDAT chunks, and the same encoder used again.
        check(png, 640, 480, 640, 0, new Random(2), true);
        // A gradient with a fine pattern: well below the raw pixels. Huffman-only coding (no match search) cannot
        // exploit the pattern's repetition, so the bound is a third; real camera frames reach about 1.6 bit/px
        // (42 frames of a real scan: 23.9 MB Sub/BEST_SPEED -> 17.1 MB Paeth/HUFFMAN_ONLY, pixels identical).
        int size = check(png, 1600, 1200, 1600, 0, null, false);
        if (size > 1600 * 1200 / 3) throw new AssertionError("Gradient compressed poorly: " + size);
        readBack(png);
        png.end();
        System.out.println("PNG checks passed: gradient 1600x1200 -> " + size + " bytes, ZIP frame read from gray.png.");
    }

    /** A ZIP frame with only gray.png (no JPEG): ScanZipReader hands exactly these pixels to the analyzer. */
    private static void readBack(PngGray png) throws Exception {
        int w = 64, h = 48;
        byte[] gray = new byte[w * h];
        new Random(3).nextBytes(gray);
        java.nio.file.Path zipPath = java.nio.file.Files.createTempFile("zs-gray", ".zip");
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                java.nio.file.Files.newOutputStream(zipPath))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("scan.json"));
            zip.write("{\"screw_head_diameter_mm\":9.2,\"complete\":true}".getBytes());
            zip.putNextEntry(new java.util.zip.ZipEntry("frames/0/frame.json"));
            zip.write(("{\"width\":" + w + ",\"height\":" + h + ",\"focal_length_px\":[50,50],"
                    + "\"principal_point_px\":[32,24],\"camera_to_anchor_translation_m\":[0,0,0],"
                    + "\"camera_to_anchor_rotation_xyzw\":[0,0,0,1],\"frame_timestamp_ns\":\"1\"}").getBytes());
            zip.putNextEntry(new java.util.zip.ZipEntry("frames/0/gray.png"));
            png.write(gray, 0, w, w, h, zip);
            zip.closeEntry();
        }
        try {
            ScanZipReader.Scan scan = ScanZipReader.read(zipPath);
            if (scan.frames().size() != 1) throw new AssertionError("Frames " + scan.frames() + " " + scan.warnings());
            if (!java.util.Arrays.equals(scan.frames().get(0).gray, gray)) throw new AssertionError("gray.png pixels");
        } finally {
            java.nio.file.Files.delete(zipPath);
        }
    }

    private static int check(PngGray png, int width, int height, int stride, int offset, Random random,
            boolean noise) throws Exception {
        byte[] pixels = new byte[offset + stride * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < stride; x++) {
                int v = noise ? random.nextInt(256) : random != null ? (x * 7 + y * 3) ^ random.nextInt(4)
                        : (x / 7 + y / 5 + (x * y) % 3);
                pixels[offset + y * stride + x] = (byte) v;
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        png.write(pixels, offset, stride, width, height, out);
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(out.toByteArray()));
        if (image == null) throw new AssertionError("Not decodable");
        if (image.getWidth() != width || image.getHeight() != height) throw new AssertionError("Size");
        if (image.getType() != BufferedImage.TYPE_BYTE_GRAY) throw new AssertionError("Type " + image.getType());
        Raster raster = image.getRaster();
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int expected = pixels[offset + y * stride + x] & 0xFF;
                int actual = raster.getSample(x, y, 0);
                if (actual != expected) {
                    throw new AssertionError("Pixel " + x + "," + y + ": " + actual + " != " + expected);
                }
            }
        }
        return out.size();
    }
}
