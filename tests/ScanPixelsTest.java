package dev.zylinderscan;

import java.nio.ByteBuffer;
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

        byte[] depth = new byte[8];
        ByteBuffer padded = ByteBuffer.wrap(new byte[]{99, 1, 2, 3, 4, 99, 5, 6, 7, 8});
        padded.position(1);
        ScanPixels.copyPlane(padded, 5, 2, 2, 2, 2, depth, 0, 2);
        assert Arrays.equals(depth, new byte[]{1, 2, 3, 4, 5, 6, 7, 8});

        byte[] nv21 = new byte[8];
        ScanPixels.copyPlane(ByteBuffer.wrap(new byte[]{1, 0, 2, 0, 3, 0, 4}),
                4, 2, 2, 2, 1, nv21, 0, 2);
        ScanPixels.copyPlane(ByteBuffer.wrap(new byte[]{5, 6, 7, 8}),
                2, 1, 2, 2, 1, nv21, 1, 2);
        assert Arrays.equals(nv21, new byte[]{1, 5, 2, 6, 3, 7, 4, 8});
        System.out.println("Diameter and pixel plane checks passed.");
    }
}
