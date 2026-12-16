package com.retailsvc.gcp.storage;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Mapping of GCS JSON API payloads. Uses the Gson tree model rather than reflective binding, so it
 * needs no reachability metadata in a native image.
 */
final class GcsJson {

  private GcsJson() {}

  record Rewrite(boolean done, String rewriteToken) {}

  record StoredObject(long generation, String crc32c) {}

  /** Object metadata for an upload; {@code null} values are left out. */
  static String uploadMetadata(String name, String contentType, String crc32c) {
    var json = new JsonObject();
    json.addProperty("name", name);
    if (contentType != null) {
      json.addProperty("contentType", contentType);
    }
    if (crc32c != null) {
      json.addProperty("crc32c", crc32c);
    }
    return json.toString();
  }

  /** The generation of an object resource. GCS encodes it as a string. */
  static long generation(String objectJson) {
    return JsonParser.parseString(objectJson).getAsJsonObject().get("generation").getAsLong();
  }

  static StoredObject storedObject(String objectJson) {
    var object = JsonParser.parseString(objectJson).getAsJsonObject();
    var crc32c = object.get("crc32c");
    return new StoredObject(
        object.get("generation").getAsLong(), crc32c == null ? null : crc32c.getAsString());
  }

  static Rewrite rewrite(String json) {
    var rewrite = JsonParser.parseString(json).getAsJsonObject();
    var token = rewrite.get("rewriteToken");
    return new Rewrite(
        rewrite.get("done").getAsBoolean(),
        token == null || token.isJsonNull() ? null : token.getAsString());
  }
}
