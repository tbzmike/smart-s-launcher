package fr.neamar.kiss.update;
import android.net.Network;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;

/** Production permits only the validated GitHub HTTPS download path. */
final class AutomaticUpdateTransport {
    interface Factory { HttpURLConnection open(String url) throws IOException; }
    static volatile Factory fixture;
    static volatile AppUpdater.ReleaseAsset testRelease;
    static AppUpdater.ReleaseAsset fixtureRelease() { return testRelease; }
    static HttpURLConnection open(Network network, String url) throws IOException {
        Factory f = fixture; if (f != null) return f.open(url);
        URL target = new URL(url);
        if (!"https".equalsIgnoreCase(target.getProtocol())) throw new IOException("HTTPS required");
        return (HttpURLConnection)(network == null ? target.openConnection() : network.openConnection(target));
    }
}
