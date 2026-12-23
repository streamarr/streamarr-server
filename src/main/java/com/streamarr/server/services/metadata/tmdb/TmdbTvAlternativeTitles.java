package com.streamarr.server.services.metadata.tmdb;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TmdbTvAlternativeTitles {

  private Integer id;

  @JsonSetter(contentNulls = Nulls.FAIL)
  private List<TmdbAlternativeTitle> results;
}
