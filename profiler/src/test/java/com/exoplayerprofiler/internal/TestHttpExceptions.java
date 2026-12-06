package com.exoplayerprofiler.internal;

import androidx.media3.common.PlaybackException;
import androidx.media3.datasource.HttpDataSource;
import java.io.IOException;
import java.util.List;
import java.util.Map;

final class TestHttpExceptions {
  private TestHttpExceptions() {}

  @SuppressWarnings("DataFlowIssue")
  static HttpDataSource.InvalidResponseCodeException invalidResponseCode(
      int responseCode,
      String responseMessage,
      Map<String, List<String>> headerFields) {
    return new HttpDataSource.InvalidResponseCodeException(
        responseCode,
        responseMessage,
        null,
        headerFields,
        null,
        new byte[0]);
  }

  @SuppressWarnings("DataFlowIssue")
  static HttpDataSource.HttpDataSourceException httpException(
      String message,
      int errorCode,
      int type) {
    return new HttpDataSource.HttpDataSourceException(
        message,
        (IOException) null,
        null,
        errorCode,
        type);
  }
}
