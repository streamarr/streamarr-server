package com.streamarr.server.graphql.transport;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.json.JsonMapper;

@Tag("UnitTest")
@DisplayName("GraphQL Request Body Limit Filter Tests")
class GraphQlRequestBodyLimitFilterTest {

  private static final int LIMIT_BYTES = 8;

  private final GraphQlRequestBodyLimitFilter filter =
      new GraphQlRequestBodyLimitFilter(DataSize.ofBytes(LIMIT_BYTES), new JsonMapper());
  private final MockHttpServletResponse response = new MockHttpServletResponse();
  private final MockFilterChain chain = new MockFilterChain();

  @Test
  @DisplayName("Should refuse without reading the body when its declared length exceeds the limit")
  void shouldRefuseWithoutReadingBodyWhenDeclaredLengthExceedsLimit() throws Exception {
    var request = new MockHttpServletRequest("POST", "/graphql");
    request.setContent(new byte[LIMIT_BYTES + 1]);

    filter.doFilter(request, response, chain);

    assertThat(response.getStatus()).isEqualTo(413);
    assertThat(chain.getRequest()).isNull();
    assertThat(request.getInputStream().readAllBytes()).hasSize(LIMIT_BYTES + 1);
  }

  @Test
  @DisplayName(
      "Should stop reading one byte past the limit when a body of unknown length exceeds it")
  void shouldStopReadingOneBytePastLimitWhenBodyOfUnknownLengthExceedsIt() throws Exception {
    var request = new UnknownLengthRequest(new byte[LIMIT_BYTES + 10]);

    filter.doFilter(request, response, chain);

    assertThat(response.getStatus()).isEqualTo(413);
    assertThat(chain.getRequest()).isNull();
    assertThat(request.getInputStream().readAllBytes()).hasSize(9);
  }

  @Test
  @DisplayName("Should pass on the whole body when a body of unknown length equals the limit")
  void shouldPassOnWholeBodyWhenBodyOfUnknownLengthEqualsLimit() throws Exception {
    var body = "{\"a\":12}".getBytes(UTF_8);
    assertThat(body).hasSize(LIMIT_BYTES);

    filter.doFilter(new UnknownLengthRequest(body), response, chain);

    var passedOn = chain.getRequest().getInputStream();
    assertThat(passedOn.isFinished()).isFalse();
    var replayed = new ByteArrayOutputStream();
    replayed.write(passedOn.read());
    replayed.writeBytes(passedOn.readAllBytes());
    assertThat(replayed.toByteArray()).isEqualTo(body);
    assertThat(passedOn.isFinished()).isTrue();
  }

  @Test
  @DisplayName("Should pass on the body as characters in the request's encoding when it fits")
  void shouldPassOnBodyAsCharactersInRequestEncodingWhenItFits() throws Exception {
    var request = new UnknownLengthRequest("{\"é\":1}".getBytes(UTF_8));
    request.setCharacterEncoding("UTF-8");

    filter.doFilter(request, response, chain);

    assertThat(chain.getRequest().getReader().readLine()).isEqualTo("{\"é\":1}");
  }

  // The servlet specification's default for a request body that names no encoding.
  @Test
  @DisplayName(
      "Should pass on the body as ISO-8859-1 characters when the request names no encoding")
  void shouldPassOnBodyAsIso88591CharactersWhenRequestNamesNoEncoding() throws Exception {
    var request = new UnknownLengthRequest("{\"é\":1}".getBytes(ISO_8859_1));
    assertThat(request.getCharacterEncoding()).isNull();

    filter.doFilter(request, response, chain);

    assertThat(chain.getRequest().getReader().readLine()).isEqualTo("{\"é\":1}");
  }

  /** A request sent in chunks, whose length the client did not declare. */
  private static final class UnknownLengthRequest extends MockHttpServletRequest {

    private UnknownLengthRequest(byte[] body) {
      super("POST", "/graphql");
      setContent(body);
    }

    @Override
    public int getContentLength() {
      return -1;
    }

    @Override
    public long getContentLengthLong() {
      return -1;
    }
  }
}
