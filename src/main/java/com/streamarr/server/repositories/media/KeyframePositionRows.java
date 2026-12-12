package com.streamarr.server.repositories.media;

import static com.streamarr.server.jooq.generated.tables.MediaFileKeyframePositions.MEDIA_FILE_KEYFRAME_POSITIONS;

import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.exceptions.MalformedKeyframePositionsException;
import java.util.Optional;
import lombok.experimental.UtilityClass;
import org.jooq.Record;

@UtilityClass
class KeyframePositionRows {

  static KeyframePositions toKeyframePositions(Record row) {
    var keyframes =
        KeyframePositionsCodec.decode(row.get(MEDIA_FILE_KEYFRAME_POSITIONS.ENCODED_TIMES));
    if (keyframes.size() != row.get(MEDIA_FILE_KEYFRAME_POSITIONS.KEYFRAME_COUNT)) {
      throw new MalformedKeyframePositionsException(
          "Stored keyframe positions differ from their keyframe count");
    }

    return KeyframePositions.builder()
        .streamIndex(row.get(MEDIA_FILE_KEYFRAME_POSITIONS.STREAM_INDEX))
        .timeBaseNumerator(row.get(MEDIA_FILE_KEYFRAME_POSITIONS.TIME_BASE_NUMERATOR))
        .timeBaseDenominator(row.get(MEDIA_FILE_KEYFRAME_POSITIONS.TIME_BASE_DENOMINATOR))
        .source(KeyframePositionSource.valueOf(row.get(MEDIA_FILE_KEYFRAME_POSITIONS.SOURCE)))
        .keyframes(keyframes)
        .build();
  }

  static Optional<KeyframePositions> decodablePositions(Record row) {
    try {
      return Optional.of(toKeyframePositions(row));
    } catch (MalformedKeyframePositionsException _) {
      return Optional.empty();
    }
  }
}
