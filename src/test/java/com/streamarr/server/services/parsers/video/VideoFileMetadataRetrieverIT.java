package com.streamarr.server.services.parsers.video;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.parsers.MetadataParser;
import com.streamarr.server.services.parsers.show.EpisodePathMetadataParser;
import com.streamarr.server.services.validation.VideoExtensionValidator;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.support.AnnotationConfigContextLoader;

@Tag("IntegrationTest")
@DisplayName("Video File Metadata Parser Injection Retrieval Integration Tests")
@ExtendWith(SpringExtension.class)
@ContextConfiguration(loader = AnnotationConfigContextLoader.class)
class VideoFileMetadataRetrieverIT {

  @Configuration
  @ComponentScan(basePackages = {"com.streamarr.server.services.parsers"})
  @Import(VideoExtensionValidator.class)
  static class ContextConfiguration {}

  @Autowired private List<MetadataParser<VideoFileParserResult>> parsers;

  @Test
  @DisplayName("Should inject only video file parsers and not episode file parsers")
  void shouldInjectCorrectServices() {
    assertThat(parsers).hasSize(2);
  }

  @Test
  @DisplayName("Should inject parsers in the correct order based on definition in services.")
  void shouldInjectServicesInOrder() {
    assertThat(parsers.get(0)).isInstanceOf(ExternalIdVideoFileMetadataParser.class);
    assertThat(parsers.get(1)).isInstanceOf(DefaultVideoFileMetadataParser.class);
  }

  @Test
  @DisplayName("Should not inject parsers of incorrect type.")
  void shouldNotInjectIncorrectParsers() {
    parsers.forEach(p -> assertThat(p).isNotInstanceOf(EpisodePathMetadataParser.class));
  }
}
