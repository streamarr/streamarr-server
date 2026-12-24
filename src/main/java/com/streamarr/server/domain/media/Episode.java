package com.streamarr.server.domain.media;

import com.streamarr.server.domain.BaseCollectable;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.NamedAttributeNode;
import jakarta.persistence.NamedEntityGraph;
import jakarta.persistence.NamedSubgraph;
import java.time.LocalDate;
import java.util.Comparator;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;
import org.apache.commons.lang3.StringUtils;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@NamedEntityGraph(
    name = "Episode.series",
    attributeNodes = @NamedAttributeNode(value = "season", subgraph = "season"),
    subgraphs = @NamedSubgraph(name = "season", attributeNodes = @NamedAttributeNode("series")))
@NamedEntityGraph(
    name = "Episode.seriesExternalIds",
    attributeNodes = @NamedAttributeNode(value = "season", subgraph = "season"),
    subgraphs = {
      @NamedSubgraph(
          name = "season",
          attributeNodes = @NamedAttributeNode(value = "series", subgraph = "series")),
      @NamedSubgraph(name = "series", attributeNodes = @NamedAttributeNode("externalIds"))
    })
@Getter
@Setter
@SuperBuilder
@NoArgsConstructor
@AllArgsConstructor
public class Episode extends BaseCollectable<Episode> {

  private static final Comparator<String> FILENAME_TITLE_ORDER =
      Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder());

  private int episodeNumber;

  @Builder.Default
  @Enumerated(EnumType.STRING)
  @JdbcTypeCode(SqlTypes.NAMED_ENUM)
  private EpisodeListing listing = EpisodeListing.UNCHECKED;

  private String overview;

  private LocalDate airDate;

  private Integer runtime;

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "season_id")
  private Season season;

  public boolean isLegacyPlaceholder() {
    return listing == EpisodeListing.UNCHECKED
        && airDate == null
        && overview == null
        && runtime == null
        && ("Episode " + episodeNumber).equals(getTitle());
  }

  public void attachFile(MediaFile file, String filenameTitle) {
    file.setMediaId(getId());
    file.setFailureReason(null);
    file.setStatus(listing.matchStatus());
    if (listing == EpisodeListing.NOT_LISTED) {
      setTitle(preferredTitle(getTitle(), filenameTitle));
    }
  }

  public String preferredTitle(String current, String candidate) {
    var fallback = "Episode " + episodeNumber;
    if (StringUtils.isBlank(candidate) || fallback.equals(candidate)) {
      return current;
    }

    return fallback.equals(current) || FILENAME_TITLE_ORDER.compare(candidate, current) < 0
        ? candidate
        : current;
  }
}
