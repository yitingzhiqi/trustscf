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
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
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
@Tag(name = "Documents", description = "Import, read and verify originals")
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

    @Operation(summary = "Import a document version",
            description = "The body is the original, byte for byte, and its hash is anchored on chain. Importing the "
                    + "same bytes again returns the existing version. If the ledger is down the version stays "
                    + "PENDING and is anchored later.")
    @RequestBody(required = true, content = {
        @Content(mediaType = "text/markdown", schema = @Schema(type = "string")),
        @Content(mediaType = "text/plain", schema = @Schema(type = "string"))})
    @ApiResponse(responseCode = "201", description = "New version stored")
    @ApiResponse(responseCode = "200", description = "These bytes were imported before: the existing version")
    @ApiResponse(responseCode = "400", description = "Malformed id or title, or the body is not UTF-8 text")
    @ApiResponse(responseCode = "409", description = "Another version was being imported at the same moment; retry")
    @ApiResponse(responseCode = "413", description = "Larger than the configured limit")
    @ApiResponse(responseCode = "415", description = "Not text/markdown or text/plain in UTF-8")
    @ApiResponse(responseCode = "503", description = "The object store cannot be reached; retry later")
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

    @Operation(summary = "Get a document with all its versions")
    @ApiResponse(responseCode = "200", description = "The document")
    @ApiResponse(responseCode = "404", description = "No such document")
    @GetMapping("/{docId}")
    DocumentView document(@PathVariable String docId) {
        requireDocId(docId);
        return DocumentView.of(docId, documents.versions(docId));
    }

    @Operation(summary = "Get one version")
    @ApiResponse(responseCode = "200", description = "The version, without its content")
    @ApiResponse(responseCode = "404", description = "No such document or version")
    @GetMapping("/{docId}/versions/{version}")
    VersionView version(@PathVariable String docId, @PathVariable int version) {
        requireDocId(docId);
        return VersionView.of(documents.version(docId, version), null);
    }

    /** The original, byte for byte, as stored in S3. */
    @Operation(summary = "Download the original",
            description = "Exactly the stored bytes. `X-Content-SHA256` holds the hash recorded at import.")
    @ApiResponse(responseCode = "200", description = "The original",
            headers = @Header(name = "X-Content-SHA256", schema = @Schema(type = "string")), content = {
                @Content(mediaType = "text/markdown", schema = @Schema(type = "string")),
                @Content(mediaType = "text/plain", schema = @Schema(type = "string"))})
    @ApiResponse(responseCode = "404", description = "No such document or version")
    @ApiResponse(responseCode = "503", description = "The object store cannot be reached; retry later")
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
    @Operation(summary = "Verify an original against the chain",
            description = "Recomputes the hash from the stored bytes. A mismatch is a normal answer (200).")
    @ApiResponse(responseCode = "200", description = "The comparison")
    @ApiResponse(responseCode = "404", description = "No such document or version")
    @ApiResponse(responseCode = "503", description = "The object store or the ledger cannot be reached; retry later")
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
