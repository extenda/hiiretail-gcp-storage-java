package com.retailsvc.gcp.storage;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.LockSupport;

/** Local HTTP server that records requests and answers them with queued handlers, in order. */
final class StubServer implements AutoCloseable {

  record Recorded(String method, URI uri, Headers headers, byte[] body) {}

  @FunctionalInterface
  interface Responder {
    void respond(Recorded request, HttpExchange exchange) throws IOException;
  }

  private final HttpServer server;
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final Queue<Responder> responses = new ConcurrentLinkedQueue<>();
  private final List<Recorded> requests = new CopyOnWriteArrayList<>();

  StubServer() {
    try {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    server.setExecutor(executor);
    server.createContext(
        "/",
        exchange -> {
          var request =
              new Recorded(
                  exchange.getRequestMethod(),
                  exchange.getRequestURI(),
                  new Headers(exchange.getRequestHeaders()),
                  exchange.getRequestBody().readAllBytes());
          requests.add(request);
          var responder = responses.poll();
          (responder == null ? respond(500, "no stubbed response") : responder)
              .respond(request, exchange);
        });
    server.start();
  }

  String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  void enqueue(Responder... responders) {
    responses.addAll(List.of(responders));
  }

  List<Recorded> requests() {
    return requests;
  }

  /** Responds with a body and response headers given as name/value pairs. */
  static Responder respond(int status, String body, String... headers) {
    return (request, exchange) -> {
      for (int i = 0; i < headers.length; i += 2) {
        exchange.getResponseHeaders().add(headers[i], headers[i + 1]);
      }
      var bytes = body.getBytes(UTF_8);
      exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
      exchange.getResponseBody().write(bytes);
      exchange.close();
    };
  }

  /** Responds after a delay, once the request is read. */
  static Responder delayed(Duration delay, Responder responder) {
    return (request, exchange) -> {
      var until = System.nanoTime() + delay.toNanos();
      while (System.nanoTime() < until) {
        LockSupport.parkNanos(until - System.nanoTime());
      }
      responder.respond(request, exchange);
    };
  }

  /** Sends headers promising a body, then never sends it. */
  static Responder stallBody() {
    return stallBody(200);
  }

  /** Sends a status and headers promising a body, then never sends it. */
  static Responder stallBody(int status) {
    return stallBody(status, "");
  }

  /** Sends a status and headers promising a body, then only its start. */
  static Responder stallBody(int status, String start) {
    return (request, exchange) -> {
      var bytes = start.getBytes(UTF_8);
      exchange.sendResponseHeaders(status, bytes.length + 10L);
      exchange.getResponseBody().write(bytes);
      exchange.getResponseBody().flush();
      try {
        // Never counted down: only the interrupt from close() ends the wait.
        new CountDownLatch(1).await();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    };
  }

  @Override
  public void close() {
    server.stop(0);
    executor.shutdownNow();
  }
}
