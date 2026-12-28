package com.gradle;

import org.apache.maven.execution.MavenSession;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static com.gradle.CommonCustomUserDataDevelocityLogger.LOGGER;

final class Utils {

    static Optional<String> envVariable(String name) {
        return Optional.ofNullable(System.getenv(name));
    }

    static Optional<String> projectProperty(MavenSession mavenSession, String name) {
        if (mavenSession == null) {
            LOGGER.debug("Maven session is null; returning empty property for '{}'", name);
            return Optional.empty();
        }
        String value = mavenSession.getUserProperties().getProperty(name);
        return Optional.ofNullable(value);
    }

    static Optional<String> sysProperty(String name) {
        return Optional.ofNullable(System.getProperty(name));
    }

    static Optional<Boolean> booleanSysProperty(String name) {
        return sysProperty(name).map(Boolean::parseBoolean);
    }

    static Optional<Duration> durationSysProperty(String name) {
        return sysProperty(name).map(Duration::parse);
    }

    static boolean isNotEmpty(String value) {
        return value != null && !value.isEmpty();
    }

    static String appendIfMissing(String str, String suffix) {
        return str.endsWith(suffix) ? str : str + suffix;
    }

    static String urlEncode(String str) {
        try {
            return URLEncoder.encode(str, StandardCharsets.UTF_8.name());
        } catch (UnsupportedEncodingException e) {
            throw new RuntimeException(e);
        }
    }

    static Optional<String> redactUserInfo(String url) {
        if (!url.startsWith("http")) {
            return Optional.of(url);
        }

        try {
            URI uri = new URI(url);
            URI redactedUri = new URI(
                    uri.getScheme(),
                    uri.getUserInfo() == null || uri.getUserInfo().isEmpty() ? null : "******",
                    uri.getHost(),
                    uri.getPort(),
                    uri.getRawPath(),
                    uri.getRawQuery(),
                    uri.getRawFragment());
            return Optional.of(redactedUri.toString());
        } catch (URISyntaxException e) {
            return Optional.empty();
        }
    }

    static Properties readPropertiesFile(String name) {
        try (InputStream input = new FileInputStream(name)) {
            Properties properties = new Properties();
            properties.load(input);
            return properties;
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    static boolean execAndCheckSuccess(String... args) {
        Runtime runtime = Runtime.getRuntime();
        Process process = null;
        try {
            process = runtime.exec(args);
            boolean finished = process.waitFor(10, TimeUnit.SECONDS);
            return finished && process.exitValue() == 0;
        } catch (IOException | InterruptedException ignored) {
            return false;
        } finally {
            if (process != null) {
                process.destroyForcibly();
            }
        }
    }

    static String execAndGetStdOut(String... args) {
        Runtime runtime = Runtime.getRuntime();
        Process process;
        try {
            process = runtime.exec(args);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }

        try (Reader standard = new BufferedReader(new InputStreamReader(process.getInputStream(), Charset.defaultCharset()))) {
            try (Reader error = new BufferedReader(new InputStreamReader(process.getErrorStream(), Charset.defaultCharset()))) {
                String standardText = readFully(standard);
                String ignore = readFully(error);

                boolean finished = process.waitFor(10, TimeUnit.SECONDS);
                return finished && process.exitValue() == 0 ? trimAtEnd(standardText) : null;
            }
        } catch (IOException | InterruptedException e) {
            throw new RuntimeException(e);
        } finally {
            process.destroyForcibly();
        }
    }

    /**
     * Construct a web repo {@link URI} such as <code>https://github.com/acme-inc/my-project</code> from a git remote URL.
     * Only the host and path of the remote are used, so the result never contains its userinfo or port.
     * <p>
     * {@link Optional#empty()} is returned if the remote cannot be parsed, has no host or path, has an <code>@</code>
     * in its path, or its host does not contain <code>github</code> or <code>gitlab</code>.
     */
    static Optional<URI> toWebRepoUri(String gitRepoUri) {
        // scp-style remotes such as 'git@github.com:acme-inc/my-project.git' are not valid URIs
        String url = gitRepoUri.contains("://") ? gitRepoUri : "ssh://" + gitRepoUri.replace(':', '/');
        try {
            URI uri = new URI(url);
            String host = uri.getHost();
            String path = uri.getPath();
            // An '@' in the path means the URL is malformed and the path may contain credentials
            if (host == null || path.isEmpty() || path.contains("@") || !(host.contains("github") || host.contains("gitlab"))) {
                return Optional.empty();
            }
            return Optional.of(new URI("https", host, path.replaceFirst("^/+", "/").replaceFirst("\\.git$", ""), null));
        } catch (URISyntaxException e) {
            return Optional.empty();
        }
    }

    private static String readFully(Reader reader) throws IOException {
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[1024];
        int nRead;
        while ((nRead = reader.read(buf)) != -1) {
            sb.append(buf, 0, nRead);
        }
        return sb.toString();
    }

    private static String trimAtEnd(String str) {
        return ('x' + str).trim().substring(1);
    }

    private Utils() {
    }

}
