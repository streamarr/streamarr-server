package com.streamarr.server.services.subtitle;

/** Reads the subtitle extraction capacity of the connected workers at the current version. */
@FunctionalInterface
public interface SubtitleExtractionCapacitySource {

  SubtitleExtractionCapacity subtitleExtractionCapacity();
}
