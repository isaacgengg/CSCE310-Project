package bookstore;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import javafx.application.Platform;

import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;

/** REST client shared by both apps. Every call is asynchronous so the window never freezes (N2). */
public final class Api {
    static final String USERS = env("USER_SERVICE_URL", "http://127.0.0.1:8001");
    static final String BOOKS = env("BOOK_SERVICE_URL", "http://127.0.0.1:8002");
    static final String ORDERS = env("ORDER_SERVICE_URL", "http://127.0.0.1:8003");

    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    static final Gson GSON = new Gson();

    /** The logged-in user ({token, user_id, username, email, role}), or null. */
    static JsonObject session;

    private Api() {}

    /** Thrown when a service answers with an error; the message is the service's {"error": ...} text. */
    static class ApiException extends RuntimeException {
        ApiException(String message) {
            super(message);
        }
    }

    /** Sends a request off the UI thread and completes with the raw response body. */
    static CompletableFuture<String> send(String method, String url, Object body) {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(GSON.toJson(body)));
        if (session != null) req.header("Authorization", "Bearer " + session.get("token").getAsString());
        return HTTP.sendAsync(req.build(), HttpResponse.BodyHandlers.ofString()).thenApply(r -> {
            if (r.statusCode() >= 400) throw new ApiException(errorText(r));
            return r.body();
        });
    }

    static CompletableFuture<JsonElement> json(String method, String url, Object body) {
        return send(method, url, body).thenApply(JsonParser::parseString);
    }

    static CompletableFuture<JsonElement> get(String url) {
        return json("GET", url, null);
    }

    /** Runs onOk on the JavaFX thread with the result, or shows the error in a dialog. */
    static <T> void then(CompletableFuture<T> future, Consumer<T> onOk) {
        then(future, onOk, () -> {});
    }

    /** Same, plus `always` runs afterwards either way (e.g. to re-enable a button). */
    static <T> void then(CompletableFuture<T> future, Consumer<T> onOk, Runnable always) {
        future.whenComplete((value, err) -> Platform.runLater(() -> {
            always.run();
            if (err == null) onOk.accept(value);
            else Ui.error(describe(err));
        }));
    }

    static String describe(Throwable err) {
        Throwable e = err instanceof CompletionException && err.getCause() != null ? err.getCause() : err;
        if (e instanceof ApiException) return e.getMessage();
        if (e instanceof ConnectException) return "Cannot reach the server. Is the service running?";
        if (e instanceof HttpTimeoutException) return "The server took too long to answer.";
        return e.toString();
    }

    static String q(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String errorText(HttpResponse<String> r) {
        try {
            return JsonParser.parseString(r.body()).getAsJsonObject().get("error").getAsString();
        } catch (RuntimeException e) {
            return "Server error (HTTP " + r.statusCode() + ")";
        }
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? fallback : v;
    }
}
