package com.streamarr.server.graphql.dto;

import com.streamarr.server.domain.LibraryOperation;
import com.streamarr.server.domain.LibraryOperationKind;
import java.util.UUID;
import lombok.Builder;

@Builder
public record LibraryOperationDetails(
    UUID id,
    LibraryOperationKind kind,
    UUID requestedBy,
    String startedOn,
    LibraryOperation operation) {

  public static LibraryOperationDetails from(LibraryOperation operation) {
    return LibraryOperationDetails.builder()
        .id(operation.id())
        .kind(operation.kind())
        .requestedBy(operation.createdBy())
        .startedOn(operation.createdOn().toString())
        .operation(operation)
        .build();
  }
}
