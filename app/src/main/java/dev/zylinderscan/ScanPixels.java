package dev.zylinderscan;

import java.nio.ByteBuffer;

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

    static void copyPlane(ByteBuffer source, int rowStride, int pixelStride, int width,
            int height, int bytesPerPixel, byte[] output, int offset, int outputStride) {
        int start = source.position();
        for (int y = 0; y < height; y++) {
            int row = start + y * rowStride;
            if (pixelStride == bytesPerPixel && outputStride == bytesPerPixel) {
                int rowBytes = width * bytesPerPixel;
                source.position(row);
                source.get(output, offset, rowBytes);
                offset += rowBytes;
                continue;
            }
            for (int x = 0; x < width; x++, offset += outputStride) {
                for (int b = 0; b < bytesPerPixel; b++) {
                    output[offset + b] = source.get(row + x * pixelStride + b);
                }
            }
        }
    }
}
