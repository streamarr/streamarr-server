package com.streamarr.server.config;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Warns when {@code sun.jnu.encoding}, which follows the process locale, is not UTF-8: a library
 * root such as {@code /media/Ação} would then not resolve (ADR 0012).
 */
@Slf4j
@Component
public class FilenameEncodingCheck {

  private final String filenameEncoding;

  public FilenameEncodingCheck(@Value("${sun.jnu.encoding:}") String filenameEncoding) {
    this.filenameEncoding = filenameEncoding;
  }

  @EventListener(ApplicationReadyEvent.class)
  public void warnWhenFilenamesAreNotDecodedAsUtf8() {
    if (isUtf8(filenameEncoding)) {
      return;
    }

    var charsetDescription =
        filenameEncoding.isBlank() ? "an unknown charset" : "'" + filenameEncoding + "'";
    log.warn(
        "Filenames are read from the filesystem as {} rather than UTF-8, because sun.jnu.encoding"
            + " follows the process locale. Library paths containing non-ASCII characters may fail"
            + " to resolve. Start this process under a UTF-8 locale, for example"
            + " LC_ALL=C.UTF-8.",
        charsetDescription);
  }

  private static boolean isUtf8(String charsetName) {
    try {
      return StandardCharsets.UTF_8.equals(Charset.forName(charsetName));
    } catch (IllegalArgumentException _) {
      return false;
    }
  }
}
