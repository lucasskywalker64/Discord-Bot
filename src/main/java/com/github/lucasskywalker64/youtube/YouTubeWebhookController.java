package com.github.lucasskywalker64.youtube;

import com.github.lucasskywalker64.installation.OAuthCallbackUrls;
import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.w3c.dom.Element;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

@RestController
class YouTubeWebhookController {

    private static final String PATH = OAuthCallbackUrls.YOUTUBE_WEBSUB_PATH + "/{callbackId}";
    private static final int MAX_FEED_BYTES = 256 * 1024;
    private static final long MAX_LEASE_SECONDS = Integer.MAX_VALUE;
    private static final String ATOM = "http://www.w3.org/2005/Atom";
    private static final String YOUTUBE = "http://www.youtube.com/xml/schemas/2015";
    private static final Pattern CHALLENGE = Pattern.compile("[+\\-./0-9A-Za-z=_~]{1,2048}");
    private static final Pattern VIDEO_ID = Pattern.compile("[A-Za-z0-9_-]{11}");

    private final YouTubeSubscriptions subscriptions;

    YouTubeWebhookController(YouTubeSubscriptions subscriptions) {
        this.subscriptions = subscriptions;
    }

    @GetMapping(PATH)
    ResponseEntity<String> challenge(@PathVariable UUID callbackId, @RequestParam("hub.mode") String mode,
                                     @RequestParam("hub.topic") String topic,
                                     @RequestParam(value = "hub.challenge", required = false) @Nullable String challenge,
                                     @RequestParam(value = "hub.lease_seconds", required = false) @Nullable Long lease) {
        if ("subscribe".equals(mode)) {
            if (challenge == null || !CHALLENGE.matcher(challenge).matches()
                    || lease == null || lease < 1 || lease > MAX_LEASE_SECONDS) {
                return ResponseEntity.badRequest().build();
            }
        } else if ("unsubscribe".equals(mode)) {
            if (challenge == null || !CHALLENGE.matcher(challenge).matches()) {
                return ResponseEntity.badRequest().build();
            }
        } else if (!"denied".equals(mode)) {
            return ResponseEntity.badRequest().build();
        }
        if (!subscriptions.confirm(callbackId, topic, mode, lease)) {
            return ResponseEntity.notFound().build();
        }
        if ("denied".equals(mode)) {
            return ResponseEntity.noContent().build();
        }
        return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body(challenge);
    }

    @PostMapping(PATH)
    ResponseEntity<Void> receive(@PathVariable UUID callbackId, HttpServletRequest request) {
        var source = subscriptions.verifiedSource(callbackId);
        if (source == null) {
            return ResponseEntity.notFound().build();
        }
        byte[] raw;
        try {
            raw = request.getInputStream().readNBytes(MAX_FEED_BYTES + 1);
        } catch (IOException _) {
            return ResponseEntity.badRequest().build();
        }
        if (raw.length > MAX_FEED_BYTES) {
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).build();
        }
        if (!authentic(request.getHeader("X-Hub-Signature"), raw, source.secret())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        try {
            subscriptions.receive(source, parseFeed(raw, source.channelId()));
        } catch (SAXException | IOException | IllegalArgumentException _) {
            return ResponseEntity.badRequest().build();
        } catch (YouTubeProvider.Unavailable _) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return ResponseEntity.noContent().build();
    }

    private static boolean authentic(@Nullable String signature, byte[] raw, String secret) {
        if (signature == null) return false;
        int equals = signature.indexOf('=');
        if (equals < 0) return false;
        String algorithm = switch (signature.substring(0, equals)) {
            case "sha1" -> "HmacSHA1";
            case "sha256" -> "HmacSHA256";
            default -> null;
        };
        if (algorithm == null) return false;
        try {
            var mac = Mac.getInstance(algorithm);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), algorithm));
            String digest = signature.substring(equals + 1);
            return digest.length() == mac.getMacLength() * 2
                    && MessageDigest.isEqual(mac.doFinal(raw), HexFormat.of().parseHex(digest));
        } catch (IllegalArgumentException _) {
            return false;
        } catch (GeneralSecurityException cause) {
            throw new IllegalStateException("Could not initialize YouTube webhook verification", cause);
        }
    }

    private static Set<String> parseFeed(byte[] raw, String channel) throws IOException, SAXException {
        var factory = DocumentBuilderFactory.newDefaultNSInstance();
        try {
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            var parser = factory.newDocumentBuilder();
            parser.setErrorHandler(new DefaultHandler());
            var feed = parser.parse(new ByteArrayInputStream(raw)).getDocumentElement();
            if (!ATOM.equals(feed.getNamespaceURI()) || !"feed".equals(feed.getLocalName())) {
                throw new IllegalArgumentException("Expected an Atom feed");
            }
            var videos = new LinkedHashSet<String>();
            for (var node = feed.getFirstChild(); node != null; node = node.getNextSibling()) {
                if (!(node instanceof Element element)) continue;
                if (ATOM.equals(element.getNamespaceURI()) && "entry".equals(element.getLocalName())) {
                    String id = field(element, "videoId");
                    if (!channel.equals(field(element, "channelId")) || !VIDEO_ID.matcher(id).matches()) {
                        throw new IllegalArgumentException("Invalid YouTube video or source");
                    }
                    videos.add(id);
                }
            }
            return videos;
        } catch (ParserConfigurationException cause) {
            throw new IllegalStateException("Could not initialize Atom feed parser", cause);
        }
    }

    private static String field(Element entry, String name) {
        String found = null;
        for (var node = entry.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && YOUTUBE.equals(element.getNamespaceURI())
                    && name.equals(element.getLocalName())) {
                if (found != null) throw new IllegalArgumentException("Duplicate YouTube entry field");
                found = element.getTextContent().strip();
            }
        }
        if (found == null) throw new IllegalArgumentException("Missing YouTube entry field");
        return found;
    }
}
