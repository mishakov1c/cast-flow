// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Pattern;

final class Link {
    static final int MAX_CHARS = 4096;
    private static final Pattern NAME = Pattern.compile("[a-z0-9.-]+\\.[a-z][a-z0-9-]*");

    static String https(String value) throws Problem {
        if (value == null || value.length() > MAX_CHARS) throw new Problem(Problem.LINK);
        try {
            URI uri = new URI(value.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null
                    || uri.getHost() == null || uri.getPort() > 65535 || uri.getPort() == 0)
                throw new Problem(Problem.LINK);
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            if (!NAME.matcher(host).matches() || host.endsWith(".local") || host.endsWith(".localhost")
                    || host.endsWith(".internal") || host.endsWith(".localdomain"))
                throw new Problem(Problem.LINK);
            String address = "https://" + host + (uri.getPort() < 0 || uri.getPort() == 443 ? "" : ":" + uri.getPort())
                    + (uri.getRawPath().isEmpty() ? "/" : uri.getRawPath())
                    + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
            String result = new URI(address).toASCIIString();
            if (result.length() > MAX_CHARS) throw new Problem(Problem.LINK);
            return result;
        } catch (java.net.URISyntaxException | IllegalArgumentException badUrl) {
            throw new Problem(Problem.LINK);
        }
    }

    static String redirected(String from, String to) throws Problem {
        if (to == null || to.trim().isEmpty() || to.length() > MAX_CHARS) throw new Problem(Problem.LINK);
        try {
            return https(URI.create(from).resolve(to.trim()).toASCIIString());
        } catch (IllegalArgumentException ex) {
            throw new Problem(Problem.LINK);
        }
    }

    static boolean playable(String mime, String url) {
        String kind = mime == null ? "" : mime.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        switch (kind) {
            case "audio/mpeg": case "audio/mp3": case "audio/x-mp3": case "audio/x-mpeg":
            case "audio/aac": case "audio/x-aac": case "audio/aacp":
            case "audio/mp4": case "audio/m4a": case "audio/x-m4a":
            case "audio/ogg": case "audio/opus": case "audio/flac": case "audio/x-flac":
            case "audio/wav": case "audio/x-wav": return true;
            case "": case "application/octet-stream": case "application/ogg":
                String path = URI.create(url).getPath().toLowerCase(Locale.ROOT);
                return path.endsWith(".mp3") || path.endsWith(".m4a") || path.endsWith(".aac")
                        || path.endsWith(".ogg") || path.endsWith(".opus") || path.endsWith(".wav")
                        || path.endsWith(".flac");
            default: return false;
        }
    }
}
