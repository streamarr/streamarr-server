package com.streamarr.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.ServletOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.UnsupportedEncodingException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.DelegatingServletOutputStream;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@Tag("UnitTest")
@DisplayName("Response Completion Filter Tests")
class ResponseCompletionFilterTest {

  private final ResponseCompletionFilter filter = new ResponseCompletionFilter();
  private final MockHttpServletRequest request = new MockHttpServletRequest();
  private final ContainerResponse response = new ContainerResponse();

  @Test
  @DisplayName("Should complete the response when the handler wrote through its stream")
  void shouldCompleteTheResponseWhenTheHandlerWroteThroughItsStream() throws Exception {
    filter.doFilter(request, response, (_, answer) -> answer.getOutputStream().write('a'));

    assertThat(response.completed).isTrue();
  }

  @Test
  @DisplayName("Should complete the response when the handler wrote through its writer")
  void shouldCompleteTheResponseWhenTheHandlerWroteThroughItsWriter() throws Exception {
    filter.doFilter(request, response, (_, answer) -> answer.getWriter().write("a"));

    assertThat(response.completed).isTrue();
  }

  @Test
  @DisplayName("Should complete the response when the handler already sent a part of it")
  void shouldCompleteTheResponseWhenTheHandlerAlreadySentAPartOfIt() throws Exception {
    filter.doFilter(
        request,
        response,
        (_, answer) -> {
          answer.getOutputStream().write('a');
          answer.flushBuffer();
        });

    assertThat(response.isCommitted()).isTrue();
    assertThat(response.completed).isTrue();
  }

  @Test
  @DisplayName("Should complete the response when an asynchronous dispatch ends the request")
  void shouldCompleteTheResponseWhenAnAsynchronousDispatchEndsTheRequest() throws Exception {
    request.setDispatcherType(DispatcherType.ASYNC);

    filter.doFilter(request, response, (_, answer) -> answer.getOutputStream().write('a'));

    assertThat(response.completed).isTrue();
  }

  @Test
  @DisplayName("Should leave the response open when its request goes on asynchronously")
  void shouldLeaveTheResponseOpenWhenItsRequestGoesOnAsynchronously() throws Exception {
    request.setAsyncSupported(true);

    filter.doFilter(request, response, (asked, answer) -> asked.startAsync(asked, answer));

    assertThat(response.completed).isFalse();
  }

  @Test
  @DisplayName("Should leave the response open for the error page when the handler throws")
  void shouldLeaveTheResponseOpenForTheErrorPageWhenTheHandlerThrows() {
    var failure = new IOException("handler failed");

    assertThatThrownBy(() ->
            filter.doFilter(
                request,
                response,
                (_, _) -> {
                  throw failure;
                }))
        .isSameAs(failure);

    assertThat(response.completed).isFalse();
  }

  // Tomcat ignores this failure when it completes a response itself.
  @Test
  @DisplayName("Should end the request without a failure when the client left before the answer")
  void shouldEndTheRequestWithoutAFailureWhenTheClientLeftBeforeTheAnswer() {
    response.clientLeft = true;

    assertThatCode(() ->
            filter.doFilter(request, response, (_, answer) -> answer.getOutputStream().write('a')))
        .doesNotThrowAnyException();
  }

  /** Tells whether its body was closed. Spring's mock does not. */
  private static final class ContainerResponse extends MockHttpServletResponse {

    private boolean clientLeft;
    private boolean completed;

    @Override
    public ServletOutputStream getOutputStream() {
      return new DelegatingServletOutputStream(super.getOutputStream()) {
        @Override
        public void close() throws IOException {
          if (clientLeft) {
            throw new IOException("Connection reset by peer");
          }

          super.close();
          completed = true;
        }
      };
    }

    @Override
    public PrintWriter getWriter() throws UnsupportedEncodingException {
      return new PrintWriter(super.getWriter()) {
        @Override
        public void close() {
          super.close();
          completed = true;
        }
      };
    }
  }
}
