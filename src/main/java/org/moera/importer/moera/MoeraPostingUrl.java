package org.moera.importer.moera;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import org.moera.lib.UniversalLocation;
import org.moera.lib.naming.NodeName;
import org.moera.lib.naming.NodeNameParsingException;
import org.springframework.web.util.UriUtils;

record MoeraPostingUrl(String nodeName, String postingId) {

    private static final Set<String> UNIVERSAL_URL_DOMAINS = Set.of(UniversalLocation.REDIRECTOR, "web.moera.org");
    private static final Pattern POSTING_PATH = Pattern.compile("/@([^/]+)/[^/]+/post/([^/]+)/?");
    private static final Pattern NODE_NAME = Pattern.compile("[^_/\\s]+(?:_[0-9]+)?");

    static Optional<MoeraPostingUrl> parse(String url) {
        if (url == null) {
            return Optional.empty();
        }
        try {
            URI uri = new URI(url);
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || !UNIVERSAL_URL_DOMAINS.contains(uri.getHost().toLowerCase(Locale.ROOT))) {
                return Optional.empty();
            }
            var match = POSTING_PATH.matcher(uri.getRawPath());
            if (!match.matches()) {
                return Optional.empty();
            }
            String name = UriUtils.decode(match.group(1), StandardCharsets.UTF_8);
            if (!NODE_NAME.matcher(name).matches() || !NodeName.isLengthValid(name)) {
                return Optional.empty();
            }
            String postingId = UriUtils.decode(match.group(2), StandardCharsets.UTF_8);
            if (postingId.isBlank() || postingId.equals(".") || postingId.equals("..")) {
                return Optional.empty();
            }
            return Optional.of(new MoeraPostingUrl(NodeName.expand(name), postingId));
        } catch (URISyntaxException | NodeNameParsingException e) {
            return Optional.empty();
        }
    }

}
