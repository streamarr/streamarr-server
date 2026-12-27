package com.streamarr.server.repositories.playbackreport;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import java.util.List;
import org.jooq.JSONB;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * A client capability declaration as the document its column stores. Its own mapper keeps the
 * stored form apart from how the API writes JSON.
 */
final class CapabilityDeclarationJson {

  // A report outlives a server upgrade. A field that a declaration did not have when the report
  // was stored reads as false, none or empty, and one that it no longer has is skipped.
  private static final JsonMapper MAPPER =
      JsonMapper.builder()
          .withConfigOverride(
              List.class,
              lists -> lists.setNullHandling(JsonSetter.Value.forValueNulls(Nulls.AS_EMPTY)))
          .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
          .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .build();

  private CapabilityDeclarationJson() {}

  static JSONB write(ClientCapabilityDeclaration declaration) {
    return JSONB.jsonb(MAPPER.writeValueAsString(declaration));
  }

  static ClientCapabilityDeclaration read(JSONB document) {
    return MAPPER.readValue(document.data(), ClientCapabilityDeclaration.class);
  }
}
