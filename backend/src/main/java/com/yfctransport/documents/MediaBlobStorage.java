package com.yfctransport.documents;

import java.util.UUID;

/**
 * Public SPI allowing other modules (such as public site media) to store and retrieve binary blobs
 * using the configured active storage backend (S3, LOCAL, or DATABASE).
 */
public interface MediaBlobStorage {
  String activeBackend();

  String storeExternal(UUID id, String category, String filename, String mediaType, byte[] bytes);

  byte[] readExternal(String backend, String storageKey);

  void deleteExternalQuietly(String backend, String storageKey);
}
