package com.yfctransport.site;

import com.yfctransport.audit.AuditTrail;
import com.yfctransport.documents.MediaBlobStorage;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional
class SiteMediaService {
  static final int MAX_SIZE = 5 * 1024 * 1024;
  private static final String TARGET_CATEGORY = "SITE_MEDIA";

  record MediaPayload(byte[] bytes, String mediaType, String sha256, String filename) {}

  private final JdbcTemplate db;
  private final AuditTrail audit;
  private final MediaBlobStorage blobs;

  SiteMediaService(JdbcTemplate db, AuditTrail audit, MediaBlobStorage blobs) {
    this.db = db;
    this.audit = audit;
    this.blobs = blobs;
  }

  SiteDtos.UploadedMedia upload(MultipartFile file) {
    if (file == null || file.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Image file is empty");
    }
    if (file.getSize() > MAX_SIZE) {
      throw new ResponseStatusException(
          HttpStatus.PAYLOAD_TOO_LARGE, "Maximum image size is 5 MB");
    }
    String rawName = file.getOriginalFilename();
    String filename = sanitizeFilename(rawName);
    byte[] bytes;
    try {
      bytes = file.getBytes();
    } catch (IOException ex) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Could not read uploaded image");
    }
    if (bytes.length == 0) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Image file is empty");
    }
    if (bytes.length > MAX_SIZE) {
      throw new ResponseStatusException(
          HttpStatus.PAYLOAD_TOO_LARGE, "Maximum image size is 5 MB");
    }
    String mediaType = detectImageType(bytes);
    if (mediaType == null) {
      throw new ResponseStatusException(
          HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Only JPG, PNG, and WebP images are supported");
    }

    UUID id = UUID.randomUUID();
    String sha256 = sha256(bytes);
    String backend = blobs.activeBackend();
    String storageKey = null;
    byte[] dbContent = bytes;
    if (!"DATABASE".equals(backend)) {
      storageKey = blobs.storeExternal(id, TARGET_CATEGORY, filename, mediaType, bytes);
      dbContent = null;
    }

    String actor = actor();
    try {
      db.update(
          """
          insert into site_media(
            id, filename, media_type, byte_size, sha256, storage_backend, storage_key, content, uploaded_by
          ) values (?,?,?,?,?,?,?,?,?)
          """,
          id,
          filename,
          mediaType,
          bytes.length,
          sha256,
          backend,
          storageKey,
          dbContent,
          actor);
    } catch (RuntimeException ex) {
      if (storageKey != null) {
        blobs.deleteExternalQuietly(backend, storageKey);
      }
      throw ex;
    }

    audit.record("SITE_MEDIA_UPLOADED", "SiteMedia", id, filename + " (" + backend + ")");
    return new SiteDtos.UploadedMedia(
        id, "/api/v1/site/media/" + id, filename, mediaType, bytes.length, backend);
  }

  @Transactional(readOnly = true)
  MediaPayload load(UUID id) {
    var rows =
        db.query(
            """
            select filename, media_type, sha256, storage_backend, storage_key, content
            from site_media where id=?
            """,
            (rs, rowNum) ->
                new StoredRow(
                    rs.getString("filename"),
                    rs.getString("media_type"),
                    rs.getString("sha256"),
                    rs.getString("storage_backend"),
                    rs.getString("storage_key"),
                    rs.getBytes("content")),
            id);
    if (rows.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Image not found");
    }
    StoredRow row = rows.getFirst();
    byte[] data =
        "DATABASE".equals(row.storageBackend())
            ? row.content()
            : blobs.readExternal(row.storageBackend(), row.storageKey());
    if (data == null || data.length == 0) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Image content missing");
    }
    return new MediaPayload(data, row.mediaType(), row.sha256(), row.filename());
  }

  private record StoredRow(
      String filename,
      String mediaType,
      String sha256,
      String storageBackend,
      String storageKey,
      byte[] content) {}

  private static String actor() {
    var auth = SecurityContextHolder.getContext().getAuthentication();
    return auth == null || auth.getName() == null ? "system" : auth.getName();
  }

  private static String sanitizeFilename(String raw) {
    if (raw == null || raw.isBlank()) return "upload.jpg";
    String base = raw.replace('\\', '/');
    int slash = base.lastIndexOf('/');
    if (slash >= 0) base = base.substring(slash + 1);
    base = base.replaceAll("[\\p{Cntrl}]", "").trim();
    if (base.isEmpty() || base.contains("..")) return "upload.jpg";
    return base.length() > 160 ? base.substring(base.length() - 160) : base;
  }

  private static String detectImageType(byte[] b) {
    if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
      return "image/jpeg";
    }
    if (b.length >= 8
        && (b[0] & 0xFF) == 0x89
        && b[1] == 0x50
        && b[2] == 0x4E
        && b[3] == 0x47
        && b[4] == 0x0D
        && b[5] == 0x0A
        && b[6] == 0x1A
        && b[7] == 0x0A) {
      return "image/png";
    }
    if (b.length >= 12
        && b[0] == 'R'
        && b[1] == 'I'
        && b[2] == 'F'
        && b[3] == 'F'
        && b[8] == 'W'
        && b[9] == 'E'
        && b[10] == 'B'
        && b[11] == 'P') {
      return "image/webp";
    }
    return null;
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException(ex);
    }
  }
}
