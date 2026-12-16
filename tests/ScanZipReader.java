package dev.zylinderscan;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.imageio.ImageIO;

/**
 * Loads an app scan ZIP (see README): scan.json plus frames/<n>/frame.json and the pixels of each frame.
 * frames/<n>/gray.png (since 0.2-b4) is the exact analyzer input; since 0.2-b12 it is the only image per frame.
 * frames/<n>/color.jpg (up to 0.2-b11) is read only when gray.png is missing (scans before 0.2-b4). Depth files are ignored. "gravity_up_in_anchor" is optional; without it ScanFrame.up is null.
 */
final class ScanZipReader {
    private static final Pattern FRAME_ENTRY = Pattern.compile("frames/(\\d+)/(color\\.jpg|frame\\.json|gray\\.png)");

    /**
     * screwDiameterMm is null when scan.json has no value. tapFrame (index -1) and screwTap (scan.json screw_tap) are
     * null for scans before 0.2-b12 or without a tap frame: the frame the user tapped the screw in, before the recording.
     */
    record Scan(List<ScanFrame> frames, Double screwDiameterMm, String device, boolean complete, List<String> warnings,
            ScanFrame tapFrame, Map<String, Object> screwTap) {}

    private ScanZipReader() {}

    static Scan read(Path zipPath) throws IOException {
        List<String> warnings = new ArrayList<>();
        try (ZipFile zip = new ZipFile(zipPath.toFile())) {
            Map<String, Object> scan = null;
            TreeMap<Integer, ZipEntry[]> byFrame = new TreeMap<>();
            ZipEntry tapMeta = zip.getEntry("tap/frame.json"), tapGray = zip.getEntry("tap/gray.png");
            for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                ZipEntry entry = e.nextElement();
                if (entry.getName().equals("scan.json")) {
                    scan = object(Json.parse(text(zip, entry)), "scan.json");
                    continue;
                }
                Matcher m = FRAME_ENTRY.matcher(entry.getName());
                if (!m.matches()) continue;
                ZipEntry[] pair = byFrame.computeIfAbsent(Integer.parseInt(m.group(1)), k -> new ZipEntry[3]);
                pair[switch (m.group(2)) {
                    case "color.jpg" -> 0;
                    case "frame.json" -> 1;
                    default -> 2;
                }] = entry;
            }
            Double diameter = null;
            String device = null;
            boolean complete = false;
            if (scan == null) {
                warnings.add("scan.json fehlt");
            } else {
                if (scan.get("screw_head_diameter_mm") instanceof Number d) diameter = d.doubleValue();
                if (scan.get("device") instanceof String s) device = s;
                complete = Boolean.TRUE.equals(scan.get("complete"));
            }
            List<ScanFrame> frames = new ArrayList<>();
            for (Map.Entry<Integer, ZipEntry[]> f : byFrame.entrySet()) {
                ZipEntry[] pair = f.getValue();
                if ((pair[0] == null && pair[2] == null) || pair[1] == null) {
                    warnings.add("Bild " + f.getKey() + " unvollständig, übersprungen");
                    continue;
                }
                frames.add(frame(f.getKey(), object(Json.parse(text(zip, pair[1])), pair[1].getName()),
                        zip, pair[2] != null ? pair[2] : pair[0], warnings));
            }
            ScanFrame tapFrame = null;
            Map<String, Object> screwTap = null;
            if (scan != null && scan.get("screw_tap") instanceof Map<?, ?> m) screwTap = object(m, "screw_tap");
            if (tapMeta != null && tapGray != null) {
                tapFrame = frame(-1, object(Json.parse(text(zip, tapMeta)), tapMeta.getName()), zip, tapGray, warnings);
            }
            return new Scan(frames, diameter, device, complete, warnings, tapFrame, screwTap);
        }
    }

    private static ScanFrame frame(int index, Map<String, Object> meta, ZipFile zip, ZipEntry color,
            List<String> warnings) throws IOException {
        BufferedImage image;
        try (InputStream in = zip.getInputStream(color)) {
            image = ImageIO.read(in);
        }
        if (image == null) throw new IOException(color.getName() + ": Bild nicht lesbar");
        int w = image.getWidth(), h = image.getHeight();
        int metaW = (int) number(meta, "width"), metaH = (int) number(meta, "height");
        if (metaW != w || metaH != h) {
            warnings.add(color.getName() + ": Bildgröße " + w + "x" + h + " statt " + metaW + "x" + metaH);
        }
        double[] focal = vector(meta, "focal_length_px", 2);
        double[] principal = vector(meta, "principal_point_px", 2);
        double[] t = vector(meta, "camera_to_anchor_translation_m", 3);
        double[] q = vector(meta, "camera_to_anchor_rotation_xyzw", 4);
        double[] up = meta.get("gravity_up_in_anchor") instanceof List<?> ? vector(meta, "gravity_up_in_anchor", 3) : null;
        Object ts = meta.get("frame_timestamp_ns");
        long timestamp = ts instanceof String s && s.matches("-?\\d+") ? Long.parseLong(s)
                : ts == null ? 0 : (long) number(meta, "frame_timestamp_ns");
        return new ScanFrame(index, timestamp, w, h, luminance(image), focal[0], focal[1], principal[0], principal[1],
                ScanFrame.rotationFromQuaternion(q), t, up);
    }

    /** Luma (BT.601, full range as in JFIF) of a decoded JPEG. */
    static byte[] luminance(BufferedImage image) {
        int w = image.getWidth(), h = image.getHeight();
        byte[] out = new byte[w * h];
        if (image.getType() == BufferedImage.TYPE_BYTE_GRAY) {
            image.getRaster().getDataElements(0, 0, w, h, out);
            return out;
        }
        if (image.getType() == BufferedImage.TYPE_3BYTE_BGR
                && image.getRaster().getDataBuffer() instanceof DataBufferByte buffer
                && buffer.getData().length == 3 * w * h) {
            byte[] bgr = buffer.getData();
            for (int i = 0; i < out.length; i++) {
                int b = bgr[3 * i] & 0xff, g = bgr[3 * i + 1] & 0xff, r = bgr[3 * i + 2] & 0xff;
                out[i] = (byte) ((299 * r + 587 * g + 114 * b + 500) / 1000);
            }
            return out;
        }
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            image.getRGB(0, y, w, 1, row, 0, w);
            for (int x = 0; x < w; x++) {
                int p = row[x], r = (p >> 16) & 0xff, g = (p >> 8) & 0xff, b = p & 0xff;
                out[y * w + x] = (byte) ((299 * r + 587 * g + 114 * b + 500) / 1000);
            }
        }
        return out;
    }

    private static String text(ZipFile zip, ZipEntry entry) throws IOException {
        try (InputStream in = zip.getInputStream(entry)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value, String what) throws IOException {
        if (value instanceof Map<?, ?> m) return (Map<String, Object>) m;
        throw new IOException(what + ": JSON-Objekt erwartet");
    }

    /** Number or numeric string (timestamps are stored as strings). */
    private static double number(Map<String, Object> o, String key) throws IOException {
        Object v = o.get(key);
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s) {
            try {
                return s.matches("-?\\d+") ? Long.parseLong(s) : Double.parseDouble(s);
            } catch (NumberFormatException e) {
                throw new IOException(key + ": keine Zahl: " + s);
            }
        }
        throw new IOException(key + " fehlt");
    }

    private static double[] vector(Map<String, Object> o, String key, int n) throws IOException {
        if (!(o.get(key) instanceof List<?> list) || list.size() != n) throw new IOException(key + ": " + n + " Zahlen erwartet");
        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            if (!(list.get(i) instanceof Number v)) throw new IOException(key + ": keine Zahl");
            out[i] = v.doubleValue();
        }
        return out;
    }

    /** Minimal JSON parser: objects -> LinkedHashMap, arrays -> ArrayList, numbers -> Double. */
    static final class Json {
        private final String s;
        private int i;

        private Json(String s) { this.s = s; }

        static Object parse(String text) throws IOException {
            Json p = new Json(text);
            Object v = p.value();
            p.ws();
            if (p.i != p.s.length()) throw p.error("Zeichen nach dem Ende");
            return v;
        }

        private IOException error(String what) {
            return new IOException("JSON: " + what + " an Position " + i);
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        private Object value() throws IOException {
            ws();
            if (i >= s.length()) throw error("unerwartetes Ende");
            char c = s.charAt(i);
            if (c == '{') return obj();
            if (c == '[') return arr();
            if (c == '"') return str();
            if (s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
            if (s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
            if (s.startsWith("null", i)) { i += 4; return null; }
            int start = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            if (start == i) throw error("unerwartetes Zeichen '" + c + "'");
            try {
                return Double.parseDouble(s.substring(start, i));
            } catch (NumberFormatException e) {
                throw error("ungültige Zahl");
            }
        }

        private Map<String, Object> obj() throws IOException {
            Map<String, Object> m = new LinkedHashMap<>();
            i++;
            ws();
            if (i < s.length() && s.charAt(i) == '}') { i++; return m; }
            while (true) {
                ws();
                if (i >= s.length() || s.charAt(i) != '"') throw error("Schlüssel erwartet");
                String key = str();
                ws();
                if (i >= s.length() || s.charAt(i) != ':') throw error("':' erwartet");
                i++;
                m.put(key, value());
                ws();
                if (i >= s.length()) throw error("unerwartetes Ende");
                char c = s.charAt(i++);
                if (c == '}') return m;
                if (c != ',') throw error("',' oder '}' erwartet");
            }
        }

        private List<Object> arr() throws IOException {
            List<Object> list = new ArrayList<>();
            i++;
            ws();
            if (i < s.length() && s.charAt(i) == ']') { i++; return list; }
            while (true) {
                list.add(value());
                ws();
                if (i >= s.length()) throw error("unerwartetes Ende");
                char c = s.charAt(i++);
                if (c == ']') return list;
                if (c != ',') throw error("',' oder ']' erwartet");
            }
        }

        private String str() throws IOException {
            StringBuilder b = new StringBuilder();
            i++;
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c != '\\') { b.append(c); continue; }
                if (i >= s.length()) break;
                char e = s.charAt(i++);
                switch (e) {
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'u' -> {
                        if (i + 4 > s.length()) throw error("ungültiges \\u");
                        b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                    }
                    default -> b.append(e);
                }
            }
            throw error("Zeichenkette nicht beendet");
        }
    }
}
