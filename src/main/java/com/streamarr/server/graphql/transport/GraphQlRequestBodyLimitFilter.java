package com.streamarr.server.graphql.transport;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.util.unit.DataSize;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

/**
 * Answers a request body longer than the limit with HTTP 413 before anything parses it. It refuses
 * a declared length over the limit unread, and reads any other body at most one byte past the
 * limit, so a chunked body that runs on never makes the server hold the rest.
 */
final class GraphQlRequestBodyLimitFilter extends OncePerRequestFilter {

  private final int limitBytes;
  private final byte[] refusal;

  GraphQlRequestBodyLimitFilter(DataSize limit, JsonMapper jsonMapper) {
    limitBytes = Math.toIntExact(limit.toBytes());
    refusal =
        jsonMapper.writeValueAsBytes(
            Map.of("errors", List.of(TransportRefusals.requestTooLarge(limit).toSpecification())));
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    if (request.getContentLengthLong() > limitBytes) {
      refuse(response);
      return;
    }

    var input = request.getInputStream();
    var body = input.readNBytes(limitBytes);
    if (body.length == limitBytes && input.read() != -1) {
      refuse(response);
      return;
    }

    filterChain.doFilter(new ReadBodyRequest(request, body), response);
  }

  private void refuse(HttpServletResponse response) throws IOException {
    response.setStatus(HttpStatus.CONTENT_TOO_LARGE.value());
    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
    response.setContentLength(refusal.length);
    response.getOutputStream().write(refusal);
  }

  private static final class ReadBodyRequest extends HttpServletRequestWrapper {

    private final ReadBodyInputStream body;

    private ReadBodyRequest(HttpServletRequest request, byte[] body) {
      super(request);
      this.body = new ReadBodyInputStream(body);
    }

    @Override
    public ServletInputStream getInputStream() {
      return body;
    }

    // ISO-8859-1 is the servlet default for a request that names no encoding.
    @Override
    public BufferedReader getReader() throws UnsupportedEncodingException {
      var encoding =
          Objects.requireNonNullElse(getCharacterEncoding(), StandardCharsets.ISO_8859_1.name());
      return new BufferedReader(new InputStreamReader(body, encoding));
    }
  }

  private static final class ReadBodyInputStream extends ServletInputStream {

    private final ByteArrayInputStream body;

    private ReadBodyInputStream(byte[] body) {
      this.body = new ByteArrayInputStream(body);
    }

    @Override
    public int read() {
      return body.read();
    }

    @Override
    public int read(byte[] buffer, int offset, int length) {
      return body.read(buffer, offset, length);
    }

    @Override
    public boolean isFinished() {
      return body.available() == 0;
    }

    @Override
    public boolean isReady() {
      return true;
    }

    @Override
    public void setReadListener(ReadListener readListener) {
      throw new UnsupportedOperationException("The filter read this body before passing it on.");
    }
  }
}
