package dev.zylinderscan;

final class ScanPixels {
    static Double diameter(String text) {
        String value = text.trim().replace(',', '.');
        if (value.isEmpty()) return null;
        if (!value.matches("(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)")) {
            throw new IllegalArgumentException();
        }
        double mm = Double.parseDouble(value);
        if (!Double.isFinite(mm) || mm <= 0) throw new IllegalArgumentException();
        return mm;
    }

    /** Array version of copyPlane for planes already copied off the camera image; start is the first byte. */
    static void copyPlane(byte[] source, int start, int rowStride, int pixelStride, int width,
            int height, int bytesPerPixel, byte[] output, int offset, int outputStride) {
        for (int y = 0; y < height; y++) {
            int row = start + y * rowStride;
            if (pixelStride == bytesPerPixel && outputStride == bytesPerPixel) {
                int rowBytes = width * bytesPerPixel;
                System.arraycopy(source, row, output, offset, rowBytes);
                offset += rowBytes;
                continue;
            }
            for (int x = 0; x < width; x++, offset += outputStride) {
                int pixel = row + x * pixelStride;
                for (int b = 0; b < bytesPerPixel; b++) output[offset + b] = source[pixel + b];
            }
        }
    }
}
