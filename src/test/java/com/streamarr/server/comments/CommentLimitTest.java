package com.streamarr.server.comments;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.comments.CommentLimit.LongComment;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Comment Limit Tests")
class CommentLimitTest {

  @Test
  @DisplayName("Should allow block comment when it holds three lines of text")
  void shouldAllowBlockCommentWhenItHoldsThreeLinesOfText() {
    var source =
        """
        /*
         * one
         * two
         * three
         */
        """;

    assertThat(CommentLimit.longCommentsIn(source)).isEmpty();
  }

  @Test
  @DisplayName("Should report block comment when it holds four lines of text")
  void shouldReportBlockCommentWhenItHoldsFourLinesOfText() {
    var source =
        """
        int a = 1;
        /*
         * one
         * two
         * three
         * four
         */
        """;

    assertThat(CommentLimit.longCommentsIn(source)).containsExactly(new LongComment(2, 4));
  }

  @Test
  @DisplayName("Should allow Javadoc when only delimiter lines take it past three lines")
  void shouldAllowJavadocWhenOnlyDelimiterLinesTakeItPastThreeLines() {
    var source =
        """
        /**
         * one
         *
         * two
         * @return three
         */
        """;

    assertThat(CommentLimit.longCommentsIn(source)).isEmpty();
  }

  @Test
  @DisplayName("Should count Javadoc tags when they take it past three lines")
  void shouldCountJavadocTagsWhenTheyTakeItPastThreeLines() {
    var source =
        """
        /**
         * Adds two numbers.
         * @param a the first
         * @param b the second
         * @return their sum
         */
        int add(int a, int b) {
          return a + b;
        }
        """;

    assertThat(CommentLimit.longCommentsIn(source)).containsExactly(new LongComment(1, 4));
  }

  @Test
  @DisplayName("Should count text on the delimiter lines when a block opens and closes beside it")
  void shouldCountTextOnTheDelimiterLinesWhenABlockOpensAndClosesBesideIt() {
    var source =
        """
        /** one
         * two
         * three
         * four */
        """;

    assertThat(CommentLimit.longCommentsIn(source)).containsExactly(new LongComment(1, 4));
  }

  @Test
  @DisplayName("Should allow block comment when blank lines take it past three lines")
  void shouldAllowBlockCommentWhenBlankLinesTakeItPastThreeLines() {
    var source =
        """
        /*
           one

           two
        \s\s\s
           three
        */
        """;

    assertThat(CommentLimit.longCommentsIn(source)).isEmpty();
  }

  @Test
  @DisplayName("Should count a decorative block line when it holds more than a delimiter")
  void shouldCountADecorativeBlockLineWhenItHoldsMoreThanADelimiter() {
    var source =
        """
        /*
         * one
         ****
         * two
         * three
         */
        """;

    assertThat(CommentLimit.longCommentsIn(source)).containsExactly(new LongComment(1, 4));
  }

  @Test
  @DisplayName("Should allow line comment run when it holds three lines of text")
  void shouldAllowLineCommentRunWhenItHoldsThreeLinesOfText() {
    var source =
        """
        // one
        // two
        // three
        int a = 1;
        """;

    assertThat(CommentLimit.longCommentsIn(source)).isEmpty();
  }

  @Test
  @DisplayName("Should report line comment run when it holds four lines of text")
  void shouldReportLineCommentRunWhenItHoldsFourLinesOfText() {
    var source =
        """
        void run() {
          // one
          // two
              // three
          // four
        }
        """;

    assertThat(CommentLimit.longCommentsIn(source)).containsExactly(new LongComment(2, 4));
  }

  @Test
  @DisplayName("Should allow line comment run when empty line comments take it past three lines")
  void shouldAllowLineCommentRunWhenEmptyLineCommentsTakeItPastThreeLines() {
    var source =
        """
        // one
        //
        // two
        //
        // three
        """;

    assertThat(CommentLimit.longCommentsIn(source)).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"////", "// /"})
  @DisplayName("Should count a decorative line comment when it holds more than a delimiter")
  void shouldCountADecorativeLineCommentWhenItHoldsMoreThanADelimiter(String decoration) {
    var source =
        """
        // one
        %s
        // two
        // three
        """
            .formatted(decoration);

    assertThat(CommentLimit.longCommentsIn(source)).containsExactly(new LongComment(1, 4));
  }

  @Test
  @DisplayName("Should end a line comment run when a blank line follows")
  void shouldEndALineCommentRunWhenABlankLineFollows() {
    var source =
        """
        // one
        // two
        // three
        \s\s
        // four
        // five

        // six
        // seven
        """;

    assertThat(CommentLimit.longCommentsIn(source)).isEmpty();
  }

  @Test
  @DisplayName("Should end a line comment run when a code line follows")
  void shouldEndALineCommentRunWhenACodeLineFollows() {
    var source =
        """
        // one
        // two
        int a = 1;
        // three
        // four
        """;

    assertThat(CommentLimit.longCommentsIn(source)).isEmpty();
  }

  @Test
  @DisplayName("Should count a trailing comment alone when line comments follow it")
  void shouldCountATrailingCommentAloneWhenLineCommentsFollowIt() {
    var source =
        """
        int a = 1; // one
        // two
        // three
        // four
        """;

    assertThat(CommentLimit.longCommentsIn(source)).isEmpty();
  }

  @Test
  @DisplayName("Should count a trailing comment alone when it follows a line comment run")
  void shouldCountATrailingCommentAloneWhenItFollowsALineCommentRun() {
    var source =
        """
        // one
        // two
        // three
        int a = 1; // four
        """;

    assertThat(CommentLimit.longCommentsIn(source)).isEmpty();
  }

  @Test
  @DisplayName("Should count a block comment alone when a line comment run follows it")
  void shouldCountABlockCommentAloneWhenALineCommentRunFollowsIt() {
    var source =
        """
        /* one */
        // two
        // three
        // four
        """;

    assertThat(CommentLimit.longCommentsIn(source)).isEmpty();
  }

  @Test
  @DisplayName("Should count each block comment alone when block comments are stacked")
  void shouldCountEachBlockCommentAloneWhenBlockCommentsAreStacked() {
    var source =
        """
        /* one */
        /* two */
        /* three */
        /* four */
        """;

    assertThat(CommentLimit.longCommentsIn(source)).isEmpty();
  }

  @Test
  @DisplayName("Should ignore block delimiters when a line comment holds them")
  void shouldIgnoreBlockDelimitersWhenALineCommentHoldsThem() {
    var source =
        """
        // one /* two
        int a = 1;
        // three
        // four
        // five */
        // six
        """;

    assertThat(CommentLimit.longCommentsIn(source)).containsExactly(new LongComment(3, 4));
  }

  @Test
  @DisplayName("Should ignore comment markers when a string literal holds them")
  void shouldIgnoreCommentMarkersWhenAStringLiteralHoldsThem() {
    var source =
        """
        String a = "// one /* two";
        String b = "\\"/* three \\\\";
        // four
        // five
        // six
        // seven */
        """;

    assertThat(CommentLimit.longCommentsIn(source)).containsExactly(new LongComment(3, 4));
  }

  @Test
  @DisplayName("Should ignore comment markers when a text block holds them")
  void shouldIgnoreCommentMarkersWhenATextBlockHoldsThem() {
    var source =
        """
        String query = \"""
            \\\"""
            // one
            // two
            // three
            // four
            \""";
        """;

    assertThat(CommentLimit.longCommentsIn(source)).isEmpty();
  }

  @Test
  @DisplayName("Should ignore comment markers when a char literal holds a quote")
  void shouldIgnoreCommentMarkersWhenACharLiteralHoldsAQuote() {
    var source =
        """
        char[] marks = {'\\'', '"'}; String glob = "/**";
        // one
        // two
        // three
        // four
        """;

    assertThat(CommentLimit.longCommentsIn(source)).containsExactly(new LongComment(2, 4));
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"// CHECKSTYLE:OFF", "//noinspection unchecked", "// NOSONAR"})
  @DisplayName("Should count a directive when it ends a longer line comment run")
  void shouldCountADirectiveWhenItEndsALongerLineCommentRun(String directive) {
    var source =
        """
        // one
        // two
        // three
        %s
        """
            .formatted(directive);

    assertThat(CommentLimit.longCommentsIn(source)).containsExactly(new LongComment(1, 4));
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"Copyright 2026", "Licensed under", "SPDX-License-Identifier:"})
  @DisplayName("Should exempt a license notice when it names copyright, license or SPDX")
  void shouldExemptALicenseNoticeWhenItNamesCopyrightLicenseOrSpdx(String notice) {
    var source =
        """
        /*
         * one
         * %s two
         * three
         * four
         */
        """
            .formatted(notice);

    assertThat(CommentLimit.longCommentsIn(source)).isEmpty();
  }

  @Test
  @DisplayName("Should exempt a line comment run when one of its comments names a license")
  void shouldExemptALineCommentRunWhenOneOfItsCommentsNamesALicense() {
    var source =
        """
        // one
        // two
        // three
        // Licensed under four
        """;

    assertThat(CommentLimit.longCommentsIn(source)).isEmpty();
  }

  @Test
  @DisplayName("Should report prose when it mentions a license in lower case")
  void shouldReportProseWhenItMentionsALicenseInLowerCase() {
    var source =
        """
        // one license
        // two
        // three
        // four
        """;

    assertThat(CommentLimit.longCommentsIn(source)).containsExactly(new LongComment(1, 4));
  }

  @Test
  @DisplayName("Should report every comment over the limit when a source holds several")
  void shouldReportEveryCommentOverTheLimitWhenASourceHoldsSeveral() {
    var source =
        """
        // one
        // two
        // three
        // four

        int a = 1;

        /*
         one
         two
         three
         four
         five
         */
        """;

    assertThat(CommentLimit.longCommentsIn(source))
        .containsExactly(new LongComment(1, 4), new LongComment(8, 5));
  }
}
