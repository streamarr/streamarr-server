package com.streamarr.server.graphql.dto;

import com.streamarr.server.domain.LibraryOperation;
import com.streamarr.server.domain.LibraryOperationConclusion;
import com.streamarr.server.domain.LibraryOperationEnd;
import com.streamarr.server.domain.LibraryOperationKind;
import java.util.UUID;
import lombok.Builder;

@Builder
public record LibraryOperationDetails(
    UUID id,
    LibraryOperationKind kind,
    UUID requestedBy,
    String startedOn,
    String endedOn,
    LibraryOperationConclusion conclusion,
    LibraryOperation operation) {

  public static LibraryOperationDetails from(LibraryOperation operation) {
    return LibraryOperationDetails.builder()
        .id(operation.id())
        .kind(operation.kind())
        .requestedBy(operation.createdBy())
        .startedOn(operation.createdOn().toString())
        .endedOn(operation.end().map(end -> end.endedAt().toString()).orElse(null))
        .conclusion(operation.end().map(LibraryOperationEnd::conclusion).orElse(null))
        .operation(operation)
        .build();
  }
}
