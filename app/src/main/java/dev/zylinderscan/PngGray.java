package dev.zylinderscan;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * Lossless 8-bit grayscale PNG (colour type 0) for the analyzer input of each frame. Every row uses the
 * Paeth filter and the data is Huffman-coded without match search (Deflater.HUFFMAN_ONLY): on camera frames
 * LZ77 matching gains almost nothing, Paeth instead of Sub saves about 29 % (real scan, 42 frames: 23.9 MB with
 * Sub/BEST_SPEED, 17.1 MB with Paeth/HUFFMAN_ONLY at the same encode time). Written as IDAT chunks of up to
 * 64 KiB. One instance per thread; the buffers and the Deflater are reused, end() releases the Deflater.
 */
final class PngGray {
    private static final byte[] SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
    private static final byte FILTER_PAETH = 4;

    private final Deflater deflater = new Deflater(Deflater.BEST_SPEED);
    {
        deflater.setStrategy(Deflater.HUFFMAN_ONLY);
    }
    private final CRC32 crc = new CRC32();
    private final byte[] chunk = new byte[64 * 1024];
    private final byte[] word = new byte[4];
    private byte[] row = new byte[0];
    private int filled;

    /** Writes width x height pixels from pixels[offset], rows rowStride bytes apart. */
    void write(byte[] pixels, int offset, int rowStride, int width, int height, OutputStream out)
            throws IOException {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("Empty image");
        if (rowStride < width || offset < 0
                || offset + (long) (height - 1) * rowStride + width > pixels.length) {
            throw new IllegalArgumentException("Image outside the buffer");
        }
        out.write(SIGNATURE);
        byte[] header = new byte[13];
        putInt(header, 0, width);
        putInt(header, 4, height);
        header[8] = 8; // bit depth; colour type 0 (gray), deflate, adaptive filtering, no interlace
        writeChunk(out, "IHDR", header, header.length);

        deflater.reset();
        filled = 0;
        if (row.length != width + 1) row = new byte[width + 1];
        row[0] = FILTER_PAETH;
        for (int y = 0; y < height; y++) {
            int start = offset + y * rowStride;
            if (y == 0) {
                // No row above (zeros): Paeth predicts from the left neighbour.
                row[1] = pixels[start];
                for (int x = 1; x < width; x++) row[x + 1] = (byte) (pixels[start + x] - pixels[start + x - 1]);
            } else {
                int above = start - rowStride;
                // First column: left and upper left are zero, Paeth predicts from above.
                row[1] = (byte) (pixels[start] - pixels[above]);
                for (int x = 1; x < width; x++) {
                    int a = pixels[start + x - 1] & 0xFF, b = pixels[above + x] & 0xFF, c = pixels[above + x - 1] & 0xFF;
                    int p = a + b - c, pa = Math.abs(p - a), pb = Math.abs(p - b), pc = Math.abs(p - c);
                    int predicted = pa <= pb && pa <= pc ? a : pb <= pc ? b : c;
                    row[x + 1] = (byte) (pixels[start + x] - predicted);
                }
            }
            deflater.setInput(row, 0, row.length);
            while (!deflater.needsInput()) deflate(out);
        }
        deflater.finish();
        while (!deflater.finished()) deflate(out);
        if (filled > 0) writeChunk(out, "IDAT", chunk, filled);
        writeChunk(out, "IEND", chunk, 0);
    }

    void end() {
        deflater.end();
    }

    private void deflate(OutputStream out) throws IOException {
        filled += deflater.deflate(chunk, filled, chunk.length - filled);
        if (filled == chunk.length) {
            writeChunk(out, "IDAT", chunk, filled);
            filled = 0;
        }
    }

    private void writeChunk(OutputStream out, String type, byte[] data, int length) throws IOException {
        byte[] name = type.getBytes(StandardCharsets.US_ASCII);
        putInt(word, 0, length);
        out.write(word);
        out.write(name);
        out.write(data, 0, length);
        crc.reset();
        crc.update(name);
        crc.update(data, 0, length);
        putInt(word, 0, (int) crc.getValue());
        out.write(word);
    }

    private static void putInt(byte[] target, int at, int value) {
        target[at] = (byte) (value >>> 24);
        target[at + 1] = (byte) (value >>> 16);
        target[at + 2] = (byte) (value >>> 8);
        target[at + 3] = (byte) value;
    }
}
