package com.retailsvc.gcp.storage;

import static com.retailsvc.gcp.storage.StubServer.stallBody;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GcsClientFactoryTest {

  private final StubServer server = new StubServer();

  @BeforeEach
  void setUp() {
    System.setProperty(GcsClientFactory.EMULATOR_HOST, server.url());
  }

  @AfterEach
  void tearDown() {
    System.clearProperty(GcsClientFactory.EMULATOR_HOST);
    System.clearProperty(GcsClientFactory.REQUEST_TIMEOUT_SECONDS);
    server.close();
  }

  @Test
  @Timeout(5)
  void requestTimeoutFromSetting() {
    System.setProperty(GcsClientFactory.REQUEST_TIMEOUT_SECONDS, "1");

    assertStalledCallTimesOut(new GcsClientFactory());
  }

  @Test
  @Timeout(5)
  void factoryTimeoutOverridesSetting() {
    System.setProperty(GcsClientFactory.REQUEST_TIMEOUT_SECONDS, "600");

    assertStalledCallTimesOut(new GcsClientFactory().withRequestTimeout(Duration.ofMillis(200)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"0", "-1", "soon"})
  void rejectsInvalidTimeoutSetting(String value) {
    System.setProperty(GcsClientFactory.REQUEST_TIMEOUT_SECONDS, value);
    var factory = new GcsClientFactory();

    assertThatIllegalArgumentException()
        .isThrownBy(factory::create)
        .withMessageContaining(GcsClientFactory.REQUEST_TIMEOUT_SECONDS);
  }

  @Test
  void rejectsNonPositiveRequestTimeout() {
    var factory = new GcsClientFactory();

    assertThatIllegalArgumentException()
        .isThrownBy(() -> factory.withRequestTimeout(Duration.ZERO));
  }

  @Test
  void rejectsNonPositiveConcurrency() {
    var factory = new GcsClientFactory();

    assertThatIllegalArgumentException().isThrownBy(() -> factory.withMaxConcurrency(0));
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -262144, 1000, 262145})
  void rejectsChunkSizeThatIsNotAPositiveMultipleOf256KiB(int chunkSize) {
    var factory = new GcsClientFactory();

    assertThatIllegalArgumentException().isThrownBy(() -> factory.withChunkSize(chunkSize));
  }

  @Test
  void ignoresBlankSetting() {
    System.setProperty(GcsClientFactory.EMULATOR_HOST, " ");

    assertThat(GcsClientFactory.setting(GcsClientFactory.EMULATOR_HOST)).isEmpty();
  }

  /** Proves the wiring only; the HTTP/2 stall it avoids was measured in a scratch experiment. */
  @Test
  void opensOnADistinctHttp11ClientAndKeepsTheMainClientOnHttp2() {
    var clients = GcsClientFactory.httpClients(false);

    assertThat(clients.downloads()).isNotSameAs(clients.main());
    assertThat(clients.downloads().version()).isEqualTo(HttpClient.Version.HTTP_1_1);
    assertThat(clients.main().version()).isEqualTo(HttpClient.Version.HTTP_2);
    clients.main().shutdownNow();
    clients.downloads().shutdownNow();
  }

  @Test
  void keepsBothClientsOnHttp11ForAnEmulator() {
    var clients = GcsClientFactory.httpClients(true);

    assertThat(clients.downloads()).isNotSameAs(clients.main());
    assertThat(clients.downloads().version()).isEqualTo(HttpClient.Version.HTTP_1_1);
    assertThat(clients.main().version()).isEqualTo(HttpClient.Version.HTTP_1_1);
    assertThat(clients.downloads().connectTimeout()).isEqualTo(clients.main().connectTimeout());
    clients.main().shutdownNow();
    clients.downloads().shutdownNow();
  }

  private void assertStalledCallTimesOut(GcsClientFactory factory) {
    server.enqueue(stallBody());
    try (var client = factory.create()) {
      assertThatExceptionOfType(GcsClientException.class)
          .isThrownBy(() -> client.load("b", "o"))
          .withCauseInstanceOf(TimeoutException.class);
    }
  }
}
