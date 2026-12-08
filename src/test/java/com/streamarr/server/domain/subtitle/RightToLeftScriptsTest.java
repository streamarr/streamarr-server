package com.streamarr.server.domain.subtitle;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Right-to-left scripts")
class RightToLeftScriptsTest {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "ar", "ara", "he", "heb", "iw", "fa", "fas", "per", "ur", "urd", "yi", "yid", "ji", "dv",
        "div", "ps", "pus", "ckb", "ug", "uig", "sd", "snd", "syr", "nqo", "ks", "kas", "ar-EG",
        "AR"
      })
  @DisplayName("Should run right to left when the language is usually written right to left")
  void shouldRunRightToLeftWhenTheLanguageIsUsuallyWrittenRightToLeft(String languageTag) {
    assertThat(RightToLeftScripts.isRightToLeft(languageTag)).isTrue();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "en", "eng", "fr", "ja", "en-US", "zh-Hant", "und", "ku", "kur", "pa", "az", "ff", "uz", ""
      })
  @DisplayName("Should run left to right when the language is usually written left to right")
  void shouldRunLeftToRightWhenTheLanguageIsUsuallyWrittenLeftToRight(String languageTag) {
    assertThat(RightToLeftScripts.isRightToLeft(languageTag)).isFalse();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "ku-Arab",
        "ku_Arab",
        "pa-Arab",
        "uz-Arab",
        "ff-Adlm",
        "dv-Thaa",
        "en-Hebr",
        "sd-Arab-PK",
        "ur-Aran",
        "rhg-Rohg"
      })
  @DisplayName("Should run right to left when the tag names a right-to-left script")
  void shouldRunRightToLeftWhenTheTagNamesARightToLeftScript(String languageTag) {
    assertThat(RightToLeftScripts.isRightToLeft(languageTag)).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"sd-Deva", "ar-Latn", "ug-Cyrl", "AZ-LATN", "fa-latn-IR", "ara-Latn"})
  @DisplayName("Should run left to right when the tag names a left-to-right script")
  void shouldRunLeftToRightWhenTheTagNamesALeftToRightScript(String languageTag) {
    assertThat(RightToLeftScripts.isRightToLeft(languageTag)).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"en-x-hebr", "en-US-Arab", "en-GB-oxendict-arab"})
  @DisplayName("Should run left to right when a right-to-left script name is no script subtag")
  void shouldRunLeftToRightWhenARightToLeftScriptNameIsNoScriptSubtag(String languageTag) {
    assertThat(RightToLeftScripts.isRightToLeft(languageTag)).isFalse();
  }
}
