package dev.zylinderscan;

import java.util.Arrays;

public final class ScanPixelsTest {
    public static void main(String[] args) {
        assert ScanPixels.diameter("") == null;
        assert ScanPixels.diameter("9,2") == 9.2;
        assert ScanPixels.diameter(" 8.5 ") == 8.5;
        for (String value : new String[]{"0", "-1", "NaN", "9,2.1"}) {
            try {
                ScanPixels.diameter(value);
                throw new AssertionError(value);
            } catch (IllegalArgumentException expected) {
            }
        }

        // Two bytes per pixel, rows padded to a stride of 5, data starting at offset 1.
        byte[] wide = new byte[8];
        ScanPixels.copyPlane(new byte[]{99, 1, 2, 3, 4, 99, 5, 6, 7, 8}, 1, 5, 2, 2, 2, 2, wide, 0, 2);
        assert Arrays.equals(wide, new byte[]{1, 2, 3, 4, 5, 6, 7, 8});

        // Y plane with row padding (stride 3 for width 2) is packed tightly.
        byte[] y = new byte[4];
        ScanPixels.copyPlane(new byte[]{1, 2, 99, 3, 4}, 0, 3, 1, 2, 2, 1, y, 0, 1);
        assert Arrays.equals(y, new byte[]{1, 2, 3, 4});

        // Interleaved chroma (pixel stride 2) into NV21 order.
        byte[] nv21 = new byte[8];
        ScanPixels.copyPlane(new byte[]{1, 0, 2, 0, 3, 0, 4}, 0, 4, 2, 2, 2, 1, nv21, 0, 2);
        ScanPixels.copyPlane(new byte[]{5, 6, 7, 8}, 0, 2, 1, 2, 2, 1, nv21, 1, 2);
        assert Arrays.equals(nv21, new byte[]{1, 5, 2, 6, 3, 7, 4, 8});
        System.out.println("Diameter and pixel plane checks passed.");
    }
}
