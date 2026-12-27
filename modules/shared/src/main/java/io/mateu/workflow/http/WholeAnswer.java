package io.mateu.workflow.http;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * {@link HttpClient#send} with the request's timeout covering the whole answer. The client's own ends with the
 * headers: a server that sends them and then goes quiet would hold the caller for ever.
 */
public final class WholeAnswer {

    private WholeAnswer() {
    }

    /**
     * Sends {@code request}, which must have a timeout, and reads its answer as text. Fails as
     * {@link HttpClient#send} does, with {@link HttpTimeoutException} when the answer is not complete in time.
     */
    public static HttpResponse<String> send(HttpClient client, HttpRequest request)
            throws IOException, InterruptedException {
        var timeout = request.timeout().orElseThrow(() -> new IllegalArgumentException("the request has no timeout"));
        var answer = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return answer.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            answer.cancel(true);
            throw new HttpTimeoutException("no complete answer within " + timeout.toMillis() + " ms");
        } catch (InterruptedException e) {
            answer.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
        }
    }
}
