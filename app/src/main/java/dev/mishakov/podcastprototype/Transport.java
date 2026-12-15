// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/** Only feed reads and the current, user-selected audio use the network. */
final class Transport {
    interface Connector { HttpURLConnection connect(URL url) throws IOException; }

    private final Connector connector;

    Transport() { this(Transport::openPublic); }
    Transport(Connector connector) { this.connector = connector; }

    private static HttpURLConnection openPublic(URL url) throws IOException {
        // With a system HTTPS proxy the proxy resolves the target. For a direct
        // connection, do not treat private-network hosts as public podcasts.
        ProxySelector selector = ProxySelector.getDefault();
        List<Proxy> proxies = selector == null ? null : selector.select(URI.create(url.toString()));
        if (proxies == null || proxies.isEmpty() || proxies.get(0).type() == Proxy.Type.DIRECT) {
            for (InetAddress ip : InetAddress.getAllByName(url.getHost())) {
                byte[] addr = ip.getAddress();
                if (ip.isLoopbackAddress() || ip.isSiteLocalAddress() || ip.isLinkLocalAddress()
                        || ip.isAnyLocalAddress() || ip.isMulticastAddress()
                        || (addr.length == 16 && (addr[0] & 0xfe) == 0xfc))
                    throw new Problem(Problem.LINK);
            }
        }
        return (HttpURLConnection) url.openConnection();
    }

    Podcast feed(String value) throws IOException {
        String source = Link.https(value);
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(35);
        HttpURLConnection conn = open(source, -1, end);
        try {
            if (conn.getResponseCode() != 200) throw response(conn.getResponseCode(), false);
            if (conn.getContentLengthLong() > Rss.MAX_BYTES) throw new Problem(Problem.LIMIT);
            String contentType = conn.getContentType();
            if (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("text/html"))
                throw new Problem(Problem.FORMAT);
            try (InputStream raw = conn.getInputStream();
                 InputStream input = "gzip".equalsIgnoreCase(conn.getContentEncoding()) ? new GZIPInputStream(raw) : raw;
                 ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[16384];
                for (int n; (n = input.read(buffer)) != -1;) {
                    timeLeft(end);
                    if (n > Rss.MAX_BYTES - bytes.size()) throw new Problem(Problem.LIMIT);
                    bytes.write(buffer, 0, n);
                }
                return Rss.parse(source, bytes.toByteArray());
            }
        } finally { conn.disconnect(); }
    }

    private static void timeLeft(long end) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
        if (System.nanoTime() - end >= 0) throw new SocketTimeoutException();
    }

    private HttpURLConnection open(String value, long offset, long deadline) throws IOException {
        String next = Link.https(value);
        for (int hop = 0; hop <= 5; hop++) {
            timeLeft(deadline);
            HttpURLConnection conn = connector.connect(URI.create(next).toURL());
            try {
                conn.setInstanceFollowRedirects(false);
                conn.setUseCaches(false);
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(25000);
                conn.setRequestProperty("User-Agent", "Podcasts-RSS-Prototype/0.1");
                if (offset >= 0) {
                    conn.setRequestProperty("Accept-Encoding", "identity");
                    conn.setRequestProperty("Accept", "audio/*, application/octet-stream;q=0.8, */*;q=0.1");
                    conn.setRequestProperty("Range", "bytes=" + offset + "-" + (offset + 1048575));
                } else {
                    conn.setRequestProperty("Accept", "application/rss+xml, application/xml, text/xml;q=0.9, */*;q=0.1");
                    conn.setRequestProperty("Accept-Encoding", "gzip");
                }
                int status = conn.getResponseCode();
                if (status != 301 && status != 302 && status != 303 && status != 307 && status != 308)
                    return conn;
                next = Link.redirected(next, conn.getHeaderField("Location"));
            } catch (IOException | RuntimeException e) {
                conn.disconnect();
                throw e;
            }
            conn.disconnect();
        }
        throw new Problem("Слишком много перенаправлений. Проверьте ссылку.");
    }

    private static Problem response(int status, boolean media) {
        if (status == 401 || status == 403)
            return new Problem("Сервер закрыл доступ. Проверьте, что ссылка открыта для прослушивания.");
        if (status == 404 || status == 410)
            return new Problem(media ? "Выпуск больше не доступен." : "Лента не найдена. Проверьте ссылку.");
        if (status == 429) return new Problem("Сервер просит подождать. Повторите позже.");
        return new Problem("Сервер вернул ошибку. Попробуйте позже.");
    }

    Audio audio(String source) throws IOException {
        Audio audio = new Audio(Link.https(source));
        try {
            audio.begin(0);
            return audio;
        } catch (IOException | RuntimeException e) {
            audio.close();
            throw e;
        }
    }

    /**
     * Seekable stream behind Android MediaDataSource. Never sends a signed URL
     * to the decoder; only a small moving block of bytes resides in memory.
     */
    final class Audio implements Closeable {
        private final Pattern interval = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+|\\*)", Pattern.CASE_INSENSITIVE);
        private final String url;
        private HttpURLConnection conn;
        private InputStream stream;
        private long cursor, partEnd = -1;
        private volatile long length = -1;
        private boolean closed;
        private final byte[] block = new byte[65536];
        private long blockStart;
        private int blockSize;

        Audio(String url) { this.url = url; }
        long size() { return length; }

        private void begin(long at) throws IOException {
            finish();
            if (closed || at < 0 || at > Long.MAX_VALUE - 1048576L) throw new IOException();
            conn = open(url, at, System.nanoTime() + TimeUnit.SECONDS.toNanos(30));
            int status = conn.getResponseCode();
            if (status != 200 && status != 206) throw response(status, true);
            String type = conn.getContentType();
            if (type != null) {
                type = type.toLowerCase(Locale.ROOT).split(";", 2)[0].trim();
                if (!type.equals("application/octet-stream") && !type.equals("binary/octet-stream")
                        && !type.equals("application/ogg") && !type.equals("video/mp4")
                        && !Link.playable(type, url)) throw new Problem(Problem.AUDIO);
            }
            long total;
            if (status == 206) {
                String range = conn.getHeaderField("Content-Range");
                Matcher match = interval.matcher(range == null ? "" : range.trim());
                try {
                    if (!match.matches() || Long.parseLong(match.group(1)) != at) throw new IOException();
                    long last = Long.parseLong(match.group(2));
                    total = "*".equals(match.group(3)) ? -1 : Long.parseLong(match.group(3));
                    if (last < at || last == Long.MAX_VALUE || (total >= 0 && last >= total)) throw new IOException();
                    partEnd = last + 1;
                } catch (NumberFormatException invalid) { throw new IOException(); }
            } else {
                total = conn.getContentLengthLong();
                partEnd = total;
            }
            if (total == 0 || (total >= 0 && length >= 0 && total != length)) throw new IOException();
            if (total >= 0) length = total;
            stream = conn.getInputStream();
            cursor = status == 206 ? at : 0;
            // Small non-range servers can still play sequentially. Do not fetch
            // an entire large podcast just to handle a seek on such a server.
            if (cursor < at && at > 4L * 1024 * 1024)
                throw new Problem("Сервер не поддерживает перемотку этого выпуска.");
            while (cursor < at) {
                int n = stream.read(block, 0, (int) Math.min(block.length, at - cursor));
                if (n <= 0) throw new IOException();
                cursor += n;
            }
        }

        synchronized int readAt(long at, byte[] output, int offset, int count) throws IOException {
            if (count < 0 || at < 0 || offset < 0 || count > output.length - offset) throw new IOException();
            if (count == 0) return 0;
            if (closed || (length >= 0 && at >= length)) return -1;
            if (at < blockStart || at >= blockStart + blockSize) {
                blockSize = 0;
                if (at != cursor || (partEnd >= 0 && cursor >= partEnd)) begin(at);
                int capacity = partEnd < 0 ? block.length : (int) Math.min(block.length, partEnd - cursor);
                int n = stream.read(block, 0, capacity);
                if (n < 0) {
                    if (partEnd >= 0 && cursor < partEnd) throw new IOException();
                    if (length < 0) length = cursor;
                    return -1;
                }
                if (n == 0) throw new IOException();
                blockStart = cursor;
                blockSize = n;
                cursor += n;
            }
            int start = (int) (at - blockStart);
            int n = Math.min(count, blockSize - start);
            System.arraycopy(block, start, output, offset, n);
            return n;
        }

        private void finish() {
            if (conn != null) conn.disconnect();
            if (stream != null) try { stream.close(); } catch (IOException ignored) { }
            stream = null;
            conn = null;
        }
        @Override public synchronized void close() {
            closed = true;
            finish();
        }
    }
}
