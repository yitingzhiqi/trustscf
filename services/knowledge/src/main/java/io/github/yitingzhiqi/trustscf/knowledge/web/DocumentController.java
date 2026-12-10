package io.github.yitingzhiqi.trustscf.knowledge.web;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.knowledge.KnowledgeErrorCode;
import io.github.yitingzhiqi.trustscf.knowledge.KnowledgeProperties;
import io.github.yitingzhiqi.trustscf.knowledge.anchor.AnchorDispatcher;
import io.github.yitingzhiqi.trustscf.knowledge.anchor.DocumentVerifier;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentImportService;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentIds;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentType;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentVersion;
import io.github.yitingzhiqi.trustscf.knowledge.document.ImportCommand;
import io.github.yitingzhiqi.trustscf.knowledge.storage.StorageUnavailableException;
import io.github.yitingzhiqi.trustscf.knowledge.web.KnowledgeViews.DocumentView;
import io.github.yitingzhiqi.trustscf.knowledge.web.KnowledgeViews.VerificationView;
import io.github.yitingzhiqi.trustscf.knowledge.web.KnowledgeViews.VersionView;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Document import and verification (T203, ADR-0015). The request body is the original itself, byte for byte,
 * so the hash on chain is the hash of exactly what the client sent:
 *
 * <pre>
 * POST /api/knowledge/documents/{docId}/versions?title=...&amp;type=CONTRACT
 * Content-Type: text/markdown; charset=UTF-8
 * </pre>
 *
 * <p>201 with the new version, or 200 with the existing one when these bytes were imported before. The anchor
 * is tried once inline; if the ledger is down the version stays PENDING and the dispatcher retries.
 */
@RestController
@RequestMapping("/api/knowledge/documents")
class DocumentController {

    static final Set<String> MEDIA_TYPES = Set.of("text/markdown", "text/plain");

    private final DocumentImportService documents;
    private final AnchorDispatcher anchors;
    private final DocumentVerifier verifier;
    private final long maxSize;

    DocumentController(DocumentImportService documents, AnchorDispatcher anchors, DocumentVerifier verifier,
            KnowledgeProperties properties) {
        this.documents = documents;
        this.anchors = anchors;
        this.verifier = verifier;
        this.maxSize = properties.maxDocumentSize().toBytes();
    }

    @PostMapping("/{docId}/versions")
    ResponseEntity<VersionView> importVersion(@PathVariable String docId, @RequestParam String title,
            @RequestParam(defaultValue = "OTHER") DocumentType type, HttpServletRequest request) throws IOException {
        requireDocId(docId);
        String mediaType = mediaType(request.getContentType());
        byte[] content = readLimited(request);
        requireUtf8(content);
        ImportCommand command;
        try {
            command = new ImportCommand(docId, type, title, mediaType, content);
        } catch (IllegalArgumentException e) {
            throw new BusinessException(CommonErrorCode.VALIDATION_FAILED, e.getMessage());
        }
        DocumentImportService.Imported imported;
        try {
            imported = documents.importVersion(command);
        } catch (StorageUnavailableException e) {
            throw new BusinessException(KnowledgeErrorCode.STORAGE_UNAVAILABLE, e.getMessage(), e);
        }
        DocumentVersion version = imported.version();
        if (imported.created()) {
            // Best effort: on any database hiccup here the version is stored and the dispatcher picks it up.
            try {
                version = anchors.dispatch(version);
            } catch (RuntimeException e) {
                version = imported.version();
            }
        }
        var body = VersionView.of(version, imported.created());
        URI location = URI.create("/api/knowledge/documents/" + docId + "/versions/" + version.version());
        return imported.created() ? ResponseEntity.created(location).body(body) : ResponseEntity.ok(body);
    }

    @GetMapping("/{docId}")
    DocumentView document(@PathVariable String docId) {
        requireDocId(docId);
        return DocumentView.of(docId, documents.versions(docId));
    }

    @GetMapping("/{docId}/versions/{version}")
    VersionView version(@PathVariable String docId, @PathVariable int version) {
        requireDocId(docId);
        return VersionView.of(documents.version(docId, version), null);
    }

    /** The original, byte for byte, as stored in S3. */
    @GetMapping("/{docId}/versions/{version}/content")
    ResponseEntity<byte[]> content(@PathVariable String docId, @PathVariable int version) {
        requireDocId(docId);
        DocumentVersion v = documents.version(docId, version);
        byte[] bytes;
        try {
            bytes = documents.content(v);
        } catch (StorageUnavailableException e) {
            throw new BusinessException(KnowledgeErrorCode.STORAGE_UNAVAILABLE, e.getMessage(), e);
        }
        return ResponseEntity.status(HttpStatus.OK)
                .contentType(new MediaType(MediaType.parseMediaType(v.mediaType()), StandardCharsets.UTF_8))
                .header("X-Content-SHA256", v.contentHash())
                .body(bytes);
    }

    /** Recomputes the original's hash from S3 and compares it with the chain. */
    @GetMapping("/{docId}/versions/{version}/verification")
    VerificationView verify(@PathVariable String docId, @PathVariable int version) {
        requireDocId(docId);
        return VerificationView.of(verifier.verify(documents.version(docId, version)));
    }

    private static void requireDocId(String docId) {
        if (!DocumentIds.isValid(docId)) {
            throw new BusinessException(CommonErrorCode.VALIDATION_FAILED,
                    "docId must match " + DocumentIds.DOC_ID.pattern());
        }
    }

    /** text/markdown or text/plain; a charset, when given, must be UTF-8. Returns the type without parameters. */
    static String mediaType(String contentType) {
        if (contentType == null) {
            throw new BusinessException(KnowledgeErrorCode.UNSUPPORTED_MEDIA_TYPE);
        }
        MediaType parsed;
        try {
            parsed = MediaType.parseMediaType(contentType);
        } catch (IllegalArgumentException e) {
            throw new BusinessException(KnowledgeErrorCode.UNSUPPORTED_MEDIA_TYPE);
        }
        String base = (parsed.getType() + "/" + parsed.getSubtype()).toLowerCase(Locale.ROOT);
        if (!MEDIA_TYPES.contains(base)) {
            throw new BusinessException(KnowledgeErrorCode.UNSUPPORTED_MEDIA_TYPE);
        }
        String charset = parsed.getParameter("charset");
        if (charset != null && !charset.replace("\"", "").equalsIgnoreCase("UTF-8")) {
            throw new BusinessException(KnowledgeErrorCode.UNSUPPORTED_MEDIA_TYPE);
        }
        return base;
    }

    /** Reads at most the limit plus one byte, so an oversized body is refused without buffering all of it. */
    private byte[] readLimited(HttpServletRequest request) throws IOException {
        long declared = request.getContentLengthLong();
        if (declared > maxSize) {
            throw new BusinessException(KnowledgeErrorCode.DOCUMENT_TOO_LARGE);
        }
        try (InputStream in = request.getInputStream()) {
            byte[] content = in.readNBytes((int) Math.min(maxSize + 1, Integer.MAX_VALUE));
            if (content.length > maxSize) {
                throw new BusinessException(KnowledgeErrorCode.DOCUMENT_TOO_LARGE);
            }
            return content;
        }
    }

    static void requireUtf8(byte[] content) {
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(content));
        } catch (CharacterCodingException e) {
            throw new BusinessException(KnowledgeErrorCode.UNSUPPORTED_MEDIA_TYPE, "The document is not valid UTF-8");
        }
    }
}
