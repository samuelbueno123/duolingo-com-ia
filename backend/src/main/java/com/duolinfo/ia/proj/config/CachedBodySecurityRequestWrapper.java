package com.duolinfo.ia.proj.config;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.springframework.web.util.UriUtils;

import com.duolinfo.ia.proj.dto.security.SecurityDtos.ClientRequestProof;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Wrapper seguro de requisição que:
 * <ul>
 *   <li>Limita o tamanho máximo do corpo lido para mitigação de DDoS</li>
 *   <li>Extrai e remove o campo {@code _clientProof} do JSON antes de repassar aos controllers</li>
 *   <li>Preserva os bytes limpos exatos e seu SHA-256 para validação criptográfica e anti-repetição</li>
 * </ul>
 */
public class CachedBodySecurityRequestWrapper extends HttpServletRequestWrapper {

    public static final int MAX_BODY_BYTES = 15 * 1024 * 1024;
    public static final String PROOF_FIELD = "_clientProof";

    private final byte[] cleanBodyBytes;
    private final String cleanBodySha256;
    private final ClientRequestProof bodyClientProof;
    private final String canonicalTarget;
    private final boolean malformedJson;

    public static class PayloadTooLargeException extends RuntimeException {
        public PayloadTooLargeException(String message) {
            super(message);
        }
    }

    public CachedBodySecurityRequestWrapper(
            HttpServletRequest request,
            ObjectMapper objectMapper,
            java.util.function.Function<byte[], String> sha256Hex) throws IOException {
        super(request);
        this.canonicalTarget = buildCanonicalTarget(request);

        long contentLength = request.getContentLengthLong();
        if (contentLength > MAX_BODY_BYTES) {
            throw new PayloadTooLargeException("Corpo da requisição excede o limite máximo permitido.");
        }

        byte[] rawBytes = readBoundedBytes(request.getInputStream(), MAX_BODY_BYTES);
        String contentType = request.getContentType();
        boolean isJsonLike = (contentType == null || contentType.toLowerCase().contains("json")) && rawBytes.length > 0;

        byte[] resolvedCleanBytes = rawBytes;
        ClientRequestProof resolvedProof = null;
        boolean jsonError = false;

        if (isJsonLike) {
            String trimmed = new String(rawBytes, StandardCharsets.UTF_8).trim();
            if (trimmed.startsWith("{") && trimmed.contains("\"" + PROOF_FIELD + "\"")) {
                try {
                    JsonNode root = objectMapper.readTree(rawBytes);
                    if (root != null && root.isObject() && root.has(PROOF_FIELD)) {
                        JsonNode proofNode = root.get(PROOF_FIELD);
                        resolvedProof = objectMapper.treeToValue(proofNode, ClientRequestProof.class);

                        ObjectNode cleanNode = ((ObjectNode) root).deepCopy();
                        cleanNode.remove(PROOF_FIELD);

                        byte[] candidateBytes = trySliceCleanJson(trimmed, cleanNode, objectMapper);
                        resolvedCleanBytes = candidateBytes != null
                            ? candidateBytes
                            : objectMapper.writeValueAsBytes(cleanNode);
                    }
                } catch (Exception ex) {
                    jsonError = true;
                }
            }
        }

        this.cleanBodyBytes = resolvedCleanBytes;
        this.cleanBodySha256 = sha256Hex.apply(this.cleanBodyBytes);
        this.bodyClientProof = resolvedProof;
        this.malformedJson = jsonError;
    }

    public byte[] getCleanBodyBytes() {
        return cleanBodyBytes;
    }

    public String getCleanBodySha256() {
        return cleanBodySha256;
    }

    public ClientRequestProof getBodyClientProof() {
        return bodyClientProof;
    }

    public String getCanonicalTarget() {
        return canonicalTarget;
    }

    public boolean isMalformedJson() {
        return malformedJson;
    }

    @Override
    public int getContentLength() {
        return cleanBodyBytes.length;
    }

    @Override
    public long getContentLengthLong() {
        return cleanBodyBytes.length;
    }

    @Override
    public ServletInputStream getInputStream() {
        ByteArrayInputStream bais = new ByteArrayInputStream(cleanBodyBytes);
        return new ServletInputStream() {
            @Override
            public boolean isFinished() {
                return bais.available() == 0;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener listener) {
            }

            @Override
            public int read() {
                return bais.read();
            }
        };
    }

    @Override
    public BufferedReader getReader() {
        return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
    }

    private static byte[] trySliceCleanJson(
            String trimmedRaw,
            ObjectNode expectedCleanNode,
            ObjectMapper objectMapper) {
        try {
            String candidate = null;
            if (trimmedRaw.startsWith("{\"" + PROOF_FIELD + "\"") && expectedCleanNode.isEmpty()) {
                candidate = "{}";
            } else {
                int idx = trimmedRaw.lastIndexOf("\"" + PROOF_FIELD + "\"");
                if (idx > 1) {
                    int commaIdx = idx - 1;
                    while (commaIdx > 0 && Character.isWhitespace(trimmedRaw.charAt(commaIdx))) {
                        commaIdx--;
                    }
                    if (trimmedRaw.charAt(commaIdx) == ',') {
                        candidate = trimmedRaw.substring(0, commaIdx) + "}";
                    }
                }
            }
            if (candidate != null) {
                JsonNode parsedCandidate = objectMapper.readTree(candidate);
                if (expectedCleanNode.equals(parsedCandidate)) {
                    return candidate.getBytes(StandardCharsets.UTF_8);
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static String buildCanonicalTarget(HttpServletRequest request) {
        String rawUri = request.getRequestURI() == null ? "/" : request.getRequestURI();
        String decodedPath;
        try {
            decodedPath = UriUtils.decode(rawUri, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            decodedPath = rawUri;
        }

        String rawQuery = request.getQueryString();
        if (rawQuery == null || rawQuery.isBlank()) {
            return decodedPath;
        }

        List<String[]> pairs = new ArrayList<>();
        for (String param : rawQuery.split("&")) {
            if (param.isEmpty()) {
                continue;
            }
            int eq = param.indexOf('=');
            String rawKey = eq >= 0 ? param.substring(0, eq) : param;
            String rawVal = eq >= 0 ? param.substring(eq + 1) : "";
            pairs.add(new String[] { decodeQueryPart(rawKey), decodeQueryPart(rawVal) });
        }
        pairs.sort(Comparator.comparing((String[] p) -> p[0]).thenComparing(p -> p[1]));

        StringBuilder sb = new StringBuilder(decodedPath).append('?');
        for (int i = 0; i < pairs.size(); i++) {
            if (i > 0) {
                sb.append('&');
            }
            sb.append(pairs.get(i)[0]).append('=').append(pairs.get(i)[1]);
        }
        return sb.toString();
    }

    private static String decodeQueryPart(String raw) {
        try {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            return raw;
        }
    }

    private static byte[] readBoundedBytes(InputStream inputStream, int maxBytes) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int total = 0;
        int read;
        while ((read = inputStream.read(chunk)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new PayloadTooLargeException("Corpo da requisição excede o limite máximo permitido.");
            }
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }
}
