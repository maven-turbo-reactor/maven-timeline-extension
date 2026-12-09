package com.github.seregamorph.maven.timeline;

import java.io.File;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Opens a URL in the default browser via the OS launcher command. {@code java.awt.Desktop} is not used on purpose:
 * initializing AWT in the Maven JVM shows a dock icon on macOS and fails in headless environments.
 *
 * @author Sergey Chernov
 */
final class BrowserLauncher {

    private static final Logger LOGGER = LoggerFactory.getLogger(BrowserLauncher.class);

    private BrowserLauncher() {
    }

    static void open(String url) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String[] command;
        if (os.contains("mac")) {
            command = new String[]{"open", url};
        } else if (os.contains("win")) {
            command = new String[]{"rundll32", "url.dll,FileProtocolHandler", url};
        } else {
            command = new String[]{"xdg-open", url};
        }
        try {
            // fire-and-forget, the launcher output is discarded
            File devNull = new File(os.contains("win") ? "NUL" : "/dev/null");
            new ProcessBuilder(command)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(devNull))
                .redirectError(ProcessBuilder.Redirect.appendTo(devNull))
                .start();
        } catch (Exception e) {
            LOGGER.warn("Failed to open {} in the browser: {}", url, e.toString());
        }
    }
}
