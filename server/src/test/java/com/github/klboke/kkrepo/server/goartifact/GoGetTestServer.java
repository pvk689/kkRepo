package com.github.klboke.kkrepo.server.goartifact;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** Plain-HTTP stand-in for go-get pages; clients reach it as their proxy, so any host name works. */
final class GoGetTestServer implements AutoCloseable {
  record Page(int status, String body, String location) {}

  /** One request: {@code host/path?query} and its Authorization header (or null). */
  record Request(String target, String authorization) {}

  final Map<String, Page> pages = new ConcurrentHashMap<>();
  final List<Request> requests = new CopyOnWriteArrayList<>();
  private final HttpServer server;

  GoGetTestServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      URI uri = exchange.getRequestURI();
      String host = uri.getHost() != null ? uri.getHost() : exchange.getRequestHeaders().getFirst("Host");
      String target = host + uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
      requests.add(new Request(target, exchange.getRequestHeaders().getFirst("Authorization")));
      Page page = pages.getOrDefault(host + uri.getPath(), new Page(404, "not found", null));
      byte[] body = page.body().getBytes(StandardCharsets.UTF_8);
      if (page.location() != null) exchange.getResponseHeaders().add("Location", page.location());
      exchange.sendResponseHeaders(page.status(), body.length == 0 ? -1 : body.length);
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(body);
      }
    });
    server.start();
  }

  /** Serves a go-import meta for {@code path}. */
  GoGetTestServer meta(String path, String content) {
    pages.put(path, new Page(200, "<html><head><meta name=\"go-import\" content=\"" + content + "\"></head></html>", null));
    return this;
  }

  ProxySelector proxy() {
    return ProxySelector.of(new InetSocketAddress("127.0.0.1", server.getAddress().getPort()));
  }

  GoImportDiscovery discovery(GoImportDiscovery.Credentials credentials) {
    return new GoImportDiscovery(GoImportDiscovery.newClient(proxy()), "http", credentials);
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
