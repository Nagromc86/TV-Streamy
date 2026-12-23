package fr.nagromc86.iptvplayer;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/**
 * A film or episode already downloaded on the phone, sent from its file to a browser or a TV on the Wi-Fi
 * (nothing goes through the provider, so it cannot slow down or cut), with seeking (Range).
 */
final class LocalFile {

    private LocalFile() {}

    static boolean is(String url) {
        return url != null && url.startsWith("file://");
    }

    /** The file behind a "file://…" address (written raw by the downloads; decoded if it came encoded). */
    static File of(String url) {
        if (!is(url)) {
            return null;
        }
        File f = new File(url.substring(7));
        if (!f.isFile()) {
            try {
                File d = new File(URLDecoder.decode(url.substring(7), "UTF-8"));
                if (d.isFile()) {
                    f = d;
                }
            } catch (Exception ignored) {
                // keep the raw path
            }
        }
        return f.isFile() ? f : null;
    }

    /**
     * Answers one request: 200 with the whole file, 206 with the part asked by "Range: bytes=a-b", 416 if outside.
     * extra = more header lines (each ending with \r\n), may be null.
     */
    static void serve(OutputStream o, String url, String range, String mime, String method, String extra) throws IOException {
        File f = of(url);
        String more = extra == null ? "" : extra;
        if (f == null) {
            o.write(("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n" + more + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            o.flush();
            return;
        }
        long size = f.length();
        long from = 0;
        long to = size - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=") && !range.contains(",")) {
            String r = range.substring(6).trim();
            int dash = r.indexOf('-');
            try {
                if (dash == 0) {
                    long n = Long.parseLong(r.substring(1).trim());
                    from = Math.max(0, size - n);
                } else if (dash > 0) {
                    from = Long.parseLong(r.substring(0, dash).trim());
                    String b = r.substring(dash + 1).trim();
                    if (!b.isEmpty()) {
                        to = Math.min(size - 1, Long.parseLong(b));
                    }
                }
                partial = true;
            } catch (NumberFormatException e) {
                partial = false;
                from = 0;
                to = size - 1;
            }
            if (partial && (from >= size || from > to)) {
                o.write(("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + size + "\r\nContent-Length: 0\r\n" + more
                        + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                o.flush();
                return;
            }
        }
        long len = to - from + 1;
        StringBuilder h = new StringBuilder(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        h.append("Content-Type: ").append(mime == null || mime.isEmpty() ? "video/mp4" : mime).append("\r\n");
        h.append("Content-Length: ").append(len).append("\r\n");
        if (partial) {
            h.append("Content-Range: bytes ").append(from).append('-').append(to).append('/').append(size).append("\r\n");
        }
        h.append("Accept-Ranges: bytes\r\n").append(more).append("Connection: close\r\n\r\n");
        o.write(h.toString().getBytes(StandardCharsets.US_ASCII));
        if ("HEAD".equals(method)) {
            o.flush();
            return;
        }
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(from);
            byte[] buf = new byte[256 * 1024];
            long left = len;
            while (left > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (n <= 0) {
                    break;
                }
                o.write(buf, 0, n);
                left -= n;
            }
            o.flush();
        }
    }
}
