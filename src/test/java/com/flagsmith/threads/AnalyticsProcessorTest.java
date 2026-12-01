package com.flagsmith.threads;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flagsmith.FlagsmithApiWrapper;
import com.flagsmith.FlagsmithException;
import com.flagsmith.FlagsmithLogger;
import com.flagsmith.MapperFactory;
import com.flagsmith.config.FlagsmithConfig;
import com.flagsmith.config.Retry;
import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import lombok.SneakyThrows;
import okhttp3.Protocol;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okhttp3.mock.MockInterceptor;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

public class AnalyticsProcessorTest {

  private FlagsmithApiWrapper api;
  private FlagsmithLogger flagsmithLogger;
  private FlagsmithConfig defaultConfig;
  private MockInterceptor interceptor;
  private RequestProcessor requestProcessor;
  private AnalyticsProcessor analytics;

  @BeforeEach
  public void init() {
    flagsmithLogger = mock(FlagsmithLogger.class);
    doThrow(new FlagsmithException("error Response")).when(flagsmithLogger)
        .httpError(any(), any(Response.class), eq(true));
    doThrow(new FlagsmithException("error IOException")).when(flagsmithLogger)
        .httpError(any(), any(IOException.class), eq(true));

    interceptor = new MockInterceptor();
    defaultConfig = FlagsmithConfig.newBuilder().addHttpInterceptor(interceptor)
        .retries(new Retry(1)).baseUri("http://base-uri/")
        .build();
    api = mock(FlagsmithApiWrapper.class);
    requestProcessor = mock(RequestProcessor.class);
    when(requestProcessor.submitForStatus(any()))
        .thenReturn(CompletableFuture.completedFuture(true));
    when(api.getConfig()).thenReturn(defaultConfig);
    analytics = new AnalyticsProcessor(api, flagsmithLogger, requestProcessor);
  }

  @Test
  public void AnalyticsProcessor_checkAnalyticsData() {
    String featureName = "foo";

    analytics.trackFeature(featureName);
    Assertions.assertTrue(analytics.getAnalyticsData().containsKey(featureName));
    Assertions.assertEquals(analytics.getAnalyticsData().size(), 1);

    analytics.trackFeature(featureName);
    Assertions.assertEquals(analytics.getAnalyticsData().size(), 1);
    Assertions.assertEquals(analytics.getAnalyticsData().get(featureName).intValue(), 2);
  }

  @Test
  public void AnalyticsProcessor_checkAnalyticsDataCheckFlushRuns() throws InterruptedException {
    String featureName = "foo";
    Long nextFlush = analytics.getNextFlush();
    analytics.trackFeature(featureName);
    Assertions.assertEquals(nextFlush, analytics.getNextFlush());
    Thread.sleep(11000);
    analytics.trackFeature(featureName);
    Assertions.assertEquals(analytics.getAnalyticsData().size(), 0);
    Assertions.assertNotEquals(nextFlush, analytics.getNextFlush());
    verify(api, times(1)).newPostRequest(any(), any());
    verify(requestProcessor, times(1)).submitForStatus(any());
  }

  @Test
  public void AnalyticsProcessor_checkAnalyticsRequestCheckFlushRuns() {
    String featureName = "foo";

    Long nextFlush = analytics.getNextFlush();
    analytics.trackFeature(featureName);
    Assertions.assertEquals(nextFlush, analytics.getNextFlush());

    analytics.flush();
    verify(api, times(1)).newPostRequest(any(), any());
    verify(requestProcessor, times(1)).submitForStatus(any());
  }

  @Test
  public void testFlush_RestoresCountsAfterRetriesAreExhausted() throws Exception {
    BlockingQueue<String> bodies = new LinkedBlockingQueue<>();
    AtomicInteger attempts = new AtomicInteger();
    FlagsmithConfig config = FlagsmithConfig.newBuilder().baseUri("http://base-uri/")
        .addHttpInterceptor(chain -> {
          Buffer body = new Buffer();
          chain.request().body().writeTo(body);
          bodies.add(body.readUtf8());
          int status = attempts.incrementAndGet() <= 2 ? 503 : 200;
          return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
              .code(status).message("").body(ResponseBody.create("", null)).build();
        }).build();
    Retry retry = new Retry(2, 0, 0f, 15f, Collections.singleton(503), true);
    RequestProcessor processor = new RequestProcessor(config.getHttpClient(), flagsmithLogger,
        retry);
    FlagsmithApiWrapper wrapper =
        new FlagsmithApiWrapper(config, new HashMap<>(), flagsmithLogger, "test-key", processor);
    AnalyticsProcessor tracker = new AnalyticsProcessor(wrapper, flagsmithLogger, processor);

    try {
      tracker.trackFeature("foo");
      tracker.trackFeature("foo");
      tracker.flush();
      Assertions.assertEquals("{\"foo\":2}", bodies.poll(5, TimeUnit.SECONDS));
      Assertions.assertEquals("{\"foo\":2}", bodies.poll(5, TimeUnit.SECONDS));

      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while (!tracker.getAnalyticsData().containsKey("foo") && System.nanoTime() < deadline) {
        Thread.sleep(10);
      }
      tracker.trackFeature("foo");
      tracker.flush();
      Assertions.assertEquals("{\"foo\":3}", bodies.poll(5, TimeUnit.SECONDS));
    } finally {
      tracker.close();
    }
  }

  @Test
  public void testFlush_DoesNotResendSuccessfulCounts() throws IOException {
    analytics.trackFeature("foo");
    analytics.trackFeature("foo");
    analytics.flush();
    analytics.trackFeature("foo");
    analytics.flush();

    ArgumentCaptor<RequestBody> bodies = ArgumentCaptor.forClass(RequestBody.class);
    verify(api, times(2)).newPostRequest(any(), bodies.capture());
    Buffer body = new Buffer();
    bodies.getAllValues().get(0).writeTo(body);
    Assertions.assertEquals("{\"foo\":2}", body.readUtf8());
    bodies.getAllValues().get(1).writeTo(body);
    Assertions.assertEquals("{\"foo\":1}", body.readUtf8());
  }

  @Test
  public void testClose_ShutsDownExecutor() {
    // When
    analytics.close();

    // Then
    verify(requestProcessor, times(1)).close();
  }

  @Test
  @SneakyThrows
  public void AnalyticsProcessor_longAdderGetsSerializedCorrectly() {
    analytics.trackFeature("foo");

    ObjectMapper mapper = MapperFactory.getMapper();
    String response = mapper.writeValueAsString(analytics.getAnalyticsData());

    Assertions.assertEquals("{\"foo\":1}", response);
  }
}
