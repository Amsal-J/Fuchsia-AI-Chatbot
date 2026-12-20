package fuchsia;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * Sends one JSON request to an AI provider. Shared by every provider's client.
 * HttpClient never follows redirects by default: the key only ever goes to the URL the client chose.
 */
final class ProviderHttp {

    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);

    private ProviderHttp() {}

    static HttpClient newClient() {
        return HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    /** POSTs the body. Network trouble becomes a retryable AiProviderException; any status comes back as-is. */
    static HttpResponse<String> postJson(HttpClient http, URI url, Map<String, String> headers, String body,
            String provider) {
        HttpRequest.Builder request = HttpRequest.newBuilder(url)
                .header("Content-Type", "application/json")
                .timeout(REQUEST_TIMEOUT)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        headers.forEach(request::header);

        try {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw ProviderFailures.unreachable(provider, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ProviderFailures.unreachable(provider, e);
        }
    }
}