package com.streamarr.server.comments;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.comments.CommentLimit.LongComment;
import com.streamarr.server.comments.CommentLimit.Syntax;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Comment Limit Tests")
class CommentLimitTest {

  @ParameterizedTest(name = "{0}")
  @MethodSource("commentsWithinTheLimit")
  @DisplayName("Should report nothing when every comment holds at most three lines of text")
  void shouldReportNothingWhenEveryCommentHoldsAtMostThreeLinesOfText(
      String situation, String source) {
    assertThat(CommentLimit.longCommentsIn(source)).as(situation).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("commentsOverTheLimit")
  @DisplayName("Should report a comment when it holds more than three lines of text")
  void shouldReportACommentWhenItHoldsMoreThanThreeLinesOfText(
      String situation, String source, LongComment expected) {
    assertThat(CommentLimit.longCommentsIn(source)).as(situation).containsExactly(expected);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sqlCommentsWithinTheLimit")
  @DisplayName("Should report nothing when every SQL comment holds at most three lines of text")
  void shouldReportNothingWhenEverySqlCommentHoldsAtMostThreeLinesOfText(
      String situation, String source) {
    assertThat(CommentLimit.longCommentsIn(source, Syntax.SQL)).as(situation).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sqlCommentsOverTheLimit")
  @DisplayName("Should report an SQL comment when it holds more than three lines of text")
  void shouldReportAnSqlCommentWhenItHoldsMoreThanThreeLinesOfText(
      String situation, String source, LongComment expected) {
    assertThat(CommentLimit.longCommentsIn(source, Syntax.SQL))
        .as(situation)
        .containsExactly(expected);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("yamlCommentsWithinTheLimit")
  @DisplayName("Should report nothing when every YAML comment holds at most three lines of text")
  void shouldReportNothingWhenEveryYamlCommentHoldsAtMostThreeLinesOfText(
      String situation, String source) {
    assertThat(CommentLimit.longCommentsIn(source, Syntax.YAML)).as(situation).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("yamlCommentsOverTheLimit")
  @DisplayName("Should report a YAML comment when it holds more than three lines of text")
  void shouldReportAYamlCommentWhenItHoldsMoreThanThreeLinesOfText(
      String situation, String source, LongComment expected) {
    assertThat(CommentLimit.longCommentsIn(source, Syntax.YAML))
        .as(situation)
        .containsExactly(expected);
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
  @ValueSource(strings = {"Copyright 2026", "License", "SPDX-License-Identifier:"})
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
  @DisplayName("Should exempt a license notice when only blank lines precede it")
  void shouldExemptALicenseNoticeWhenOnlyBlankLinesPrecedeIt() {
    var source =
        """

        \s\s
        /*
         * Copyright 2026 one
         * two
         * three
         * four
         */
        """;

    assertThat(CommentLimit.longCommentsIn(source)).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("lineCommentRunsNamingALicense")
  @DisplayName("Should exempt a line comment run when one of its comments names a license")
  void shouldExemptALineCommentRunWhenOneOfItsCommentsNamesALicense(
      String situation, String source) {
    assertThat(CommentLimit.longCommentsIn(source)).as(situation).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"Licensed under", "Copyrighted", "SPDXExtra", "MyLicense"})
  @DisplayName("Should report a long comment when a license word is only part of a longer word")
  void shouldReportALongCommentWhenALicenseWordIsOnlyPartOfALongerWord(String word) {
    var source =
        """
        // one
        // two
        // three
        // %s four
        """
            .formatted(word);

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

  private static Stream<Arguments> commentsWithinTheLimit() {
    return Stream.of(
        Arguments.of(
            "block comment holding three lines of text",
            """
            /*
             * one
             * two
             * three
             */
            """),
        Arguments.of(
            "Javadoc taken past three lines only by delimiter lines",
            """
            /**
             * one
             *
             * two
             * @return three
             */
            """),
        Arguments.of(
            "block comment taken past three lines only by blank lines",
            """
            /*
               one

               two
            \s\s\s
               three
            */
            """),
        Arguments.of(
            "line comment run holding three lines of text",
            """
            // one
            // two
            // three
            int a = 1;
            """),
        Arguments.of(
            "line comment run taken past three lines only by empty line comments",
            """
            // one
            //
            // two
            //
            // three
            """),
        Arguments.of(
            "line comment run taken past three lines only by a /// delimiter line",
            """
            // one
            ///
            // two
            // three
            """),
        Arguments.of(
            "line comment run taken past three lines only by a /// line ending in a tab",
            """
            // one
            ///\t
            // two
            // three
            """),
        Arguments.of(
            "line comment runs that blank lines split",
            """
            // one
            // two
            // three
            \s\s
            // four
            // five

            // six
            // seven
            """),
        Arguments.of(
            "line comment runs that a code line splits",
            """
            // one
            // two
            int a = 1;
            // three
            // four
            """),
        Arguments.of(
            "trailing comment followed by a line comment run",
            """
            int a = 1; // one
            // two
            // three
            // four
            """),
        Arguments.of(
            "line comment run followed by a trailing comment",
            """
            // one
            // two
            // three
            int a = 1; // four
            """),
        Arguments.of(
            "block comment followed by a line comment run",
            """
            /* one */
            // two
            // three
            // four
            """),
        Arguments.of(
            "block comment that ends at its first closing delimiter, since Java does not nest them",
            """
            /* one
            /* two */
            // three
            // four
            // five
            """),
        Arguments.of(
            "stacked block comments",
            """
            /* one */
            /* two */
            /* three */
            /* four */
            """),
        Arguments.of(
            "comment markers that a text block holds",
            """
            String query = \"""
                \\\"""
                // one
                // two
                // three
                // four
                \""";
            """));
  }

  private static Stream<Arguments> commentsOverTheLimit() {
    return Stream.of(
        Arguments.of(
            "block comment holding four lines of text",
            """
            int a = 1;
            /*
             * one
             * two
             * three
             * four
             */
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "Javadoc whose tags take it past three lines",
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
            """,
            new LongComment(1, 4)),
        Arguments.of(
            "block comment whose edge lines hold two delimiters",
            """
            /* *
             * one
             * two
             * three
             * */
            """,
            new LongComment(1, 5)),
        Arguments.of(
            "block comment with text beside its opening and closing delimiters",
            """
            /** one
             * two
             * three
             * four */
            """,
            new LongComment(1, 4)),
        Arguments.of(
            "block comment with a decorative line that holds more than a delimiter",
            """
            /*
             * one
             ****
             * two
             * three
             */
            """,
            new LongComment(1, 4)),
        Arguments.of(
            "line comment run holding four lines of text at uneven indents",
            """
            void run() {
              // one
              // two
                  // three
              // four
            }
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "line comment run after block delimiters that a line comment holds",
            """
            // one /* two
            int a = 1;
            // three
            // four
            // five */
            // six
            """,
            new LongComment(3, 4)),
        Arguments.of(
            "line comment run after comment markers that string literals hold",
            """
            String a = "// one /* two";
            String b = "\\"/* three \\\\";
            // four
            // five
            // six
            // seven */
            """,
            new LongComment(3, 4)),
        Arguments.of(
            "line comment run after a char literal that holds a quote",
            """
            char[] marks = {'\\'', '"'}; String glob = "/**";
            // one
            // two
            // three
            // four
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "line comment run whose prose mentions a license in lower case",
            """
            // one license
            // two
            // three
            // four
            """,
            new LongComment(1, 4)),
        Arguments.of(
            "license notice below the package declaration",
            """
            package com.example;
            /*
             * Copyright 2026 one
             * two
             * three
             * four
             */
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "license notice after code on its first line",
            """
            int a = 1; /* Copyright 2026 one
               two
               three
               four */
            """,
            new LongComment(1, 4)),
        Arguments.of(
            "license notice after another comment",
            """
            // one

            // Copyright 2026 two
            // three
            // four
            // five
            """,
            new LongComment(3, 4)),
        Arguments.of(
            "line comment run that ends the source without a line break",
            """
            // one
            // two
            // three
            // four\
            """,
            new LongComment(1, 4)));
  }

  private static Stream<Arguments> sqlCommentsWithinTheLimit() {
    return Stream.of(
        Arguments.of(
            "line comment run holding three lines of text",
            """
            -- one
            -- two
            -- three
            CREATE TABLE example (id INT);
            """),
        Arguments.of(
            "line comment run taken past three lines only by bare -- lines",
            """
            -- one
            --
            -- two
            --\t
            -- three
            """),
        Arguments.of(
            "comment markers that a string literal spanning lines holds",
            """
            COMMENT ON TABLE example IS 'one
            -- two
            -- three
            -- four
            -- five';
            """),
        Arguments.of(
            "comment markers that a quoted identifier spanning lines holds",
            """
            CREATE TABLE "one
            -- two
            -- three
            -- four
            -- five" (id INT);
            """),
        Arguments.of(
            "license notice that is the migration's first comment",
            """
            -- SPDX-License-Identifier: MIT
            -- one
            -- two
            -- three
            CREATE TABLE example (id INT);
            """),
        Arguments.of(
            "nested block comment whose delimiters stand on their own lines",
            """
            /*
            one
            /*
            two
            */
            three
            */
            SELECT 1;
            """),
        Arguments.of(
            "Java line comment markers, which SQL does not have",
            """
            // one
            // two
            // three
            // four
            """));
  }

  private static Stream<Arguments> sqlCommentsOverTheLimit() {
    return Stream.of(
        Arguments.of(
            "line comment run holding four lines of text",
            """
            CREATE TABLE example (id INT);
            -- one
            -- two
            -- three
            -- four
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "line comment run with a decorative --- line",
            """
            -- one
            ---
            -- two
            -- three
            """,
            new LongComment(1, 4)),
        Arguments.of(
            "block comment holding four lines of text",
            """
            /*
             * one
             * two
             * three
             * four
             */
            """,
            new LongComment(1, 4)),
        Arguments.of(
            "block comment that holds a nested block comment",
            """
            /*
            one
            /* inner */
            two
            three
            four
            */
            SELECT 1;
            """,
            new LongComment(1, 5)),
        Arguments.of(
            "nested block comment whose edge lines hold two delimiters",
            """
            /* /*
            one
            two
            three
            */ */
            SELECT 1;
            """,
            new LongComment(1, 5)),
        Arguments.of(
            "line comment run after an escape string literal that holds an escaped quote",
            """
            SELECT E'it\\'s';
            -- one
            -- two
            -- three
            -- four
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "line comment run after a lowercase escape string literal",
            """
            SELECT e'it\\'s';
            -- one
            -- two
            -- three
            -- four
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "line comment run after an escape string literal that holds a doubled quote",
            """
            SELECT E'it''s\\'ok';
            -- one
            -- two
            -- three
            -- four
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "line comment run after an ordinary literal that ends in a backslash",
            """
            SELECT 'C:\\';
            -- one
            -- two
            -- three
            -- four
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "line comment run after a literal that a name ending in E types",
            """
            SELECT DATE'\\';
            -- one
            -- two
            -- three
            -- four
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "line comment run after literals that names ending in _E and $E type",
            """
            SELECT type_e'\\', type$e'\\';
            -- one
            -- two
            -- three
            -- four
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "line comment run after a literal that a name ending in a supplementary-plane letter"
                + " and e types",
            """
            SELECT 𐐀e'\\';
            -- one
            -- two
            -- three
            -- four
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "block comment holding $$ after a name whose $$ follows a combining mark",
            """
            CREATE TABLE á$$ (id int);
            /*
            one
            two
            $$ three
            four
            */
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "line comment run after a dollar-quoted string that holds an apostrophe",
            """
            SELECT $$it's fine$$;
            -- one
            -- two
            -- three
            -- four
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "line comment run after a tagged dollar-quoted string that holds an apostrophe",
            """
            SELECT $note$it's fine$note$;
            -- one
            -- two
            -- three
            -- four
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "line comment run after a dollar quote whose tag holds a non-ASCII letter",
            """
            SELECT $é$it's fine$é$;
            -- one
            -- two
            -- three
            -- four
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "line comment run inside a dollar-quoted function body",
            """
            CREATE FUNCTION example() RETURNS trigger AS $body$
            BEGIN
              -- one
              -- two
              -- three
              -- four
              RETURN NEW;
            END;
            $body$ LANGUAGE plpgsql;
            """,
            new LongComment(3, 4)),
        Arguments.of(
            "line comment run after a dollar quote whose body holds -- and a literal that holds its tag",
            """
            SELECT $$--$$;
            SELECT '$$';
            -- one
            -- two
            -- three
            -- four
            """,
            new LongComment(3, 4)),
        Arguments.of(
            "line comment run after a dollar quote whose body ends in an escape string's backslash",
            """
            SELECT $body$ E'\\$body$;
            -- one
            -- two
            -- three
            -- four
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "line comment run after a dollar quote whose body opens a block comment",
            """
            SELECT $$/*$$;
            -- one
            -- two
            -- three
            -- four
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "line comment run in a function body after a nested dollar quote that holds an apostrophe",
            """
            DO $outer$
            BEGIN
              RAISE NOTICE $inner$it's fine$inner$;
              -- one
              -- two
              -- three
              -- four
            END;
            $outer$;
            """,
            new LongComment(4, 4)),
        Arguments.of(
            "line comment run after a string literal that spans lines",
            """
            INSERT INTO example VALUES ('one
            -- two');
            -- three
            -- four
            -- five
            -- six
            """,
            new LongComment(3, 4)));
  }

  private static Stream<Arguments> yamlCommentsWithinTheLimit() {
    return Stream.of(
        Arguments.of(
            "comment run holding three lines of text",
            """
            # one
            # two
            # three
            key: value
            """),
        Arguments.of(
            "comment run taken past three lines only by bare # lines",
            """
            # one
            #
            # two
              #\t
            # three
            """),
        Arguments.of(
            "trailing comment followed by a comment run",
            """
            key: value # one
            # two
            # three
            # four
            """),
        Arguments.of(
            "block comment markers, which YAML does not have",
            """
            glob: /media/*
            # one
            # two
            # three
            other: value */
            """),
        Arguments.of(
            "license notice that is the file's first comment",
            """
            # Copyright 2026 Example
            # one
            # two
            # three
            key: value
            """));
  }

  private static Stream<Arguments> yamlCommentsOverTheLimit() {
    return Stream.of(
        Arguments.of(
            "comment run holding four lines of text",
            """
            key: value
            # one
            # two
            # three
            # four
            """,
            new LongComment(2, 4)),
        Arguments.of(
            "comment run with a decorative ## line",
            """
            # one
            ##
            # two
            # three
            """,
            new LongComment(1, 4)),
        Arguments.of(
            "shell comment run at uneven indents in a block scalar",
            """
            run: |
              # one
              # two
                # three
              # four
              echo done
            """,
            new LongComment(2, 4)));
  }

  private static Stream<Arguments> lineCommentRunsNamingALicense() {
    return Stream.of(
        Arguments.of(
            "license in the first comment",
            """
            // License one
            // two
            // three
            // four
            """),
        Arguments.of(
            "license in the last comment",
            """
            // one
            // two
            // three
            // License four
            """));
  }
}
