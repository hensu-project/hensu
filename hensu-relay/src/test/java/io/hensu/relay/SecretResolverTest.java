package io.hensu.relay;

import static org.assertj.core.api.Assertions.assertThat;

import io.hensu.mcp.BearerCredential;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SecretResolverTest {

    @TempDir Path secrets;

    @Test
    void shouldPreferTheEnvironmentToTheSecretsDirectory() throws Exception {
        Files.writeString(secrets.resolve("CRM_TOKEN"), "from-file");

        SecretResolver resolver = new SecretResolver(Map.of("CRM_TOKEN", "from-env"), secrets);

        assertThat(resolver.resolve("CRM_TOKEN")).contains("from-env");
    }

    @Test
    void shouldReadARotatedSecretFileOnTheNextRequest() throws Exception {
        Path file = secrets.resolve("CRM_TOKEN");
        Files.writeString(file, "first\n");
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().minusSeconds(60)));
        BearerCredential credential = new SecretResolver(Map.of(), secrets).credential("CRM_TOKEN");
        assertThat(credential.current()).contains("first");

        Files.writeString(file, "second");
        Files.setLastModifiedTime(file, FileTime.from(Instant.now()));

        assertThat(credential.current()).contains("second");
    }

    @Test
    void shouldOfferARotatedSecretAfterARejectionEvenBeforeItsTimestampChanges() throws Exception {
        Path file = secrets.resolve("CRM_TOKEN");
        Files.writeString(file, "first");
        FileTime stamp = Files.getLastModifiedTime(file);
        BearerCredential credential = new SecretResolver(Map.of(), secrets).credential("CRM_TOKEN");
        assertThat(credential.current()).contains("first");

        Files.writeString(file, "second");
        Files.setLastModifiedTime(file, stamp);

        assertThat(credential.afterRejection("first")).contains("second");
        assertThat(credential.afterRejection("second")).isEmpty();
    }

    @Test
    void shouldResolveNothingForASecretNeitherSourceHolds() {
        SecretResolver resolver = new SecretResolver(Map.of(), secrets);

        assertThat(resolver.resolve("MISSING")).isEmpty();
        assertThat(new SecretResolver(Map.of(), null).resolve("MISSING")).isEmpty();
    }
}
