import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Downloads one file for the Dockerfile, with a bounded number of attempts. The base image has no curl or wget. It does
 * not check the content: the Dockerfile checks the checksum.
 *
 * <p>Run as: {@code java Download.java <url> <file>}
 */
public class Download {

    private static final int ATTEMPTS = 5;

    public static void main(String[] args) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(args[0])).build();
        var file = Path.of(args[1]);
        try (var client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build()) {
            for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
                // The limit is on the whole attempt, so that a body that stalls does not hang the build.
                var sent = client.sendAsync(request, BodyHandlers.ofFile(file));
                try {
                    var status = sent.get(3, TimeUnit.MINUTES).statusCode();
                    if (status == 200) {
                        return;
                    }
                    System.err.println("Attempt " + attempt + " of " + ATTEMPTS + ": HTTP " + status);
                } catch (Exception e) {
                    sent.cancel(true);
                    System.err.println("Attempt " + attempt + " of " + ATTEMPTS + " failed: " + e);
                }
                if (attempt < ATTEMPTS) {
                    Thread.sleep(Duration.ofSeconds(5L * attempt));
                }
            }
        }
        System.err.println("Could not download " + args[0]);
        System.exit(1);
    }
}
