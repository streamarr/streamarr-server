package com.streamarr.server.domain.media;

import com.streamarr.server.domain.BaseCollectable;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.NamedAttributeNode;
import jakarta.persistence.NamedEntityGraph;
import jakarta.persistence.NamedSubgraph;
import java.time.LocalDate;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;
import org.apache.commons.lang3.StringUtils;

@Entity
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

  private int episodeNumber;

  // Null until a scan or refresh checks an episode saved before listing status was tracked.
  private Boolean listedByProvider;

  private String overview;

  private LocalDate airDate;

  private Integer runtime;

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "season_id")
  private Season season;

  public void attachFile(MediaFile file, String filenameTitle) {
    file.setMediaId(getId());
    file.setFailureReason(null);
    if (!Boolean.FALSE.equals(listedByProvider)) {
      file.setStatus(MediaFileStatus.MATCHED);
      return;
    }

    file.setStatus(MediaFileStatus.EPISODE_NOT_LISTED);
    if (("Episode " + episodeNumber).equals(getTitle()) && StringUtils.isNotBlank(filenameTitle)) {
      setTitle(filenameTitle);
    }
  }
}
